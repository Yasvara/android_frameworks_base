/*
 * Copyright (C) 2026 Yasvara OS / The Android Open Source Project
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

#include "pipeline/skia/SkiaGraphiteVulkanPipeline.h"

#include <SkBlendMode.h>
#include <SkImage.h>
#include <SkPaint.h>
#include <SkSamplingOptions.h>
#include <SkSurface.h>
#include <SkTypes.h>
#include <android/hardware_buffer.h>
#include <gui/TraceUtils.h>
#include <include/gpu/graphite/BackendTexture.h>
#include <include/gpu/graphite/Context.h>
#include <include/gpu/graphite/Image.h>
#include <include/gpu/graphite/ImageProvider.h>
#include <include/gpu/graphite/Recorder.h>
#include <include/gpu/graphite/Surface.h>
#include <include/gpu/graphite/vk/VulkanGraphiteTypes.h>
#include <log/log.h>

#include <cmath>
#include <future>
#include <sstream>

#include "DeferredLayerUpdater.h"
#include "DeviceInfo.h"
#include "LightingInfo.h"
#include "Properties.h"
#include "Readback.h"
#include "hwui/Bitmap.h"
#include "pipeline/skia/HwuiGraphitePipelineCache.h"
#include "pipeline/skia/RenderNodeDrawable.h"
#include "pipeline/skia/SkiaDisplayList.h"
#include "pipeline/skia/SkiaProfileRenderer.h"
#include "pipeline/skia/VkInteropFunctorDrawable.h"
#include "renderstate/RenderState.h"
#include "renderthread/Frame.h"
#include "renderthread/IRenderPipeline.h"
#include "thread/CommonPool.h"

using namespace android::uirenderer::renderthread;

namespace android {
namespace uirenderer {
namespace skiapipeline {

namespace {

// A RenderNode layer is eligible for off-thread Cortex-A720 worker Recorder recording iff:
// - It has a valid display list with no WebView functors (which require RenderThread)
// - None of its child RenderNodes have a layer (guaranteeing no cross-layer dependency)
// - Its display list has no backdrop filter referencing an ancestor surface
// - Damage covers the full layer bounds (since worker allocates a fresh surface) and the
//   layer is large enough to amortize separate-Recorder Recording/atlas overhead.
bool isLayerWorkerSafe(const RenderNode* node, const Rect& damage) {
    if (!node || !node->getLayerSurface() || node->isTextureView()) {
        return false;
    }
    const RenderProperties& props = node->properties();
    const int w = props.getWidth();
    const int h = props.getHeight();
    // Skip tiny layers (< 128x128) where separate Recorder + Recording overhead exceeds CPU savings.
    if (w <= 0 || h <= 0 || static_cast<int64_t>(w) * h < 128 * 128) {
        return false;
    }
    // Partial damage must repaint onto the existing persistent surface to preserve undamaged pixels.
    if (damage.left > 0.0f || damage.top > 0.0f || damage.right < static_cast<float>(w) ||
        damage.bottom < static_cast<float>(h)) {
        return false;
    }
    const SkiaDisplayList* dl = node->getDisplayList().asSkiaDl();
    if (!dl || dl->isEmpty()) {
        return false;
    }
    if (!dl->mChildFunctors.empty() || !dl->mMutableImages.empty() ||
        !dl->mAnimatedImages.empty() || !dl->mMeshBufferData.empty() ||
        dl->hasVectorDrawables() || dl->containsProjectionReceiver() ||
        node->getDisplayList().hasHolePunches() ||
        node->containsBackdropFilters() ||
        props.layerProperties().getBackdropImageFilter() != nullptr ||
        props.layerProperties().getImageFilter() != nullptr ||
        !props.layerProperties().getStretchEffect().isEmpty()) {
        return false;
    }
    for (const auto& child : dl->mChildNodes) {
        const RenderNode* childNode = child.getRenderNode();
        if (!childNode || childNode->hasLayer() || childNode->isTextureView() ||
            childNode->containsBackdropFilters()) {
            return false;
        }
        const LayerProperties& childLayerProps = childNode->properties().layerProperties();
        if (childLayerProps.getBackdropImageFilter() != nullptr ||
            childLayerProps.getImageFilter() != nullptr ||
            !childLayerProps.getStretchEffect().isEmpty()) {
            return false;
        }
        const SkiaDisplayList* childDl = childNode->getDisplayList().asSkiaDl();
        if (childDl && (!childDl->mChildFunctors.empty() || !childDl->mChildNodes.empty() ||
                        !childDl->mMutableImages.empty() || !childDl->mAnimatedImages.empty() ||
                        !childDl->mMeshBufferData.empty() || childDl->hasVectorDrawables() ||
                        childDl->containsProjectionReceiver() ||
                        childNode->getDisplayList().hasHolePunches())) {
            return false;
        }
    }
    return true;
}

// Returns true if 'root' directly or transitively references any RenderNode in 'targets'
// (so we never render an ancestor layer concurrently with a worker-recorded descendant layer).
bool subtreeContainsAnyNode(const RenderNode* root,
                            const std::vector<const RenderNode*>& targets,
                            int maxDepth = 16) {
    if (!root || targets.empty() || maxDepth <= 0) {
        return false;
    }
    const SkiaDisplayList* dl = root->getDisplayList().asSkiaDl();
    if (!dl || dl->mChildNodes.empty()) {
        return false;
    }
    for (const auto& child : dl->mChildNodes) {
        const RenderNode* childNode = child.getRenderNode();
        if (!childNode) {
            continue;
        }
        for (const RenderNode* target : targets) {
            if (childNode == target) {
                return true;
            }
        }
        if (subtreeContainsAnyNode(childNode, targets, maxDepth - 1)) {
            return true;
        }
    }
    return false;
}

}  // namespace

SkiaGraphiteVulkanPipeline::SkiaGraphiteVulkanPipeline(RenderThread& thread)
        : SkiaPipeline(thread) {
    thread.renderState().registerContextCallback(this);
}

SkiaGraphiteVulkanPipeline::~SkiaGraphiteVulkanPipeline() {
    unpinImages();
    releaseBufferSurface();
    if (mHardwareBuffer) {
        AHardwareBuffer_release(mHardwareBuffer);
        mHardwareBuffer = nullptr;
    }
    releaseWorkerRecorders();
    for (const auto& ws : mPendingWaitSemaphores) {
        vulkanManager().destroyImportedSemaphore(
                skgpu::graphite::BackendSemaphores::GetVkSemaphore(ws));
    }
    mPendingWaitSemaphores.clear();
    mPendingWorkerRecordings.clear();
    mRenderThread.renderState().removeContextCallback(this);
}

VulkanManager& SkiaGraphiteVulkanPipeline::vulkanManager() {
    return mRenderThread.vulkanManager();
}

void SkiaGraphiteVulkanPipeline::ensureWorkerRecorders() {
    for (auto& slot : mWorkerRecorders) {
        if (!slot) {
            slot = mRenderThread.makeGraphiteWorkerRecorder();
        }
    }
}

void SkiaGraphiteVulkanPipeline::releaseWorkerRecorders() {
    mPendingWorkerRecordings.clear();
    for (auto& slot : mWorkerRecorders) {
        slot.reset();
    }
}

MakeCurrentResult SkiaGraphiteVulkanPipeline::makeCurrent() {
    if (mHardwareBuffer) {
        mRenderThread.requireGraphiteContext();
    } else if (!isSurfaceReady() && mNativeWindow) {
        setSurface(mNativeWindow.get(), SwapBehavior::kSwap_default);
    }
    return isContextReady() ? MakeCurrentResult::AlreadyCurrent : MakeCurrentResult::Failed;
}

Frame SkiaGraphiteVulkanPipeline::getFrame() {
    LOG_ALWAYS_FATAL_IF(mVkSurface == nullptr, "getFrame() called on a context with no surface!");
    return vulkanManager().dequeueNextGraphiteBuffer(mVkSurface, &mPendingWaitSemaphores);
}

IRenderPipeline::DrawResult SkiaGraphiteVulkanPipeline::draw(
        const Frame& frame, const SkRect& screenDirty, const SkRect& dirty,
        const LightGeometry& lightGeometry, LayerUpdateQueue* layerUpdateQueue,
        const Rect& contentDrawBounds, bool opaque, const LightInfo& lightInfo,
        const std::vector<sp<RenderNode>>& renderNodes, FrameInfoVisualizer* profiler,
        const HardwareBufferRenderParams& bufferParams, std::mutex& profilerLock) {
    sk_sp<SkSurface> backBuffer;
    SkMatrix preTransform;
    if (mHardwareBuffer) {
        backBuffer = getBufferSkSurface(bufferParams);
        preTransform = bufferParams.getTransform();
    } else {
        backBuffer = mVkSurface->getCurrentSkSurface();
        preTransform = mVkSurface->getCurrentPreTransform();
    }

    if (backBuffer.get() == nullptr) {
        return {false, -1, android::base::unique_fd{}};
    }

    // Update global light position based on surface pre-rotation.
    SkPoint lightCenter = preTransform.mapPoint({lightGeometry.center.x, lightGeometry.center.y});
    LightGeometry localGeometry = lightGeometry;
    localGeometry.center.x = lightCenter.fX;
    localGeometry.center.y = lightCenter.fY;

    LightingInfo::updateLighting(localGeometry, lightInfo);
    renderFrame(*layerUpdateQueue, dirty, renderNodes, opaque, contentDrawBounds, backBuffer,
                preTransform);

    // Draw visual debugging features if enabled.
    if (CC_UNLIKELY(Properties::showDirtyRegions ||
                    ProfileType::None != Properties::getProfileType())) {
        std::scoped_lock lock(profilerLock);
        SkCanvas* profileCanvas = backBuffer->getCanvas();
        SkAutoCanvasRestore saver(profileCanvas, true);
        profileCanvas->concat(preTransform);
        SkiaProfileRenderer profileRenderer(profileCanvas, frame.width(), frame.height());
        profiler->draw(profileRenderer);
    }

    // Merge any TextureView / DeferredLayerUpdater wait semaphores before single-submit flush.
    auto& rtWaits = mRenderThread.pendingGraphiteWaitSemaphores();
    if (!rtWaits.empty()) {
        mPendingWaitSemaphores.insert(mPendingWaitSemaphores.end(), rtWaits.begin(), rtWaits.end());
        rtWaits.clear();
    }

    VulkanManager::VkDrawResult drawResult;
    {
        ATRACE_NAME("Graphite flush commands");
        drawResult = vulkanManager().finishGraphiteFrame(
                backBuffer.get(), mRenderThread.getGraphiteContext(),
                mRenderThread.getGraphiteRecorder(), mPendingWorkerRecordings,
                mPendingWaitSemaphores);
    }
    layerUpdateQueue->clear();

    if (CC_UNLIKELY(Properties::debugLevel != kDebugDisabled)) {
        dumpResourceCacheUsage();
    }

    return {true, drawResult.submissionTime, std::move(drawResult.presentFence)};
}

bool SkiaGraphiteVulkanPipeline::swapBuffers(const Frame& /*frame*/,
                                             IRenderPipeline::DrawResult& drawResult,
                                             const SkRect& screenDirty,
                                             FrameInfo* currentFrameInfo,
                                             bool* requireSwap) {
    currentFrameInfo->markSwapBuffers();

    if (mHardwareBuffer) {
        if (drawResult.success) {
            HwuiGraphitePipelineCache::get().onGraphiteFrameFlushed(mRenderThread);
        }
        return false;
    }

    *requireSwap = drawResult.success;
    if (*requireSwap) {
        vulkanManager().swapBuffers(mVkSurface, screenDirty, std::move(drawResult.presentFence));
        HwuiGraphitePipelineCache::get().onGraphiteFrameFlushed(mRenderThread);
    }

    return *requireSwap;
}

