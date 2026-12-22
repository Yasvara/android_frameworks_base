/*
 * Copyright (C) 2026 The Android Open Source Project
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

#define LOG_TAG "PowerAttributionServiceJNI"

#include <android-base/logging.h>
#include <bpf/BpfMap.h>
#include <bpf_wattson.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/ScopedLocalRef.h>
#include <nativehelper/ScopedPrimitiveArray.h>

#include <algorithm>
#include <fstream>
#include <string>
#include <vector>

#include "jni.h"
#include "yasvara_power_bpf.h"

static_assert(sizeof(YasvaraWattsonKey) == sizeof(struct process_key),
              "YasvaraWattsonKey ABI mismatch");
static_assert(sizeof(YasvaraWattsonAttrib) == sizeof(struct process_attribution),
              "YasvaraWattsonAttrib ABI mismatch");

namespace android {
static const char* SOC_MAP_PATH = "/sys/fs/bpf/wattson/map_wattson_global_soc_map";
static const char* ATTRIB_MAP_PATH = "/sys/fs/bpf/wattson/map_wattson_process_attribution_map";

static bpf::BpfMap<uint32_t, struct global_soc_state> gSocMap;
static android::base::unique_fd gProcessAttributionMapFd;

static jboolean nativeInit(JNIEnv* env, jobject) {
    gSocMap.init(SOC_MAP_PATH);
    if (!gSocMap.isValid()) {
        PLOG(INFO) << "PowerAttribution BPF maps not found. Feature is disabled on this device.";
        return JNI_FALSE;
    }

    gProcessAttributionMapFd.reset(android::bpf::bpfFdGet(ATTRIB_MAP_PATH, 0));
    if (gProcessAttributionMapFd.get() < 0) {
        PLOG(WARNING) << "Failed to open PowerAttribution Process Attribution map at "
                      << ATTRIB_MAP_PATH;
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jlongArray nativePollEnergy(JNIEnv* env, jobject) {
    if (gProcessAttributionMapFd.get() < 0) {
        PLOG(WARNING) << "nativePollEnergy: BPF process attribution map FD is not valid";
        return nullptr;
    }

    std::vector<jlong> flattened;
    int count = 0;
    constexpr uint32_t BATCH_SIZE = 64;
    struct process_key keys[BATCH_SIZE];
    struct process_attribution values[BATCH_SIZE][MAX_CPUS];

    struct process_key in_batch;
    struct process_key out_batch;
    void* in_ptr = nullptr;
    int res = 0;
    int err = 0;

    do {
        uint32_t batch_count = BATCH_SIZE;
        res = android::bpf::batchLookupAndDelete(gProcessAttributionMapFd, in_ptr, &out_batch, keys,
                                                 values, &batch_count);
        err = errno;

        // batchLookupAndDelete() returns res = -1 with err == ENOENT while populating the final
        // batch_count items and end of the map was reached during the syscall
        if (res == 0 || err == ENOENT) {
            count += batch_count;
            const size_t base = flattened.size();
            flattened.resize(base + static_cast<size_t>(batch_count) * 3);
            const size_t written = yasvara_wattson_reduce_batch(
                    reinterpret_cast<const YasvaraWattsonKey*>(keys),
                    reinterpret_cast<const YasvaraWattsonAttrib*>(&values[0][0]),
                    batch_count, MAX_CPUS,
                    reinterpret_cast<int64_t*>(flattened.data() + base));
            flattened.resize(base + written);
            in_batch = out_batch;
            in_ptr = &in_batch;
        } else {
            PLOG(WARNING) << "bpf::batchLookupAndDelete failed";
        }
    } while (res == 0);

    if (count > 0) {
        LOG(DEBUG) << "Consumed " << count
                   << " combined attribution entries from BPF (Per-CPU aggregated)";
    }

    if (flattened.empty()) return nullptr;

    jlongArray result = env->NewLongArray(flattened.size());
    env->SetLongArrayRegion(result, 0, flattened.size(), flattened.data());
    return result;
}

static void nativeSetTopology(JNIEnv* env, jobject, jintArray jCpuToPolicy) {
    if (!gSocMap.isValid()) return;

    ScopedIntArrayRO cpuToPolicy(env, jCpuToPolicy);
    if (cpuToPolicy.get() == nullptr) {
        jniThrowException(env, "java/lang/IllegalArgumentException", "invalid cpuToPolicy array");
        return;
    }
    jsize numCpus = cpuToPolicy.size();
    if (numCpus > MAX_CPUS) {
        numCpus = MAX_CPUS;
    }

    uint32_t zero = 0;
    struct global_soc_state soc = {};
    auto read_res = gSocMap.readValue(zero);
    if (read_res.ok()) {
        soc = read_res.value();
    }

    yasvara_wattson_compress_topology(
            reinterpret_cast<const int32_t*>(cpuToPolicy.get()),
            static_cast<size_t>(numCpus), MAX_POLICIES, soc.cpu_to_policy);
    soc.initialized = 1;

    auto res = gSocMap.writeValue(zero, soc, BPF_ANY);
    if (!res.ok()) {
        PLOG(ERROR) << "Failed to write global_soc_map topology: " << res.error().message();
    }
}

static const JNINativeMethod gMethods[] = {
        {"nativeInit", "()Z", (void*)nativeInit},
        {"nativePollEnergy", "()[J", (void*)nativePollEnergy},
        {"nativeSetTopology", "([I)V", (void*)nativeSetTopology},
};

int register_android_server_power_stats_attribution_PowerAttributionService(JNIEnv* env) {
    return jniRegisterNativeMethods(env,
                                    "com/android/server/power/stats/attribution/"
                                    "PowerAttributionService",
                                    gMethods, NELEM(gMethods));
}

} // namespace android
