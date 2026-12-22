/*
 * Copyright (C) 2022 The Android Open Source Project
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

#include <android/gui/IHdrConversionConstants.h>
#include <android_util_Binder.h>
#include <gui/SurfaceComposerClient.h>
#include <jni.h>
#include <nativehelper/ScopedPrimitiveArray.h>
#include <nativehelper/ScopedUtfChars.h>

#include "yasvara_display_misc.h"

namespace android {

static jobject nativeCreateVirtualDisplay(JNIEnv* env, jclass clazz, jstring nameObj,
                                          jboolean secure, jboolean optimizeForPower,
                                          jstring uniqueIdStr, jint ownerUid,
                                          jboolean includeContentFromAllUids,
                                          jfloat requestedRefreshRate) {
    const ScopedUtfChars name(env, nameObj);
    const ScopedUtfChars uniqueId(env, uniqueIdStr);
    sp<IBinder> token(SurfaceComposerClient::createVirtualDisplay(std::string(name.c_str()),
                                                                  bool(secure),
                                                                  bool(optimizeForPower),
                                                                  std::string(uniqueId.c_str()),
                                                                  static_cast<int>(ownerUid),
                                                                  bool(includeContentFromAllUids),
                                                                  requestedRefreshRate));
    return javaObjectForIBinder(env, token);
}

static void nativeDestroyVirtualDisplay(JNIEnv* env, jclass clazz, jobject tokenObj) {
    sp<IBinder> token(ibinderForJavaObject(env, tokenObj));
    if (token == NULL) return;
    SurfaceComposerClient::destroyVirtualDisplay(token);
}

static void nativeOverrideHdrTypes(JNIEnv* env, jclass clazz, jobject tokenObject,
                                   jintArray jHdrTypes) {
    sp<IBinder> token(ibinderForJavaObject(env, tokenObject));
    if (token == nullptr || jHdrTypes == nullptr) return;

    ScopedIntArrayRO hdrTypes(env, jHdrTypes);
    size_t numHdrTypes = hdrTypes.size();

    std::vector<ui::Hdr> hdrTypesVector(numHdrTypes);
    yasvara_display_copy_i32_neon(reinterpret_cast<int32_t*>(hdrTypesVector.data()),
                                  hdrTypes.get(), numHdrTypes);

    status_t error = SurfaceComposerClient::overrideHdrTypes(token, hdrTypesVector);
    if (error != NO_ERROR) {
        jniThrowExceptionFmt(env, "java/lang/SecurityException",
                             "ACCESS_SURFACE_FLINGER is missing");
    }
}

static int nativeSetHdrConversionMode(JNIEnv* env, jclass clazz, jint hdrConversionMode,
                                      jint preferredHdrOutputType, jintArray autoHdrOutputTypes,
                                      jint autoHdrOutputTypesLength) {
    gui::HdrConversionStrategy hdrConversionStrategy;
    switch (hdrConversionMode) {
        case gui::IHdrConversionConstants::HdrConversionModePassthrough: {
            hdrConversionStrategy.set<gui::HdrConversionStrategy::Tag::passthrough>(true);
            break;
        }
        case gui::IHdrConversionConstants::HdrConversionModeAuto: {
            jint* autoHdrOutputTypesArray = env->GetIntArrayElements(autoHdrOutputTypes, 0);
            std::vector<int> autoHdrOutputTypesVector(autoHdrOutputTypesLength);
            if (autoHdrOutputTypesLength > 0) {
                yasvara_display_copy_i32_neon(autoHdrOutputTypesVector.data(),
                                              autoHdrOutputTypesArray,
                                              static_cast<size_t>(autoHdrOutputTypesLength));
            }
            env->ReleaseIntArrayElements(autoHdrOutputTypes, autoHdrOutputTypesArray, JNI_ABORT);
            hdrConversionStrategy.set<gui::HdrConversionStrategy::Tag::autoAllowedHdrTypes>(
                    autoHdrOutputTypesVector);
            break;
        }
        case gui::IHdrConversionConstants::HdrConversionModeForce: {
            hdrConversionStrategy.set<gui::HdrConversionStrategy::Tag::forceHdrConversion>(
                    preferredHdrOutputType);
            break;
        }
    }
    ui::Hdr prefHdrType;
    SurfaceComposerClient::setHdrConversionStrategy(hdrConversionStrategy, &prefHdrType);
    if (static_cast<jint>(prefHdrType) == 0) {
        return -1;
    } else {
        return static_cast<jint>(prefHdrType);
    }
}

static jintArray nativeGetSupportedHdrOutputTypes(JNIEnv* env, jclass clazz) {
    std::vector<gui::HdrConversionCapability> hdrConversionCapabilities;
    SurfaceComposerClient::getHdrConversionCapabilities(&hdrConversionCapabilities);

    const size_t capCount = hdrConversionCapabilities.size();
    std::vector<int32_t> rawTypes(capCount);
    for (size_t i = 0; i < capCount; ++i) {
        rawTypes[i] = hdrConversionCapabilities[i].outputType;
    }
    int32_t stackUnique[32];
    std::vector<int32_t> heapUnique;
    int32_t* uniqueOut = stackUnique;
    size_t outCap = 32;
    if (capCount > outCap) {
        heapUnique.resize(capCount);
        uniqueOut = heapUnique.data();
        outCap = capCount;
    }
    const size_t uniqueCount = yasvara_display_collect_unique_hdr_types(
            rawTypes.data(), nullptr, capCount, false, uniqueOut, outCap);
    jintArray array = env->NewIntArray(static_cast<jsize>(uniqueCount));
    if (array == nullptr) {
        jniThrowException(env, "java/lang/OutOfMemoryError", nullptr);
        return nullptr;
    }
    if (uniqueCount > 0) {
        env->SetIntArrayRegion(array, 0, static_cast<jsize>(uniqueCount), uniqueOut);
    }
    return array;
}

static jintArray nativeGetHdrOutputTypesWithLatency(JNIEnv* env, jclass clazz) {
    std::vector<gui::HdrConversionCapability> hdrConversionCapabilities;
    SurfaceComposerClient::getHdrConversionCapabilities(&hdrConversionCapabilities);

    const size_t capCount = hdrConversionCapabilities.size();
    std::vector<int32_t> rawTypes(capCount);
    std::vector<uint8_t> rawLatency(capCount);
    for (size_t i = 0; i < capCount; ++i) {
        rawTypes[i] = hdrConversionCapabilities[i].outputType;
        rawLatency[i] = hdrConversionCapabilities[i].addsLatency ? 1 : 0;
    }
    int32_t stackUnique[32];
    std::vector<int32_t> heapUnique;
    int32_t* uniqueOut = stackUnique;
    size_t outCap = 32;
    if (capCount > outCap) {
        heapUnique.resize(capCount);
        uniqueOut = heapUnique.data();
        outCap = capCount;
    }
    const size_t uniqueCount = yasvara_display_collect_unique_hdr_types(
            rawTypes.data(), reinterpret_cast<const bool*>(rawLatency.data()), capCount, true,
            uniqueOut, outCap);
    jintArray array = env->NewIntArray(static_cast<jsize>(uniqueCount));
    if (array == nullptr) {
        jniThrowException(env, "java/lang/OutOfMemoryError", nullptr);
        return nullptr;
    }
    if (uniqueCount > 0) {
        env->SetIntArrayRegion(array, 0, static_cast<jsize>(uniqueCount), uniqueOut);
    }
    return array;
}

static jboolean nativeGetHdrOutputConversionSupport(JNIEnv* env, jclass clazz) {
    bool isSupported;
    status_t err = SurfaceComposerClient::getHdrOutputConversionSupport(&isSupported);
    if (err == OK) {
        return isSupported;
    }
    return JNI_FALSE;
}

static jlongArray nativeGetPhysicalDisplayIds(JNIEnv* env, jclass clazz) {
    const auto displayIds = SurfaceComposerClient::getPhysicalDisplayIds();
    ScopedLongArrayRW values(env, env->NewLongArray(displayIds.size()));
    if (values.get() == nullptr) {
        jniThrowException(env, "java/lang/OutOfMemoryError", nullptr);
        return nullptr;
    }

    if (!displayIds.empty()) {
        yasvara_display_copy_u64_to_i64(values.get(),
                                        reinterpret_cast<const uint64_t*>(displayIds.data()),
                                        displayIds.size());
    }

    return values.getJavaArray();
}

static jobject nativeGetPhysicalDisplayToken(JNIEnv* env, jclass clazz, jlong physicalDisplayId) {
    const PhysicalDisplayId id = PhysicalDisplayId::fromValue(physicalDisplayId);
    sp<IBinder> token = SurfaceComposerClient::getPhysicalDisplayToken(id);
    if (!token) return nullptr;
    return javaObjectForIBinder(env, token);
}

// ----------------------------------------------------------------------------

static const JNINativeMethod sDisplayMethods[] = {
        // clang-format off
    {"nativeCreateVirtualDisplay",
            "(Ljava/lang/String;ZZLjava/lang/String;IZF)Landroid/os/IBinder;",
            (void*)nativeCreateVirtualDisplay },
    {"nativeDestroyVirtualDisplay", "(Landroid/os/IBinder;)V",
            (void*)nativeDestroyVirtualDisplay },
    {"nativeOverrideHdrTypes", "(Landroid/os/IBinder;[I)V",
                (void*)nativeOverrideHdrTypes },
    {"nativeGetPhysicalDisplayIds", "()[J",
            (void*)nativeGetPhysicalDisplayIds },
    {"nativeGetPhysicalDisplayToken", "(J)Landroid/os/IBinder;",
            (void*)nativeGetPhysicalDisplayToken },
    {"nativeSetHdrConversionMode", "(II[II)I",
            (void*)nativeSetHdrConversionMode },
    {"nativeGetSupportedHdrOutputTypes", "()[I",
            (void*)nativeGetSupportedHdrOutputTypes },
    {"nativeGetHdrOutputTypesWithLatency", "()[I",
            (void*)nativeGetHdrOutputTypesWithLatency },
    {"nativeGetHdrOutputConversionSupport", "()Z",
            (void*) nativeGetHdrOutputConversionSupport },
        // clang-format on
};

int register_com_android_server_display_DisplayControl(JNIEnv* env) {
    return jniRegisterNativeMethods(env, "com/android/server/display/DisplayControl",
                                    sDisplayMethods, NELEM(sDisplayMethods));
}

} // namespace android
