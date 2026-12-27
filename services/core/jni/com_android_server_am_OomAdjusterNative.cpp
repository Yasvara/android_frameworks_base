// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "OomAdjusterNative"

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>

#include <atomic>

#include "core_jni_helpers.h"
#include "rust_oom_adj/include/yasvara_oom_adj.h"

namespace android {

namespace {

static jint nativeAdjToSlot(jint adj) {
    return static_cast<jint>(yasvara_oom_adj_to_slot(static_cast<int32_t>(adj)));
}

static jint nativeGraphAllocNode() {
    return static_cast<jint>(yasvara_oom_graph_alloc_node());
}

static void nativeGraphFreeNode(jint nodeId) {
    if (nodeId >= 0) {
        yasvara_oom_graph_free_node(static_cast<uint32_t>(nodeId));
    }
}

static jint nativeGraphAddEdge(jint fromId, jint toId) {
    if (fromId < 0 || toId < 0) {
        return -1;
    }
    return static_cast<jint>(
        yasvara_oom_graph_add_edge(static_cast<uint32_t>(fromId), static_cast<uint32_t>(toId)));
}

static jint nativeGraphRemoveEdge(jint fromId, jint toId) {
    if (fromId < 0 || toId < 0) {
        return -1;
    }
    return static_cast<jint>(
        yasvara_oom_graph_remove_edge(static_cast<uint32_t>(fromId), static_cast<uint32_t>(toId)));
}

static void nativeGraphClearEdges(jint fromId) {
    if (fromId >= 0) {
        yasvara_oom_graph_clear_edges(static_cast<uint32_t>(fromId));
    }
}

static jint nativeGraphBfsReachable(JNIEnv* env, jclass, jintArray rootsArr, jint rootsLen,
                                    jintArray outArr) {
    if (rootsArr == nullptr || outArr == nullptr || rootsLen <= 0) {
        return 0;
    }
    const jsize outLen = env->GetArrayLength(outArr);
    if (outLen <= 0) {
        return 0;
    }
    jint* roots = static_cast<jint*>(env->GetPrimitiveArrayCritical(rootsArr, nullptr));
    if (roots == nullptr) {
        return 0;
    }
    jint* out = static_cast<jint*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    if (out == nullptr) {
        env->ReleasePrimitiveArrayCritical(rootsArr, roots, JNI_ABORT);
        return 0;
    }
    const int32_t count = yasvara_oom_graph_bfs_reachable(
        reinterpret_cast<const int32_t*>(roots), static_cast<size_t>(rootsLen),
        reinterpret_cast<int32_t*>(out), static_cast<size_t>(outLen));
    env->ReleasePrimitiveArrayCritical(outArr, out, 0);
    env->ReleasePrimitiveArrayCritical(rootsArr, roots, JNI_ABORT);
    return static_cast<jint>(count);
}

// Yasvara Wave 3C: Hardware L3 MPAM task isolation (bg = 2/6 ways 0x03, fg = 6/6 ways 0x3f).
// Uses lazy-opened cached fds (-1 = uninitialized, -2 = unavailable). Zero heap allocs.
static std::atomic<int> gMpamBgFd{-1};
static std::atomic<int> gMpamFgFd{-1};

static int getMpamFd(std::atomic<int>& cache, const char* path) {
    int fd = cache.load(std::memory_order_relaxed);
    if (fd >= 0 || fd == -2) {
        return fd;
    }
    int opened = TEMP_FAILURE_RETRY(open(path, O_WRONLY | O_CLOEXEC));
    if (opened < 0) {
        if (errno == EACCES || errno == EPERM) {
            cache.store(-2, std::memory_order_relaxed);
        }
        return -2;
    }
    int expected = -1;
    if (!cache.compare_exchange_strong(expected, opened, std::memory_order_release,
                                       std::memory_order_relaxed)) {
        close(opened);
        return expected;
    }
    return opened;
}

static void nativeSetMpamGroup(jint pid, jboolean isBg) {
    if (pid <= 0) {
        return;
    }
    const int fd = isBg
        ? getMpamFd(gMpamBgFd, "/config/qcom_mpam/bg/tasks")
        : getMpamFd(gMpamFgFd, "/config/qcom_mpam/fg/tasks");
    if (fd < 0) {
        return;
    }
    char buf[16];
    const int len = snprintf(buf, sizeof(buf), "%d", static_cast<int>(pid));
    if (len > 0 && len < static_cast<int>(sizeof(buf))) {
        (void)TEMP_FAILURE_RETRY(write(fd, buf, static_cast<size_t>(len)));
    }
}

static void nativeGraphSetHighPrio(jint nodeId, jboolean isHighPrio) {
    if (nodeId >= 0) {
        yasvara_oom_graph_set_high_prio(static_cast<uint32_t>(nodeId), isHighPrio ? 1u : 0u);
    }
}

static const JNINativeMethod gMethods[] = {
    {"nativeAdjToSlot", "(I)I", (void*)nativeAdjToSlot},
    {"nativeGraphAllocNode", "()I", (void*)nativeGraphAllocNode},
    {"nativeGraphFreeNode", "(I)V", (void*)nativeGraphFreeNode},
    {"nativeGraphAddEdge", "(II)I", (void*)nativeGraphAddEdge},
    {"nativeGraphRemoveEdge", "(II)I", (void*)nativeGraphRemoveEdge},
    {"nativeGraphClearEdges", "(I)V", (void*)nativeGraphClearEdges},
    {"nativeGraphSetHighPrio", "(IZ)V", (void*)nativeGraphSetHighPrio},
    {"nativeGraphBfsReachable", "([II[I)I", (void*)nativeGraphBfsReachable},
    {"nativeSetMpamGroup", "(IZ)V", (void*)nativeSetMpamGroup},
};

}  // namespace

int register_com_android_server_am_psc_OomAdjusterNative(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/am/psc/OomAdjusterNative", gMethods, NELEM(gMethods));
}

}  // namespace android
