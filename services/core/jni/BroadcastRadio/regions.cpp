/**
 * Copyright (C) 2017 The Android Open Source Project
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

#define LOG_TAG "BroadcastRadioService.regions.jni"
#define LOG_NDEBUG 0

#include "regions.h"

#include <broadcastradio-utils-1x/Utils.h>
#include <utils/Log.h>

#include "yasvara_media_hal.h"

namespace android {
namespace server {
namespace BroadcastRadio {
namespace regions {

namespace utils = hardware::broadcastradio::utils;

using hardware::hidl_vec;

using V1_0::BandConfig;
using V1_0::Deemphasis;
using V1_0::Rds;

std::vector<RegionalBandConfig> mapRegions(const hidl_vec<BandConfig>& bands) {
    ALOGV("%s", __func__);

    std::vector<YasvaraRadioBandInput> inputs;
    inputs.reserve(bands.size());
    for (const auto& band : bands) {
        const bool fm = utils::isFm(band.type);
        inputs.push_back(YasvaraRadioBandInput{
                .band_type = static_cast<uint32_t>(band.type),
                .lower_limit = band.lowerLimit,
                .upper_limit = band.upperLimit,
                .spacings = band.spacings.data(),
                .spacings_len = band.spacings.size(),
                .fm_deemphasis = fm ? static_cast<uint32_t>(band.ext.fm.deemphasis) : 0u,
                .fm_rds = fm ? static_cast<uint32_t>(band.ext.fm.rds) : 0u,
        });
    }

    YasvaraRadioMappedBand stackOut[32];
    std::vector<YasvaraRadioMappedBand> heapOut;
    YasvaraRadioMappedBand* outBuf = stackOut;
    size_t total = yasvara_radio_map_regions(inputs.data(), inputs.size(), outBuf, 32);
    if (total > 32) {
        heapOut.resize(total);
        outBuf = heapOut.data();
        total = yasvara_radio_map_regions(inputs.data(), inputs.size(), outBuf, total);
    }

    std::vector<RegionalBandConfig> out;
    out.reserve(total);
    for (size_t i = 0; i < total; ++i) {
        const auto& m = outBuf[i];
        BandConfig cfg = bands[m.source_band_index];
        cfg.lowerLimit = m.lower_limit;
        cfg.upperLimit = m.upper_limit;
        cfg.spacings = hidl_vec<uint32_t>({m.spacing});
        if (utils::isFm(cfg.type)) {
            cfg.ext.fm.deemphasis = static_cast<Deemphasis>(m.fm_deemphasis);
            cfg.ext.fm.rds = static_cast<Rds>(m.fm_rds);
        }
        out.push_back({static_cast<Region>(m.region), std::move(cfg)});
    }

    ALOGI("Mapped %zu tuner bands to %zu regional bands", bands.size(), out.size());
    return out;
}

} // namespace regions
} // namespace BroadcastRadio
} // namespace server
} // namespace android