void SkiaGraphiteVulkanPipeline::renderLayersImpl(const LayerUpdateQueue& layers, bool /*opaque*/,
                                                  bool flush) {
    const auto& entries = layers.entries();
    const size_t count = entries.size();
    if (count == 0) {
        return;
    }

    // Multi-threaded Graphite Recording path: when >= 2 independent layers need repainting in a
    // single frame, offload up to kMaxWorkerRecorders worker-safe layers onto Cortex-A720
    // CommonPool workers while RenderThread records the remaining layers in parallel.
    if (count >= 2 && !isCapturingSkp()) {
        std::vector<size_t> workerIndices;
        std::vector<size_t> mainIndices;
        workerIndices.reserve(kMaxWorkerRecorders);
        mainIndices.reserve(count);

        for (size_t i = 0; i < count; ++i) {
            RenderNode* layerNode = entries[i].renderNode.get();
            if (CC_UNLIKELY(!layerNode->getLayerSurface())) {
                continue;
            }
            if (workerIndices.size() < kMaxWorkerRecorders &&
                isLayerWorkerSafe(layerNode, entries[i].damage)) {
                workerIndices.push_back(i);
            } else {
                mainIndices.push_back(i);
            }
        }

        if (!workerIndices.empty() && (!mainIndices.empty() || workerIndices.size() >= 2)) {
            // Split mainIndices into layers strictly independent of workerNodes (safe to run in
            // parallel on RenderThread) vs. ancestor layers that transitively contain a workerNode
            // (must run AFTER workers finish and blit into their persistent mainLayerSurfaces,
            // preserving bottom-up LayerUpdateQueue order and preventing races on DisplayList
            // scratch fields like mParentMatrix/mProjectedOutline).
            std::vector<const RenderNode*> blockedTargets;
            blockedTargets.reserve(workerIndices.size() + mainIndices.size());
            for (size_t idx : workerIndices) {
                blockedTargets.push_back(entries[idx].renderNode.get());
            }
            std::vector<size_t> parallelMainIndices;
            std::vector<size_t> postWorkerMainIndices;
            parallelMainIndices.reserve(mainIndices.size());
            postWorkerMainIndices.reserve(mainIndices.size());
            for (size_t idx : mainIndices) {
                const RenderNode* mainNode = entries[idx].renderNode.get();
                if (subtreeContainsAnyNode(mainNode, blockedTargets)) {
                    postWorkerMainIndices.push_back(idx);
                    blockedTargets.push_back(mainNode);
                } else {
                    parallelMainIndices.push_back(idx);
                }
            }

            ATRACE_FORMAT("Graphite parallel renderLayers (workers=%zu, parallelMain=%zu, "
                          "postMain=%zu)",
                          workerIndices.size(), parallelMainIndices.size(),
                          postWorkerMainIndices.size());
            ensureWorkerRecorders();

            struct WorkerResult {
                RenderNode* node = nullptr;
                sk_sp<SkImage> image;
                std::unique_ptr<skgpu::graphite::Recording> recording;
            };

            const Vector3 baseLightCenter = LightingInfo::getLightCenterRaw();
            std::vector<std::future<WorkerResult>> futures;
            futures.reserve(workerIndices.size());

            {
                HwuiGraphiteImageProvider::ScopedConcurrentWorkers concurrentGuard(
                        mRenderThread.getGraphiteImageProvider());
                for (size_t w = 0; w < workerIndices.size(); ++w) {
                    size_t idx = workerIndices[w];
                    RenderNode* layerNode = entries[idx].renderNode.get();
                    const Rect damage = entries[idx].damage;
                    skgpu::graphite::Recorder* workerRecorder = mWorkerRecorders[w].get();
                    if (!workerRecorder) {
                        postWorkerMainIndices.push_back(idx);
                        continue;
                    }

                    // Preserve existing layer surface dimensions & imageInfo for the worker target.
                    SkSurface* prevSurface = layerNode->getLayerSurface();
                    const SkImageInfo layerInfo = prevSurface->imageInfo();
                    const SkSurfaceProps props(0, kUnknown_SkPixelGeometry);

                    futures.push_back(CommonPool::async(
                            [layerNode, damage, workerRecorder, layerInfo, props,
                             baseLightCenter]() -> WorkerResult {
                                ATRACE_FORMAT("Graphite workerLayer [%s]", layerNode->getName());
                                WorkerResult res;
                                res.node = layerNode;
                                sk_sp<SkSurface> workerSurface = SkSurfaces::RenderTarget(
                                        workerRecorder, layerInfo, skgpu::Mipmapped::kNo, &props,
                                        "HWUI_WorkerLayer");
                                if (!workerSurface) {
                                    return res;
                                }

                                bool drewLayer = false;
                                {
                                    LightingInfo::ScopedThreadLocalLightCenter scopedLight(
                                            baseLightCenter);
                                    SkCanvas* layerCanvas = workerSurface->getCanvas();
                                    SkAutoCanvasRestore saver(layerCanvas, true);
                                    layerCanvas->androidFramework_setDeviceClipRestriction(
                                            damage.toSkIRect());

                                    AutoLightingInfoRestore restoreLighting(layerNode);
                                    const RenderProperties& properties = layerNode->properties();
                                    const SkRect bounds = SkRect::MakeWH(properties.getWidth(),
                                                                         properties.getHeight());
                                    if (!properties.getClipToBounds() ||
                                        !layerCanvas->quickReject(bounds)) {
                                        layerCanvas->clear(SK_ColorTRANSPARENT);
                                        RenderNodeDrawable root(layerNode, layerCanvas, false);
                                        root.forceDraw(layerCanvas);
                                        drewLayer = true;
                                    }
                                }
                                // SkAutoCanvasRestore & LightingInfo guards are now cleanly
                                // destroyed BEFORE workerSurface is snapshotted and reset!
                                // Snapshot into a Device-free standalone Graphite Image and
                                // release workerSurface BEFORE snap() so workerRecorder never
                                // retains a cross-frame TrackedDevice that RenderThread could
                                // race against on subsequent frames.
                                if (drewLayer) {
                                    res.image = SkSurfaces::AsImageCopy(workerSurface, nullptr,
                                                                        skgpu::Mipmapped::kNo);
                                }
                                workerSurface.reset();
                                if (drewLayer) {
                                    res.recording = workerRecorder->snap();
                                } else {
                                    (void)workerRecorder->snap();
                                }
                                return res;
                            }));
                }

                // Record strictly independent main-thread layers concurrently while workers run.
                for (size_t idx : parallelMainIndices) {
                    RenderNode* layerNode = entries[idx].renderNode.get();
                    if (CC_UNLIKELY(layerNode->getLayerSurface() == nullptr)) {
                        continue;
                    }
                    renderLayerImpl(layerNode, entries[idx].damage);
                }

                // Join worker futures before leaving concurrentGuard scope.
                SkPaint copyPaint;
                copyPaint.setBlendMode(SkBlendMode::kSrc);
                for (auto& fut : futures) {
                    WorkerResult res = fut.get();
                    if (res.node && res.image && res.recording) {
                        // Keep the persistent SkSurface strictly owned by mainRecorder and blit
                        // the worker-rendered standalone Image into it (worker Recording executes
                        // before mainRecorder's Recording via mPendingWorkerRecordings).
                        if (SkSurface* mainLayerSurface = res.node->getLayerSurface()) {
                            SkCanvas* dstCanvas = mainLayerSurface->getCanvas();
                            SkAutoCanvasRestore dstSaver(dstCanvas, true);
                            dstCanvas->resetMatrix();
                            dstCanvas->drawImage(res.image, 0, 0, SkSamplingOptions(), &copyPaint);
                            if (res.node->getSkiaLayer()) {
                                res.node->getSkiaLayer()->hasRenderedSinceRepaint = false;
                            }
                            mPendingWorkerRecordings.push_back(std::move(res.recording));
                        }
                    }
                }
            }

            // Record any ancestor layers that depended on worker-recorded child layers, now that
            // every worker child layer has been blitted into its persistent mainLayerSurface.
            for (size_t idx : postWorkerMainIndices) {
                RenderNode* layerNode = entries[idx].renderNode.get();
                if (CC_UNLIKELY(layerNode->getLayerSurface() == nullptr)) {
                    continue;
                }
                renderLayerImpl(layerNode, entries[idx].damage);
            }

            if (flush) {
                // Flush worker recordings + main recorder cleanly if caller requested immediate flush.
                auto* ctx = mRenderThread.getGraphiteContext();
                if (ctx) {
                    for (auto& workerRec : mPendingWorkerRecordings) {
                        if (workerRec) {
                            skgpu::graphite::InsertRecordingInfo info;
                            info.fRecording = workerRec.get();
                            ctx->insertRecording(info);
                        }
                    }
                    mPendingWorkerRecordings.clear();
                    mRenderThread.flushGraphiteContext(/*syncToCpu=*/false);
                }
            }
            return;
        }
    }

    // Standard single-thread Graphite recording path.
    bool anyRendered = false;
    for (size_t i = 0; i < count; ++i) {
        RenderNode* layerNode = entries[i].renderNode.get();
        if (CC_UNLIKELY(layerNode->getLayerSurface() == nullptr)) {
            continue;
        }
        if (renderLayerImpl(layerNode, entries[i].damage)) {
            anyRendered = true;
        }
    }
    if (flush && anyRendered) {
        ATRACE_NAME("Graphite flush layers");
        mRenderThread.flushGraphiteContext(/*syncToCpu=*/false);
    }
}

