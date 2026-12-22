/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * Minimal C++ ABI bridge for Android `libgui` / `libbinder` C++-only APIs
 * (`SurfaceComposerClient`, `SurfaceControl`, `Surface`, `DisplayEventReceiver`,
 * `ProcessState`, `IServiceManager`) consumed by the Pure Rust `bootanimation`.
 */

#define LOG_TAG "BootAnimation"

#include <csignal>
#include <cstdint>
#include <cstring>
#include <inttypes.h>
#include <memory>
#include <sstream>
#include <string>
#include <unistd.h>
#include <utility>
#include <vector>

#include <android-base/properties.h>
#include <binder/IBinder.h>
#include <binder/IServiceManager.h>
#include <binder/ProcessState.h>
#include <gui/DisplayEventReceiver.h>
#include <gui/ISurfaceComposer.h>
#include <gui/Surface.h>
#include <gui/SurfaceComposerClient.h>
#include <ui/DisplayMode.h>
#include <ui/LayerStack.h>
#include <ui/PixelFormat.h>
#include <ui/Rect.h>
#include <ui/Rotation.h>
#include <utils/Log.h>
#include <utils/SystemClock.h>

using namespace android;

extern "C" {

struct BootAnimDisplayC {
    void* native_window; // ANativeWindow* (borrowed from sp<Surface>)
    int32_t width;
    int32_t height;
    uint64_t display_id;
};

struct BootAnimSurfaceHandle;

} // extern "C"

namespace {

class SfDeathRecipient : public IBinder::DeathRecipient {
public:
    void binderDied(const wp<IBinder>&) override {
        SLOGD("SurfaceFlinger died, exiting...");
        kill(getpid(), SIGKILL);
    }
};

struct DisplayEntry {
    sp<IBinder> token;
    sp<SurfaceControl> control;
    sp<Surface> surface;
    int32_t width = 0;
    int32_t height = 0;
    uint64_t display_id = 0;
};

ui::Rotation parseOrientationProp(uint64_t primaryDisplayId) {
    std::ostringstream ss;
    ss << "ro.bootanim.set_orientation_" << primaryDisplayId;
    std::string val = android::base::GetProperty(ss.str(), "");
    if (val.empty()) {
        val = android::base::GetProperty("ro.bootanim.set_orientation_logical_0", "");
    }
    if (val == "ORIENTATION_90") return ui::ROTATION_90;
    if (val == "ORIENTATION_180") return ui::ROTATION_180;
    if (val == "ORIENTATION_270") return ui::ROTATION_270;
    return ui::ROTATION_0;
}

void clampSize(int32_t& w, int32_t& h, int32_t maxW, int32_t maxH) {
    if (h <= 0 || w <= 0) return;
    const float aspect = static_cast<float>(w) / static_cast<float>(h);
    if (maxW > 0 && w > maxW) {
        w = maxW;
        h = static_cast<int32_t>(static_cast<float>(maxW) / aspect);
    }
    if (maxH > 0 && h > maxH) {
        h = maxH;
        w = static_cast<int32_t>(static_cast<float>(maxH) * aspect);
    }
}

} // namespace

struct BootAnimSurfaceHandle {
    sp<SurfaceComposerClient> session;
    sp<SfDeathRecipient> deathRecipient;
    std::vector<DisplayEntry> displays;
    std::unique_ptr<DisplayEventReceiver> eventReceiver;
    int32_t maxWidth = 0;
    int32_t maxHeight = 0;
};

