// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraBroadcastHeap"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>
#include <stdlib.h>

#include "core_jni_helpers.h"
#include "rust_broadcast_queue/include/yasvara_broadcast_queue.h"

namespace android {

namespace {

struct NativeHeapArena {
    uint8_t* mem;
    size_t len;
};

static jlong nativeCreate(JNIEnv* /* env */, jclass /* clazz */, jint maxQueues) {
    if (maxQueues <= 0 || maxQueues > 16384) {
        return 0;
    }
    uint32_t tableCap = 16;
    const uint32_t minCap = static_cast<uint32_t>(maxQueues) * 2U;
    while (tableCap < minCap && tableCap < 65536U) {
        tableCap <<= 1;
    }
    YasvaraBroadcastHeapConfig cfg{
        .max_queues = static_cast<uint32_t>(maxQueues),
        .table_cap = tableCap,
    };
    const size_t bytes = yasvara_broadcast_heap_bytes(&cfg);
    if (bytes == 0) {
        return 0;
    }
    void* mem = nullptr;
    if (posix_memalign(&mem, 64, bytes) != 0 || mem == nullptr) {
        return 0;
    }
    if (yasvara_broadcast_heap_init(static_cast<uint8_t*>(mem), bytes, &cfg) != 0) {
        free(mem);
        return 0;
    }
    auto* arena = new NativeHeapArena{static_cast<uint8_t*>(mem), bytes};
    return reinterpret_cast<jlong>(arena);
}

static void nativeDestroy(JNIEnv* /* env */, jclass /* clazz */, jlong handle) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr) {
        return;
    }
    free(arena->mem);
    delete arena;
}

static void nativeUpsert(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jlong handle,
    jint queueId,
    jlong runnableAt,
    jint flags) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr || queueId < 0) {
        return;
    }
    yasvara_broadcast_heap_upsert(
        arena->mem,
        arena->len,
        static_cast<uint32_t>(queueId),
        static_cast<int64_t>(runnableAt),
        static_cast<uint8_t>(flags & 0xFF));
}

static void nativeRemove(JNIEnv* /* env */, jclass /* clazz */, jlong handle, jint queueId) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr || queueId < 0) {
        return;
    }
    yasvara_broadcast_heap_remove(arena->mem, arena->len, static_cast<uint32_t>(queueId));
}

static jint nativeFindMinUrgentId(JNIEnv* /* env */, jclass /* clazz */, jlong handle) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr) {
        return -1;
    }
    int64_t ts = 0;
    return static_cast<jint>(yasvara_broadcast_heap_find_min_urgent(arena->mem, arena->len, &ts));
}

static void nativeUidTablePut(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jlong handle,
    jint uid,
    jint nameHash,
    jint queueId) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr || queueId < 0) {
        return;
    }
    yasvara_broadcast_uid_table_put(
        arena->mem,
        arena->len,
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(nameHash),
        static_cast<uint32_t>(queueId));
}

static jint nativeUidTableGet(
    JNIEnv* /* env */, jclass /* clazz */, jlong handle, jint uid, jint nameHash) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr) {
        return -1;
    }
    return static_cast<jint>(yasvara_broadcast_uid_table_get(
        arena->mem, arena->len, static_cast<uint32_t>(uid), static_cast<uint32_t>(nameHash)));
}

static void nativeUidTableRemove(
    JNIEnv* /* env */, jclass /* clazz */, jlong handle, jint uid, jint nameHash) {
    auto* arena = reinterpret_cast<NativeHeapArena*>(handle);
    if (arena == nullptr) {
        return;
    }
    yasvara_broadcast_uid_table_remove(
        arena->mem, arena->len, static_cast<uint32_t>(uid), static_cast<uint32_t>(nameHash));
}

static const JNINativeMethod gMethods[] = {
    {"nativeCreate", "(I)J", (void*)nativeCreate},
    {"nativeDestroy", "(J)V", (void*)nativeDestroy},
    {"nativeUpsert", "(JIJI)V", (void*)nativeUpsert},
    {"nativeRemove", "(JI)V", (void*)nativeRemove},
    {"nativeFindMinUrgentId", "(J)I", (void*)nativeFindMinUrgentId},
    {"nativeUidTablePut", "(JIII)V", (void*)nativeUidTablePut},
    {"nativeUidTableGet", "(JII)I", (void*)nativeUidTableGet},
    {"nativeUidTableRemove", "(JII)V", (void*)nativeUidTableRemove},
};

}  // namespace

int register_com_android_server_am_YasvaraBroadcastHeap(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/am/YasvaraBroadcastHeap", gMethods, NELEM(gMethods));
}

}  // namespace android