bool SkiaGraphiteVulkanPipeline::createOrUpdateLayer(RenderNode* node,
                                                     const DamageAccumulator& damageAccumulator,
                                                     ErrorHandler* errorHandler) {
    const int surfaceWidth = ceilf(node->getWidth() / float(LAYER_SIZE)) * LAYER_SIZE;
    const int surfaceHeight = ceilf(node->getHeight() / float(LAYER_SIZE)) * LAYER_SIZE;

    SkSurface* layer = node->getLayerSurface();
    if (!layer || layer->width() != surfaceWidth || layer->height() != surfaceHeight) {
        SkImageInfo info = SkImageInfo::Make(surfaceWidth, surfaceHeight, getSurfaceColorType(),
                                             kPremul_SkAlphaType, getSurfaceColorSpace());
        SkSurfaceProps props(0, kUnknown_SkPixelGeometry);
        auto* recorder = mRenderThread.getGraphiteRecorder();
        SkASSERT(recorder != nullptr);
        node->setLayerSurface(SkSurfaces::RenderTarget(recorder, info, skgpu::Mipmapped::kNo,
                                                       &props, "HWUI_Layer"));
        if (node->getLayerSurface()) {
            Matrix4 windowTransform;
            damageAccumulator.computeCurrentTransform(&windowTransform);
            node->getSkiaLayer()->inverseTransformInWindow.loadInverse(windowTransform);
        } else {
            String8 cachesOutput;
            mRenderThread.cacheManager().dumpMemoryUsage(cachesOutput,
                                                         &mRenderThread.renderState());
            ALOGE("%s", cachesOutput.c_str());
            if (errorHandler) {
                std::ostringstream err;
                err << "Unable to create Graphite layer for " << node->getName();
                const int maxTextureSize = DeviceInfo::get()->maxTextureSize();
                err << ", size " << info.width() << "x" << info.height() << " max size "
                    << maxTextureSize << " color type " << (int)info.colorType() << " has recorder "
                    << (int)(recorder != nullptr);
                errorHandler->onError(err.str());
            }
        }
        return true;
    }
    return false;
}