extern "C" {

void bootanim_binder_init_and_wait_sf(void) {
    ProcessState::self()->startThreadPool();
    const int64_t waitStart = elapsedRealtime();
    sp<IServiceManager> sm = defaultServiceManager();
    const String16 name("SurfaceFlinger");
    constexpr int kSleepMs = 100;
    int retry = 0;
    while (sm->checkService(name) == nullptr) {
        retry++;
        if ((retry % 10) == 0) {
            ALOGW("Waiting for SurfaceFlinger, waited for %" PRId64 " ms",
                  elapsedRealtime() - waitStart);
        }
        usleep(kSleepMs * 1000);
    }
    const int64_t waited = elapsedRealtime() - waitStart;
    if (waited > kSleepMs) {
        ALOGI("Waiting for SurfaceFlinger took %" PRId64 " ms", waited);
    }
}

int32_t bootanim_check_audio_service(void) {
    sp<IServiceManager> sm = defaultServiceManager();
    return (sm != nullptr && sm->checkService(String16("audio")) != nullptr) ? 1 : 0;
}

BootAnimSurfaceHandle* bootanim_surface_open(int32_t max_w, int32_t max_h, int32_t multidisplay,
                                             BootAnimDisplayC* out_displays,
                                             size_t max_displays, size_t* out_count) {
    if (!out_displays || !out_count || max_displays == 0) return nullptr;
    *out_count = 0;

    auto handle = std::make_unique<BootAnimSurfaceHandle>();
    handle->maxWidth = max_w;
    handle->maxHeight = max_h;
    handle->session = sp<SurfaceComposerClient>::make();
    handle->deathRecipient = sp<SfDeathRecipient>::make();

    status_t err = handle->session->linkToComposerDeath(handle->deathRecipient);
    if (err != NO_ERROR) {
        ALOGE("linkToComposerDeath failed (%d)", err);
        return nullptr;
    }

    auto displayIds = SurfaceComposerClient::getPhysicalDisplayIds();
    if (displayIds.empty()) {
        ALOGE("Failed to get ID for any displays");
        return nullptr;
    }
    if (!multidisplay && displayIds.size() > 1) {
        displayIds.resize(1);
    }

    const ui::Rotation orientation = parseOrientationProp(displayIds[0].value);
    size_t count = 0;

    for (size_t idx = 0; idx < displayIds.size() && count < max_displays; ++idx) {
        auto token = SurfaceComposerClient::getPhysicalDisplayToken(displayIds[idx]);
        if (!token) {
            ALOGE("Failed to get display token for display %" PRIu64, displayIds[idx].value);
            return nullptr;
        }
        ui::DisplayMode mode;
        if (SurfaceComposerClient::getActiveDisplayMode(token, &mode) != NO_ERROR) {
            ALOGE("Failed to get active display mode for display %zu", idx);
            return nullptr;
        }
        int32_t w = mode.resolution.getWidth();
        int32_t h = mode.resolution.getHeight();
        clampSize(w, h, max_w, max_h);

        sp<SurfaceControl> sc = handle->session->createSurface(
                String8("BootAnimation"), w, h, PIXEL_FORMAT_RGB_565,
                ISurfaceComposerClient::eOpaque);
        if (!sc) {
            ALOGE("bootanimation: failed to create SurfaceControl");
            return nullptr;
        }

        const ui::LayerStack stack = ui::LayerStack::fromValue(static_cast<uint32_t>(idx));
        SurfaceComposerClient::Transaction t;
        t.setDisplayLayerStack(token, stack);
        t.setLayerStack(sc, stack).setLayer(sc, 0x40000000).apply();

        if (orientation != ui::ROTATION_0) {
            if (orientation == ui::ROTATION_90 || orientation == ui::ROTATION_270) {
                std::swap(w, h);
                sc->updateDefaultBufferSize(w, h);
            }
            Rect rect(0, 0, w, h);
            SurfaceComposerClient::Transaction rt;
            rt.setDisplayProjection(token, orientation, rect, rect);
            rt.apply();
        }

        sp<Surface> surf = sc->getSurface();
        if (!surf) {
            ALOGE("bootanimation: failed to get Surface");
            return nullptr;
        }

        DisplayEntry entry;
        entry.token = token;
        entry.control = sc;
        entry.surface = surf;
        entry.width = w;
        entry.height = h;
        entry.display_id = displayIds[idx].value;
        handle->displays.push_back(entry);

        out_displays[count].native_window = static_cast<ANativeWindow*>(surf.get());
        out_displays[count].width = w;
        out_displays[count].height = h;
        out_displays[count].display_id = displayIds[idx].value;
        count++;
    }

    handle->eventReceiver = std::make_unique<DisplayEventReceiver>();
    if (handle->eventReceiver->initCheck() != NO_ERROR) {
        handle->eventReceiver.reset();
    }

    *out_count = count;
    return handle.release();
}

int32_t bootanim_surface_poll_hotplug(BootAnimSurfaceHandle* handle,
                                      int32_t* out_new_w, int32_t* out_new_h) {
    if (!handle || !handle->eventReceiver || handle->displays.empty()) return 0;
    DisplayEventReceiver::Event buf[32];
    int32_t resized = 0;
    ssize_t n;
    while ((n = handle->eventReceiver->getEvents(buf, 32)) > 0) {
        for (ssize_t i = 0; i < n; ++i) {
            if (buf[i].header.type != DisplayEventType::DISPLAY_EVENT_HOTPLUG ||
                !buf[i].hotplug.connected) {
                continue;
            }
            auto token = SurfaceComposerClient::getPhysicalDisplayToken(buf[i].header.displayId);
            auto& primary = handle->displays.front();
            if (token != primary.token) continue;
            ui::DisplayMode mode;
            if (SurfaceComposerClient::getActiveDisplayMode(primary.token, &mode) == NO_ERROR) {
                int32_t w = mode.resolution.getWidth();
                int32_t h = mode.resolution.getHeight();
                clampSize(w, h, handle->maxWidth, handle->maxHeight);
                if (w != primary.width || h != primary.height) {
                    primary.width = w;
                    primary.height = h;
                    if (out_new_w) *out_new_w = w;
                    if (out_new_h) *out_new_h = h;
                    resized = 1;
                }
            }
        }
    }
    return resized;
}

void bootanim_surface_resize(BootAnimSurfaceHandle* handle, size_t idx, int32_t w, int32_t h) {
    if (!handle || idx >= handle->displays.size()) return;
    handle->displays[idx].width = w;
    handle->displays[idx].height = h;
    handle->displays[idx].control->updateDefaultBufferSize(w, h);
}

void bootanim_surface_set_crop(BootAnimSurfaceHandle* handle, size_t idx,
                               int32_t top, int32_t width, int32_t height) {
    if (!handle || idx >= handle->displays.size()) return;
    SurfaceComposerClient::Transaction()
            .setCrop(handle->displays[idx].control, Rect(0, top, width, height))
            .apply();
}

void bootanim_surface_commit_inset(BootAnimSurfaceHandle* handle, size_t idx,
                                   int32_t inset, int32_t width, int32_t height) {
    if (!handle || idx >= handle->displays.size()) return;
    auto& d = handle->displays[idx];
    Rect layerStackRect(0, 0, width, height - inset);
    Rect displayRect(0, inset, width, height);
    SurfaceComposerClient::Transaction t;
    t.setPosition(d.control, 0, -inset)
            .setCrop(d.control, Rect(0, inset, width, height));
    t.setDisplayProjection(d.token, ui::ROTATION_0, layerStackRect, displayRect);
    t.apply();
}

void bootanim_surface_close(BootAnimSurfaceHandle* handle) {
    delete handle;
}

} // extern "C"
