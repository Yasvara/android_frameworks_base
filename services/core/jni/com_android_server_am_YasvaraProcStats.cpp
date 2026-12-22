// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraProcStats"

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>

#include <atomic>

#include "core_jni_helpers.h"
#include "rust_proc_stats/include/yasvara_proc_stats.h"

namespace android {

namespace {

static std::atomic<long> gJiffyMillis{-1};

static long getJiffyMillis() {
    long cached = gJiffyMillis.load(std::memory_order_relaxed);
    if (cached > 0) {
        return cached;
    }
    long ticks = sysconf(_SC_CLK_TCK);
    long ms = (ticks > 0) ? (1000L / ticks) : 10L;
    if (ms <= 0) {
        ms = 1L;
    }
    gJiffyMillis.store(ms, std::memory_order_relaxed);
    return ms;
}

static ssize_t readProcFile(const char* path, uint8_t* buf, size_t cap) {
    int fd = TEMP_FAILURE_RETRY(open(path, O_RDONLY | O_CLOEXEC));
    if (fd < 0) {
        return -1;
    }
    size_t total = 0;
    while (total < cap) {
        ssize_t n = TEMP_FAILURE_RETRY(read(fd, buf + total, cap - total));
        if (n <= 0) {
            break;
        }
        total += static_cast<size_t>(n);
    }
    close(fd);
    return static_cast<ssize_t>(total);
}

static jlong nativeGetCpuTimeForPid(JNIEnv* /* env */, jclass /* clazz */, jint pid) {
    if (pid <= 0) {
        return -1;
    }
    char path[48];
    int n = snprintf(path, sizeof(path), "/proc/%d/stat", static_cast<int>(pid));
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(path)) {
        return -1;
    }
    uint8_t buf[1024];
    ssize_t len = readProcFile(path, buf, sizeof(buf));
    if (len <= 0) {
        return -1;
    }
    YasvaraPidStat st{};
    if (!yasvara_proc_stats_parse_pid_stat(buf, static_cast<size_t>(len), &st)) {
        return -1;
    }
    const uint64_t ticks = st.utime + st.stime;
    return static_cast<jlong>(ticks * static_cast<uint64_t>(getJiffyMillis()));
}

static jlong nativeGetCpuDelayTimeForPid(JNIEnv* /* env */, jclass /* clazz */, jint pid) {
    if (pid <= 0) {
        return -1;
    }
    char path[64];
    int n = snprintf(path, sizeof(path), "/proc/%d/schedstat", static_cast<int>(pid));
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(path)) {
        return -1;
    }
    uint8_t buf[256];
    ssize_t len = readProcFile(path, buf, sizeof(buf));
    if (len <= 0) {
        return -1;
    }
    uint64_t wait_ns = 0;
    if (!yasvara_proc_stats_parse_schedstat(buf, static_cast<size_t>(len), &wait_ns)) {
        return -1;
    }
    return static_cast<jlong>(wait_ns / 1000000ULL);
}

static jboolean nativeReadSystemCpuTotals(JNIEnv* env, jclass /* clazz */, jlongArray out7) {
    if (out7 == nullptr || env->GetArrayLength(out7) < 7) {
        return JNI_FALSE;
    }
    uint8_t buf[512];
    ssize_t len = readProcFile("/proc/stat", buf, sizeof(buf));
    if (len <= 0) {
        return JNI_FALSE;
    }
    YasvaraProcStatTotals totals{};
    if (!yasvara_proc_stats_parse_proc_stat(buf, static_cast<size_t>(len), &totals)) {
        return JNI_FALSE;
    }
    const uint64_t jiffyMs = static_cast<uint64_t>(getJiffyMillis());
    jlong vals[7] = {
        static_cast<jlong>(totals.user * jiffyMs),
        static_cast<jlong>(totals.nice * jiffyMs),
        static_cast<jlong>(totals.system * jiffyMs),
        static_cast<jlong>(totals.idle * jiffyMs),
        static_cast<jlong>(totals.iowait * jiffyMs),
        static_cast<jlong>(totals.irq * jiffyMs),
        static_cast<jlong>(totals.softirq * jiffyMs),
    };
    env->SetLongArrayRegion(out7, 0, 7, vals);
    return JNI_TRUE;
}

static const JNINativeMethod gMethods[] = {
    {"nativeGetCpuTimeForPid", "(I)J", (void*)nativeGetCpuTimeForPid},
    {"nativeGetCpuDelayTimeForPid", "(I)J", (void*)nativeGetCpuDelayTimeForPid},
    {"nativeReadSystemCpuTotals", "([J)Z", (void*)nativeReadSystemCpuTotals},
};

}  // namespace

int register_com_android_server_am_YasvaraProcStats(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/am/YasvaraProcStats", gMethods, NELEM(gMethods));
}

}  // namespace android