bool SkiaGraphiteVulkanPipeline::pinImages(std::vector<SkImage*>& mutableImages) {
    auto* recorder = mRenderThread.getGraphiteRecorder();
    auto* provider = mRenderThread.getGraphiteImageProvider();
    if (!recorder || !provider) {
        return false;
    }
    for (SkImage* image : mutableImages) {
        if (image && !provider->pinImage(recorder, image)) {
            return false;
        }
    }
    return true;
}

void SkiaGraphiteVulkanPipeline::unpinImages() {
    if (auto* provider = mRenderThread.getGraphiteImageProvider()) {
        provider->unpinAll();
    }
}

void SkiaGraphiteVulkanPipeline::prepareToDraw(const RenderThread& thread, Bitmap* bitmap) {
    auto* recorder = thread.getGraphiteRecorder();
    auto* context = thread.getGraphiteContext();
    if (recorder && context && bitmap && !bitmap->isHardware()) {
        ATRACE_FORMAT("Graphite Bitmap#prepareToDraw %dx%d", bitmap->width(), bitmap->height());
        auto image = bitmap->makeImage();
        if (image && recorder->clientImageProvider()) {
            (void)recorder->clientImageProvider()->findOrCreate(recorder, image.get(), {});
            if (auto rec = recorder->snap()) {
                skgpu::graphite::InsertRecordingInfo info;
                info.fRecording = rec.get();
                context->insertRecording(info);
                context->submit(skgpu::graphite::SyncToCpu::kNo);
            }
        }
    }
}

