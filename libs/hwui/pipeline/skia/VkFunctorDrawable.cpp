/*
 * Copyright (C) 2018 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#define ATRACE_TAG ATRACE_TAG_VIEW

#include "VkFunctorDrawable.h"

#include <SkAndroidFrameworkUtils.h>
#include <SkBlendMode.h>
#include <SkImage.h>
#include <SkM44.h>
#include <SkPaint.h>
#include <SkSurface.h>
#include <android-base/unique_fd.h>
#include <gui/TraceUtils.h>
#include <include/android/SkSurfaceAndroid.h>
#include <include/gpu/MutableTextureState.h>
#include <include/gpu/ganesh/vk/GrBackendDrawableInfo.h>
#include <include/gpu/ganesh/vk/GrVkTypes.h>
#include <include/gpu/graphite/BackendTexture.h>
#include <include/gpu/graphite/Context.h>
#include <include/gpu/graphite/Image.h>
#include <include/gpu/graphite/Recorder.h>
#include <include/gpu/graphite/vk/VulkanGraphiteTypes.h>
#include <include/gpu/vk/VulkanMutableTextureState.h>
#include <private/hwui/DrawVkInfo.h>
#include <sync/sync.h>
#include <utils/Color.h>
#include <utils/NdkUtils.h>
#include <utils/Trace.h>

#include <atomic>
#include <memory>
#include <thread>
#include <vector>

#include "effects/GainmapRenderer.h"
#include "pipeline/skia/RenderNodeDrawable.h"
#include "renderthread/CanvasContext.h"
#include "renderthread/RenderThread.h"
#include "renderthread/VulkanManager.h"
#include "thread/ThreadBase.h"
#include "utils/TimeUtils.h"

namespace android {
namespace uirenderer {
namespace skiapipeline {

VkFunctorDrawHandler::VkFunctorDrawHandler(sp<WebViewFunctor::Handle> functor_handle,
                                           const SkMatrix& matrix, const SkIRect& clip,
                                           const SkImageInfo& image_info)
        : INHERITED()
        , mFunctorHandle(functor_handle)
        , mMatrix(matrix)
        , mClip(clip)
        , mImageInfo(image_info) {}

VkFunctorDrawHandler::~VkFunctorDrawHandler() {
    if (mDrawn) {
        mFunctorHandle->postDrawVk();
    }
}

void VkFunctorDrawHandler::draw(const GrBackendDrawableInfo& info) {
    ATRACE_CALL();
    if (!renderthread::RenderThread::isCurrent())
        LOG_ALWAYS_FATAL("VkFunctorDrawHandler::draw not called on render thread");

    GrVkDrawableInfo vulkan_info;
    if (!info.getVkDrawableInfo(&vulkan_info)) {
        return;
    }
    renderthread::VulkanManager& vk_manager =
            renderthread::RenderThread::getInstance().vulkanManager();
    mFunctorHandle->initVk(vk_manager.getVkFunctorInitParams());

    SkM44 mat4(mMatrix);
    VkFunctorDrawParams params{
            .width = mImageInfo.width(),
            .height = mImageInfo.height(),
            .color_space_ptr = mImageInfo.colorSpace(),
            .clip_left = mClip.fLeft,
            .clip_top = mClip.fTop,
            .clip_right = mClip.fRight,
            .clip_bottom = mClip.fBottom,
            .is_layer = !vulkan_info.fFromSwapchainOrAndroidWindow,
            .currentHdrSdrRatio = getTargetHdrSdrRatio(mImageInfo.colorSpace()),
            .shouldDither = renderthread::CanvasContext::shouldDither(),
    };
    mat4.getColMajor(&params.transform[0]);
    params.secondary_command_buffer = vulkan_info.fSecondaryCommandBuffer;
    params.color_attachment_index = vulkan_info.fColorAttachmentIndex;
    params.compatible_render_pass = vulkan_info.fCompatibleRenderPass;
    params.format = vulkan_info.fFormat;

    mFunctorHandle->drawVk(params);
    mDrawn = true;

    vulkan_info.fDrawBounds->offset.x = mClip.fLeft;
    vulkan_info.fDrawBounds->offset.y = mClip.fTop;
    vulkan_info.fDrawBounds->extent.width = mClip.fRight - mClip.fLeft;
    vulkan_info.fDrawBounds->extent.height = mClip.fBottom - mClip.fTop;
}

namespace {

struct GraphiteInteropSlot {
    renderthread::RenderThread* renderThread = nullptr;
    UniqueAHardwareBuffer ahb;
    SkImageInfo info;
    skgpu::graphite::BackendTexture graphiteTex;
    sk_sp<SkSurface> ganeshSurface;
    std::shared_ptr<std::atomic<bool>> graphiteContextAlive;
    GrDirectContext* ganeshContext = nullptr;
    std::atomic<bool> inUseByGraphite{false};

    void releaseGaneshSurfaceOnRenderThread() {
        if (!ganeshSurface) {
            return;
        }
        if (renderThread && renderthread::RenderThread::isCurrent() &&
            renderThread->getGrContext() == ganeshContext) {
            ganeshSurface.reset();
        } else {
            // Avoid dereferencing an abandoned/destroyed GrDirectContext.
            (void)ganeshSurface.release();
        }
        ganeshContext = nullptr;
    }

    ~GraphiteInteropSlot() {
        auto* rt = renderThread;
        auto tex = graphiteTex;
        auto alive = std::move(graphiteContextAlive);
        SkSurface* rawSurface = ganeshSurface.release();
        GrDirectContext* grCtx = ganeshContext;
        AHardwareBuffer* rawAhb = ahb.release();
        graphiteTex = {};
        ganeshContext = nullptr;

        auto doDelete = [rt, tex, alive, rawSurface, grCtx, rawAhb]() {
            if (rawSurface && rt && rt->getGrContext() == grCtx) {
                rawSurface->unref();
            }
            if (tex.isValid() && rt && alive && alive->load(std::memory_order_acquire)) {
                if (auto* ctx = rt->getGraphiteContext()) {
                    ctx->deleteBackendTexture(tex);
                }
            }
            if (rawAhb) {
                AHardwareBuffer_release(rawAhb);
            }
        };

        if (renderthread::RenderThread::isCurrent()) {
            doDelete();
        } else if (rt && ((tex.isValid() && alive && alive->load(std::memory_order_acquire)) ||
                          rawSurface != nullptr)) {
            rt->queue().post(std::move(doDelete));
        } else {
            if (rawAhb) {
                AHardwareBuffer_release(rawAhb);
            }
        }
    }
};

struct FunctorInteropPool {
    static constexpr size_t kMaxSlots = 3;
    std::vector<std::shared_ptr<GraphiteInteropSlot>> slots;

    ~FunctorInteropPool() { clear(); }

    void clear() {
        for (auto& slot : slots) {
            if (slot) {
                slot->releaseGaneshSurfaceOnRenderThread();
            }
        }
        slots.clear();
    }
};

void releaseGraphiteInteropSlot(SkImages::ReleaseContext rawCtx) {
    auto* slotBox = static_cast<std::shared_ptr<GraphiteInteropSlot>*>(rawCtx);
    if (!slotBox) {
        return;
    }
    if (*slotBox) {
        (*slotBox)->inUseByGraphite.store(false, std::memory_order_release);
    }
    delete slotBox;
}

std::shared_ptr<GraphiteInteropSlot> createInteropSlot(
        renderthread::RenderThread* rt,
        skgpu::graphite::Recorder* recorder,
        GrDirectContext* grContext,
        const SkImageInfo& surfaceInfo,
        const std::shared_ptr<std::atomic<bool>>& graphiteContextAlive) {
    AHardwareBuffer_Desc desc = {
            .width = static_cast<uint32_t>(surfaceInfo.width()),
            .height = static_cast<uint32_t>(surfaceInfo.height()),
            .layers = 1,
            .format = ColorTypeToBufferFormat(surfaceInfo.colorType()),
            .usage = AHARDWAREBUFFER_USAGE_CPU_READ_NEVER |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_NEVER |
                     AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER,
    };
    UniqueAHardwareBuffer ahb = allocateAHardwareBuffer(desc);
    if (!ahb) {
        ALOGW("VkFunctorDrawable::drawGraphiteInterop: AHardwareBuffer_allocate failed");
        return nullptr;
    }

    skgpu::graphite::BackendTexture backendTex = recorder->createBackendTexture(
            ahb.get(), /*isRenderable=*/false, /*isProtectedContent=*/false,
            surfaceInfo.dimensions(), /*fromAndroidWindow=*/false);
    if (!backendTex.isValid()) {
        ALOGW("VkFunctorDrawable::drawGraphiteInterop: createBackendTexture failed");
        return nullptr;
    }

    sk_sp<SkSurface> ganeshSurface = SkSurfaces::WrapAndroidHardwareBuffer(
            grContext, ahb.get(), kTopLeft_GrSurfaceOrigin, surfaceInfo.refColorSpace(), nullptr,
            /*from_window=*/false);
    if (!ganeshSurface) {
        ALOGW("VkFunctorDrawable::drawGraphiteInterop: WrapAndroidHardwareBuffer failed");
        if (rt && graphiteContextAlive && graphiteContextAlive->load(std::memory_order_acquire)) {
            if (auto* ctx = rt->getGraphiteContext()) {
                ctx->deleteBackendTexture(backendTex);
            }
        }
        return nullptr;
    }

    auto slot = std::make_shared<GraphiteInteropSlot>();
    slot->renderThread = rt;
    slot->ahb = std::move(ahb);
    slot->info = surfaceInfo;
    slot->graphiteTex = backendTex;
    slot->ganeshSurface = std::move(ganeshSurface);
    slot->graphiteContextAlive = graphiteContextAlive;
    slot->ganeshContext = grContext;
    return slot;
}

}  // namespace

