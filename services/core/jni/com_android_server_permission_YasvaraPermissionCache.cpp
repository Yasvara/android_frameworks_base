// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraPermissionCache"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>

#include "core_jni_helpers.h"
#include "rust_permission_cache/include/yasvara_permission_cache.h"

namespace android {

namespace {

static jboolean nativeInit(JNIEnv* /* env */, jclass /* clazz */) {
    return yasvara_perm_init() ? JNI_TRUE : JNI_FALSE;
}

// @CriticalNative hot-path entrypoints (zero JNIEnv/jclass overhead; ~5-10 ns crossing).
static jlong nativeGetEpoch() {
    return static_cast<jlong>(yasvara_perm_get_epoch());
}

static jlong nativeBumpEpoch() {
    return static_cast<jlong>(yasvara_perm_bump_epoch());
}

static jint nativeCheck(jint userId, jint appId, jint permId) {
    return static_cast<jint>(yasvara_perm_check(
        static_cast<int32_t>(userId), static_cast<int32_t>(appId), static_cast<int32_t>(permId)));
}

static void nativePutIfEpoch(
    jint userId, jint appId, jint permId, jint result, jlong expectedEpoch) {
    yasvara_perm_put_if_epoch(
        static_cast<int32_t>(userId),
        static_cast<int32_t>(appId),
        static_cast<int32_t>(permId),
        static_cast<int32_t>(result),
        static_cast<uint64_t>(expectedEpoch));
}

static const JNINativeMethod gMethods[] = {
    {"nativeInit", "()Z", reinterpret_cast<void*>(nativeInit)},
    {"nativeGetEpoch", "()J", reinterpret_cast<void*>(nativeGetEpoch)},
    {"nativeBumpEpoch", "()J", reinterpret_cast<void*>(nativeBumpEpoch)},
    {"nativeCheck", "(III)I", reinterpret_cast<void*>(nativeCheck)},
    {"nativePutIfEpoch", "(IIIIJ)V", reinterpret_cast<void*>(nativePutIfEpoch)},
};

}  // namespace

int register_android_server_permission_YasvaraPermissionCache(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/permission/YasvaraPermissionCache", gMethods, NELEM(gMethods));
}

}  // namespace android