DeferredLayerUpdater* SkiaGraphiteVulkanPipeline::createTextureLayer() {
    mRenderThread.requireGraphiteContext();
    return new DeferredLayerUpdater(mRenderThread.renderState());
}

void SkiaGraphiteVulkanPipeline::onStop() {
    HwuiGraphitePipelineCache::get().syncPipelineDataIfDirty(mRenderThread.getGraphiteContext());
}

[[nodiscard]] android::base::unique_fd SkiaGraphiteVulkanPipeline::flush() {
    int fence = -1;
    auto& rtWaits = mRenderThread.pendingGraphiteWaitSemaphores();
    if (!rtWaits.empty()) {
        mPendingWaitSemaphores.insert(mPendingWaitSemaphores.end(), rtWaits.begin(), rtWaits.end());
        rtWaits.clear();
    }
    vulkanManager().createReleaseFenceGraphite(&fence, mRenderThread.getGraphiteContext(),
                                               mRenderThread.getGraphiteRecorder(),
                                               mPendingWaitSemaphores);
    return android::base::unique_fd(fence);
}

bool SkiaGraphiteVulkanPipeline::setSurface(ANativeWindow* surface, SwapBehavior /*swapBehavior*/) {
    mNativeWindow = surface;

    if (mVkSurface) {
        vulkanManager().destroySurface(mVkSurface);
        mVkSurface = nullptr;
    }

    if (surface) {
        mRenderThread.requireGraphiteContext();
        mVkSurface = vulkanManager().createGraphiteSurface(
                surface, mColorMode, mSurfaceColorSpace, mSurfaceColorType,
                mRenderThread.getGraphiteContext(), mRenderThread.getGraphiteRecorder(),
                mRenderThread.getGraphiteContextAlive(), 0);
    }

    return mVkSurface != nullptr;
}