void VkFunctorDrawHandler::drawGraphiteInterop(SkCanvas* drawCanvas,
                                               SkCanvas* targetCanvas,
                                               VkFunctorDrawable* drawable) {
    ATRACE_NAME("VkFunctorDrawable::drawGraphiteInterop");
    if (!drawCanvas || !targetCanvas || !drawable || !renderthread::RenderThread::isCurrent()) {
        return;
    }
    auto* recorder = targetCanvas->recorder();
    if (!recorder) {
        return;
    }

    auto& rt = renderthread::RenderThread::getInstance();
    auto* graphiteCtx = rt.getGraphiteContext();
    if (!graphiteCtx) {
        return;
    }

    SkImageInfo surfaceInfo = targetCanvas->imageInfo();
    if (surfaceInfo.isEmpty()) {
        return;
    }

    SkIRect deviceClip = targetCanvas->getDeviceClipBounds();
    if (deviceClip.isEmpty()) {
        return;
    }

    const auto& handle = drawable->webViewHandle();
    if (!handle) {
        return;
    }

    // Lazily initialize shared-device Ganesh context for Chromium Vulkan WebView functor.
    rt.requireVkContext();
    GrDirectContext* grContext = rt.getGrContext();
    if (!grContext) {
        ALOGW("VkFunctorDrawable::drawGraphiteInterop: missing Ganesh context");
        return;
    }

    // Poll finished Graphite GPU submissions before slot lookup so completed buffers are recycled
    // immediately without extra AHB allocations or Write-After-Read hazards.
    graphiteCtx->checkAsyncWorkCompletion();

    auto currentContextAlive = rt.getGraphiteContextAlive();
    std::shared_ptr<void>& opaqueState = handle->graphiteInteropState();
    auto pool = std::static_pointer_cast<FunctorInteropPool>(opaqueState);
    if (!pool) {
        pool = std::make_shared<FunctorInteropPool>();
        opaqueState = pool;
    }

    // Evict any slots whose dimensions/format/colorSpace or GPU contexts no longer match.
    // Slots still referenced by an in-flight Graphite command buffer stay alive via
    // releaseGraphiteInteropSlot until the GPU finishes reading them (zero UAF/page faults).
    for (auto it = pool->slots.begin(); it != pool->slots.end();) {
        const auto& s = *it;
        if (!s || s->info != surfaceInfo || !s->graphiteTex.isValid() ||
            s->graphiteContextAlive != currentContextAlive || s->ganeshContext != grContext) {
            if (s) {
                s->releaseGaneshSurfaceOnRenderThread();
            }
            it = pool->slots.erase(it);
        } else {
            ++it;
        }
    }

    std::shared_ptr<GraphiteInteropSlot> slot;
    bool isOneShot = false;
    for (const auto& candidate : pool->slots) {
        if (candidate && !candidate->inUseByGraphite.load(std::memory_order_acquire)) {
            slot = candidate;
            break;
        }
    }

    if (!slot) {
        slot = createInteropSlot(&rt, recorder, grContext, surfaceInfo, currentContextAlive);
        if (!slot) {
            return;
        }
        if (pool->slots.size() < FunctorInteropPool::kMaxSlots) {
            pool->slots.push_back(slot);
        } else {
            // All pooled slots are currently in-flight on GPU (e.g. heavy pipelining or multiple
            // draws of the same functor within one Recording); use a transient slot whose GPU
            // cleanup is still deferred via TextureReleaseProc.
            isOneShot = true;
        }
    }

    if (!slot->ganeshSurface) {
        slot->ganeshSurface = SkSurfaces::WrapAndroidHardwareBuffer(
                grContext, slot->ahb.get(), kTopLeft_GrSurfaceOrigin, surfaceInfo.refColorSpace(),
                nullptr, /*from_window=*/false);
        slot->ganeshContext = grContext;
        if (!slot->ganeshSurface) {
            ALOGW("VkFunctorDrawable::drawGraphiteInterop: WrapAndroidHardwareBuffer failed");
            return;
        }
    }

    SkCanvas* ganeshCanvas = slot->ganeshSurface->getCanvas();
    ganeshCanvas->clear(SK_ColorTRANSPARENT);
    ganeshCanvas->save();
    ganeshCanvas->clipIRect(deviceClip);
    ganeshCanvas->setMatrix(targetCanvas->getLocalToDevice());
    ganeshCanvas->drawDrawable(drawable);
    ganeshCanvas->restore();

    // Explicitly transition ganeshSurface (VkImage #1) to SHADER_READ_ONLY_OPTIMAL +
    // VK_QUEUE_FAMILY_FOREIGN_EXT so Adreno GMEM/UBWC writes flush cleanly to the shared AHB
    // before Graphite imports and samples slot->graphiteTex (VkImage #2).
    const skgpu::MutableTextureState exportState = skgpu::MutableTextureStates::MakeVulkan(
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_QUEUE_FAMILY_FOREIGN_EXT);
    grContext->flush(slot->ganeshSurface.get(), GrFlushInfo{}, &exportState);

    int rawFence = -1;
    auto& vkManager = rt.vulkanManager();
    if (vkManager.createReleaseFence(&rawFence, grContext) == OK) {
        if (rawFence >= 0) {
            base::unique_fd releaseFence(rawFence);
            if (vkManager.fenceWaitGraphite(releaseFence.get(),
                                            &rt.pendingGraphiteWaitSemaphores()) != OK) {
                sync_wait(releaseFence.get(), -1);
            }
        }
    } else {
        grContext->flushAndSubmit(GrSyncCpu::kYes);
    }

    if (isOneShot) {
        slot->releaseGaneshSurfaceOnRenderThread();
    }

    // Reset slot->graphiteTex's tracked MutableTextureState back to (SHADER_READ_ONLY_OPTIMAL,
    // FOREIGN_EXT) before wrapping so Graphite emits a fresh foreign-queue ACQUIRE barrier on
    // every frame without an UNDEFINED-layout UBWC discard or stale L2/texture cache read.
    // Safe because this slot is guaranteed not in-use by any in-flight Graphite command buffer.
    skgpu::graphite::BackendTextures::SetMutableState(&slot->graphiteTex, exportState);

    slot->inUseByGraphite.store(true, std::memory_order_release);
    auto* slotBox = new std::shared_ptr<GraphiteInteropSlot>(slot);
    sk_sp<SkImage> interopImage = SkImages::WrapTexture(
            recorder, slot->graphiteTex, surfaceInfo.colorType(), kPremul_SkAlphaType,
            surfaceInfo.refColorSpace(), skgpu::Origin::kTopLeft, releaseGraphiteInteropSlot,
            slotBox, "HWUI_WebViewInterop");
    if (!interopImage) {
        // SkImages::WrapTexture invokes releaseGraphiteInteropSlot(slotBox) on failure.
        ALOGW("VkFunctorDrawable::drawGraphiteInterop: SkImages::WrapTexture failed");
        return;
    }

    SkPaint paint;
    paint.setBlendMode(SkBlendMode::kSrcOver);
    drawCanvas->save();
    drawCanvas->resetMatrix();
    drawCanvas->drawImage(interopImage, 0, 0, SkSamplingOptions(), &paint);
    drawCanvas->restore();
}

