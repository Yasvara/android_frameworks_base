// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "OomAdjusterNative"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>

#include "core_jni_helpers.h"
#include "rust_oom_adj/include/yasvara_oom_adj.h"

namespace android {

namespace {

static jint nativeAdjToSlot(jint adj) {
    return static_cast<jint>(yasvara_oom_adj_to_slot(static_cast<int32_t>(adj)));
}

static void nativeAdjToSlotBatch(
    JNIEnv* env, jclass /* clazz */, jintArray adjs, jintArray outSlots, jint count) {
    if (adjs == nullptr || outSlots == nullptr || count <= 0) {
        return;
    }
    const jsize aLen = env->GetArrayLength(adjs);
    const jsize oLen = env->GetArrayLength(outSlots);
    const jint n = (count < aLen ? count : aLen) < oLen ? (count < aLen ? count : aLen) : oLen;
    if (n <= 0) {
        return;
    }
    jint* aPtr = static_cast<jint*>(env->GetPrimitiveArrayCritical(adjs, nullptr));
    if (aPtr == nullptr) {
        return;
    }
    jint* oPtr = static_cast<jint*>(env->GetPrimitiveArrayCritical(outSlots, nullptr));
    if (oPtr != nullptr) {
        yasvara_oom_adj_to_slot_batch(
            reinterpret_cast<const int32_t*>(aPtr),
            reinterpret_cast<int32_t*>(oPtr),
            static_cast<size_t>(n));
        env->ReleasePrimitiveArrayCritical(outSlots, oPtr, 0);
    }
    env->ReleasePrimitiveArrayCritical(adjs, aPtr, JNI_ABORT);
}

static void nativeBitsetOr(
    JNIEnv* env, jclass /* clazz */, jlongArray dst, jlongArray src, jint words) {
    if (dst == nullptr || src == nullptr || words <= 0) {
        return;
    }
    const jsize dLen = env->GetArrayLength(dst);
    const jsize sLen = env->GetArrayLength(src);
    jint n = words;
    if (n > dLen) n = dLen;
    if (n > sLen) n = sLen;
    if (n <= 0) {
        return;
    }
    jlong* dPtr = static_cast<jlong*>(env->GetPrimitiveArrayCritical(dst, nullptr));
    if (dPtr == nullptr) {
        return;
    }
    jlong* sPtr = static_cast<jlong*>(env->GetPrimitiveArrayCritical(src, nullptr));
    if (sPtr != nullptr) {
        yasvara_oom_adj_bitset_or(
            reinterpret_cast<uint64_t*>(dPtr),
            reinterpret_cast<const uint64_t*>(sPtr),
            static_cast<size_t>(n));
        env->ReleasePrimitiveArrayCritical(src, sPtr, JNI_ABORT);
    }
    env->ReleasePrimitiveArrayCritical(dst, dPtr, 0);
}

static const JNINativeMethod gMethods[] = {
    {"nativeAdjToSlot", "(I)I", (void*)nativeAdjToSlot},
    {"nativeAdjToSlotBatch", "([I[II)V", (void*)nativeAdjToSlotBatch},
    {"nativeBitsetOr", "([J[JI)V", (void*)nativeBitsetOr},
};

}  // namespace

int register_com_android_server_am_psc_OomAdjusterNative(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/am/psc/OomAdjusterNative", gMethods, NELEM(gMethods));
}

}  // namespace android