void SkiaGraphiteVulkanPipeline::setTargetSdrHdrRatio(float ratio) {
    SkiaPipeline::setTargetSdrHdrRatio(ratio);
    if (mVkSurface) {
        mVkSurface->setColorSpace(mSurfaceColorSpace);
    }
}

bool SkiaGraphiteVulkanPipeline::isSurfaceReady() {
    return CC_UNLIKELY(mVkSurface != nullptr);
}

bool SkiaGraphiteVulkanPipeline::isContextReady() {
    return CC_LIKELY(vulkanManager().hasVkContext() && mRenderThread.getGraphiteContext() != nullptr);
}

void SkiaGraphiteVulkanPipeline::invokeFunctor(const RenderThread& /*thread*/, Functor* functor) {
    VkInteropFunctorDrawable::vkInvokeFunctor(functor);
}

sk_sp<Bitmap> SkiaGraphiteVulkanPipeline::allocateHardwareBitmap(RenderThread& /*renderThread*/,
                                                                 SkBitmap& /*skBitmap*/) {
    LOG_ALWAYS_FATAL("Unimplemented");
    return nullptr;
}

namespace {

struct GraphiteHardwareBufferReleaseCtx {
    RenderThread* renderThread = nullptr;
    skgpu::graphite::BackendTexture backendTex;
    skgpu::graphite::Context* graphiteContext = nullptr;
    std::shared_ptr<std::atomic<bool>> graphiteContextAlive;
    AHardwareBuffer* ahb = nullptr;
};

void releaseGraphiteHardwareBufferTex(SkSurfaces::ReleaseContext rawCtx) {
    auto* ctx = static_cast<GraphiteHardwareBufferReleaseCtx*>(rawCtx);
    if (!ctx) {
        return;
    }

    auto doDelete = [ctx]() {
        if (ctx->backendTex.isValid() && ctx->graphiteContext && ctx->graphiteContextAlive &&
            ctx->graphiteContextAlive->load(std::memory_order_acquire)) {
            ctx->graphiteContext->deleteBackendTexture(ctx->backendTex);
        }
        if (ctx->ahb) {
            AHardwareBuffer_release(ctx->ahb);
        }
        delete ctx;
    };

    if (!ctx->graphiteContext || !ctx->graphiteContextAlive ||
        !ctx->graphiteContextAlive->load(std::memory_order_acquire)) {
        if (ctx->ahb) {
            AHardwareBuffer_release(ctx->ahb);
        }
        delete ctx;
        return;
    }

    if (RenderThread::isCurrent()) {
        doDelete();
    } else if (ctx->renderThread) {
        ctx->renderThread->queue().post(std::move(doDelete));
    } else {
        if (ctx->ahb) {
            AHardwareBuffer_release(ctx->ahb);
        }
        delete ctx;
    }
}

}  // namespace