VkFunctorDrawable::~VkFunctorDrawable() {}

void VkFunctorDrawable::onDraw(SkCanvas* canvas) {
    // "canvas" is either SkNWayCanvas created by SkiaPipeline::tryCapture (SKP capture use case),
    // AlphaFilterCanvas / BackdropPassCanvas (SkPaintFilterCanvas does not forward recorder()),
    // or a Graphite SkCanvas (Graphite invokes onDraw instead of onSnapGpuDrawHandler).
    SkCanvas* baseCanvas = SkAndroidFrameworkUtils::getBaseWrappedCanvas(canvas);
    SkCanvas* targetCanvas = (baseCanvas && baseCanvas->recorder() != nullptr) ? baseCanvas
                                                                               : canvas;
    if (targetCanvas->recorder() != nullptr) {
        if (RenderNodeDrawable::isInBackdropPass() || RenderNodeDrawable::isInHolePunchPass()) {
            return;
        }
        VkFunctorDrawHandler::drawGraphiteInterop(canvas, targetCanvas, this);
        return;
    }

    if (canvas->recordingContext() == nullptr) {
        // We're dumping a picture, render a light-blue rectangle instead
        SkPaint paint;
        paint.setColor(0xFF81D4FA);
        canvas->drawRect(mBounds, paint);
    } else {
        // Handle the case when "canvas" is AlphaFilterCanvas. Find the wrapped GPU canvas.
        SkCanvas* gpuCanvas = SkAndroidFrameworkUtils::getBaseWrappedCanvas(canvas);
        // Enforce "canvas" must be an AlphaFilterCanvas. For GPU canvas, the call should come from
        // onSnapGpuDrawHandler.
        LOG_ALWAYS_FATAL_IF(gpuCanvas == canvas,
                            "VkFunctorDrawable::onDraw() should not be called with a GPU canvas!");

        // This will invoke onSnapGpuDrawHandler and regular draw flow.
        gpuCanvas->drawDrawable(this);
    }
}

std::unique_ptr<FunctorDrawable::GpuDrawHandler> VkFunctorDrawable::onSnapGpuDrawHandler(
        GrBackendApi backendApi, const SkMatrix& matrix, const SkIRect& clip,
        const SkImageInfo& image_info) {
    if (backendApi != GrBackendApi::kVulkan) {
        return nullptr;
    }
    std::unique_ptr<VkFunctorDrawHandler> draw;
    return std::make_unique<VkFunctorDrawHandler>(mWebViewHandle, matrix, clip, image_info);
}

}  // namespace skiapipeline
}  // namespace uirenderer
}  // namespace android
