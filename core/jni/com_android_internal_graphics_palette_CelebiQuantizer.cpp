/*
 * Copyright (C) 2026 The Yasvara Project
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

#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <vector>

#include "core_jni_helpers.h"
#include "yasvara_palette.h"

namespace android {

static constexpr size_t kStackPaletteCap = 256;

static jintArray nativeQuantize(JNIEnv* env, jclass /*clazz*/, jintArray pixels, jint maxColors) {
    if (pixels == nullptr || maxColors <= 0) {
        return env->NewIntArray(0);
    }

    const jsize len = env->GetArrayLength(pixels);
    if (len <= 0) {
        return env->NewIntArray(0);
    }

    jint* elems = env->GetIntArrayElements(pixels, nullptr);
    if (elems == nullptr) {
        return nullptr;
    }

    const size_t cappedMax = std::min<size_t>(static_cast<size_t>(maxColors), kStackPaletteCap);
    const size_t cap = std::min<size_t>(cappedMax, static_cast<size_t>(len));

    uint32_t stackColors[kStackPaletteCap];
    uint32_t stackPops[kStackPaletteCap];
    uint32_t* outColors = stackColors;
    uint32_t* outPops = stackPops;

    const size_t count = yasvara_celebi_quantize(
            reinterpret_cast<const uint32_t*>(elems),
            static_cast<size_t>(len),
            static_cast<uint32_t>(cappedMax),
            outColors,
            outPops,
            cap);

    env->ReleaseIntArrayElements(pixels, elems, JNI_ABORT);

    jintArray result = env->NewIntArray(static_cast<jsize>(count * 2));
    if (result == nullptr) {
        return nullptr;
    }

    if (count > 0) {
        jint stackInterleaved[kStackPaletteCap * 2];
        std::vector<jint> heapInterleaved;
        jint* interleaved = stackInterleaved;
        if (count > kStackPaletteCap) {
            heapInterleaved.resize(count * 2);
            interleaved = heapInterleaved.data();
        }
        for (size_t i = 0; i < count; ++i) {
            interleaved[i * 2] = static_cast<jint>(outColors[i]);
            interleaved[i * 2 + 1] = static_cast<jint>(outPops[i]);
        }
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(count * 2), interleaved);
    }

    return result;
}

static const JNINativeMethod gCelebiQuantizerMethods[] = {
        {"nativeQuantize", "([II)[I", reinterpret_cast<void*>(nativeQuantize)},
};

int register_com_android_internal_graphics_palette_CelebiQuantizer(JNIEnv* env) {
    return RegisterMethodsOrDie(env, "com/android/internal/graphics/palette/CelebiQuantizer",
                                gCelebiQuantizerMethods, NELEM(gCelebiQuantizerMethods));
}

}  // namespace android