void SkiaGraphiteVulkanPipeline::releaseBufferSurface() {
    mBufferSurface.reset();
    mBufferColorSpace.reset();
}

void SkiaGraphiteVulkanPipeline::setHardwareBuffer(AHardwareBuffer* buffer) {
    releaseBufferSurface();
    if (mHardwareBuffer) {
        AHardwareBuffer_release(mHardwareBuffer);
        mHardwareBuffer = nullptr;
    }
    if (buffer) {
        AHardwareBuffer_acquire(buffer);
        mHardwareBuffer = buffer;
    }
}

sk_sp<SkSurface> SkiaGraphiteVulkanPipeline::getBufferSkSurface(
        const HardwareBufferRenderParams& bufferParams) {
    auto bufferColorSpace = bufferParams.getColorSpace();
    if (mBufferSurface == nullptr || mBufferColorSpace == nullptr ||
        !SkColorSpace::Equals(mBufferColorSpace.get(), bufferColorSpace.get())) {
        releaseBufferSurface();
        auto* recorder = mRenderThread.getGraphiteRecorder();
        auto* context = mRenderThread.getGraphiteContext();
        if (!recorder || !context || !mHardwareBuffer) {
            return nullptr;
        }
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(mHardwareBuffer, &desc);
        const bool isProtected = (desc.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) != 0;
        const SkISize dims = SkISize::Make(static_cast<int32_t>(desc.width),
                                           static_cast<int32_t>(desc.height));
        skgpu::graphite::BackendTexture backendTex = recorder->createBackendTexture(
                mHardwareBuffer, /*isRenderable=*/true, isProtected, dims,
                /*fromAndroidWindow=*/true);
        if (!backendTex.isValid()) {
            return nullptr;
        }
        AHardwareBuffer_acquire(mHardwareBuffer);
        auto* releaseCtx = new GraphiteHardwareBufferReleaseCtx{
                .renderThread = &mRenderThread,
                .backendTex = backendTex,
                .graphiteContext = context,
                .graphiteContextAlive = mRenderThread.getGraphiteContextAlive(),
                .ahb = mHardwareBuffer,
        };
        mBufferSurface = SkSurfaces::WrapBackendTexture(
                recorder, backendTex, bufferColorSpace, nullptr, releaseGraphiteHardwareBufferTex,
                releaseCtx, "HWUI_HardwareBufferSurface");
        if (!mBufferSurface) {
            releaseBufferSurface();
            return nullptr;
        }
        mBufferColorSpace = bufferColorSpace;
    }
    return mBufferSurface;
}

void SkiaGraphiteVulkanPipeline::onContextDestroyed() {
    releaseBufferSurface();
    releaseWorkerRecorders();
    if (mVkSurface) {
        vulkanManager().destroySurface(mVkSurface);
        mVkSurface = nullptr;
    }
}

const SkM44& SkiaGraphiteVulkanPipeline::getPixelSnapMatrix() const {
    if (mVkSurface) {
        return mVkSurface->getPixelSnapMatrix();
    }
    static const SkM44 sSnapMatrix = VulkanSurface::GetPixelSnapMatrix(SkISize::MakeEmpty(), 0);
    return sSnapMatrix;
}

void SkiaGraphiteVulkanPipeline::dumpResourceCacheUsage() const {
    auto* ctx = mRenderThread.getGraphiteContext();
    auto* rec = mRenderThread.getGraphiteRecorder();
    if (!ctx || !rec) {
        return;
    }
    ALOGD("Graphite Resource Cache Usage: Context %.2f / %.2f MB, Recorder %.2f / %.2f MB",
          ctx->currentBudgetedBytes() / (1024.0f * 1024.0f),
          ctx->maxBudgetedBytes() / (1024.0f * 1024.0f),
          rec->currentBudgetedBytes() / (1024.0f * 1024.0f),
          rec->maxBudgetedBytes() / (1024.0f * 1024.0f));
}

}  // namespace skiapipeline
}  // namespace uirenderer
}  // namespace android
