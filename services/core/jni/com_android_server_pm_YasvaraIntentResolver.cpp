// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraIntentResolver"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>
#include <string>
#include <vector>

#include "core_jni_helpers.h"
#include "rust_intent_resolver/include/yasvara_intent_resolver.h"

namespace android {

namespace {

// Zero-malloc standard UTF-8 extraction for normal ASCII strings (<256B),
// with bit-exact UTF-16 -> UTF-8 conversion for non-ASCII / surrogate-pair strings.
struct StackUtf8Slice {
    char stackBuf[256];
    std::string heapBuf;
    YasvaraByteSlice slice{nullptr, 0, false};

    StackUtf8Slice() = default;

    void init(JNIEnv* env, jstring s) {
        if (s == nullptr) {
            slice = YasvaraByteSlice{nullptr, 0, false};
            return;
        }
        const jsize charLen = env->GetStringLength(s);
        if (charLen <= 0) {
            slice = YasvaraByteSlice{reinterpret_cast<const uint8_t*>(""), 0, true};
            return;
        }
        const jsize utfLen = env->GetStringUTFLength(s);
        // Fast ASCII path (utfLen == charLen): Modified UTF-8 is 100% identical to standard UTF-8.
        if (utfLen == charLen && static_cast<size_t>(utfLen) < sizeof(stackBuf)) {
            env->GetStringUTFRegion(s, 0, charLen, stackBuf);
            slice = YasvaraByteSlice{
                reinterpret_cast<const uint8_t*>(stackBuf), static_cast<size_t>(utfLen), true};
            return;
        }
        // General path: decode UTF-16 code units into exact standard UTF-8 (handles emojis & long strings).
        std::vector<jchar> u16(static_cast<size_t>(charLen));
        env->GetStringRegion(s, 0, charLen, u16.data());
        heapBuf.reserve(static_cast<size_t>(utfLen));
        for (jsize i = 0; i < charLen; ++i) {
            uint32_t cp = u16[i];
            if (cp >= 0xD800 && cp <= 0xDBFF && (i + 1) < charLen) {
                uint32_t lo = u16[i + 1];
                if (lo >= 0xDC00 && lo <= 0xDFFF) {
                    cp = 0x10000 + (((cp - 0xD800) << 10) | (lo - 0xDC00));
                    ++i;
                }
            }
            if (cp < 0x80) {
                heapBuf.push_back(static_cast<char>(cp));
            } else if (cp < 0x800) {
                heapBuf.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                heapBuf.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            } else if (cp < 0x10000) {
                heapBuf.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                heapBuf.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                heapBuf.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            } else {
                heapBuf.push_back(static_cast<char>(0xF0 | (cp >> 18)));
                heapBuf.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
                heapBuf.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                heapBuf.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            }
        }
        slice = YasvaraByteSlice{
            reinterpret_cast<const uint8_t*>(heapBuf.data()), heapBuf.size(), true};
    }
};

static jlong nativeBuildSnapshot(JNIEnv* env, jclass /* clazz */, jbyteArray wire, jint wireLen) {
    if (wire == nullptr || wireLen < 12) {
        return 0;
    }
    const jsize arrLen = env->GetArrayLength(wire);
    if (wireLen > arrLen) {
        return 0;
    }
    jbyte* bytes = env->GetByteArrayElements(wire, nullptr);
    if (bytes == nullptr) {
        return 0;
    }
    const uint64_t handle = yasvara_ir_build_snapshot(
        reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(wireLen));
    env->ReleaseByteArrayElements(wire, bytes, JNI_ABORT);
    return static_cast<jlong>(handle);
}

static jlong nativeCloneSnapshot(jlong handle) {
    if (handle == 0) {
        return 0;
    }
    return static_cast<jlong>(yasvara_ir_clone_snapshot(static_cast<uint64_t>(handle)));
}

static void nativeReleaseSnapshot(jlong handle) {
    if (handle == 0) {
        return;
    }
    yasvara_ir_release_snapshot(static_cast<uint64_t>(handle));
}

static jint nativeQuery(
    JNIEnv* env,
    jclass /* clazz */,
    jlong handle,
    jstring jAction,
    jstring jResolvedType,
    jstring jScheme,
    jboolean hasDataUri,
    jstring jHost,
    jint port,
    jstring jPath,
    jstring jSsp,
    jstring jQuery,
    jstring jFragment,
    jstring jCat0,
    jstring jCat1,
    jobjectArray jExtraCats,
    jboolean defaultOnly,
    jintArray jOutPairs) {
    if (handle == 0 || jOutPairs == nullptr) {
        return -1;
    }

    StackUtf8Slice sAction, sType, sScheme, sHost, sPath, sSsp, sQuery, sFrag;
    sAction.init(env, jAction);
    sType.init(env, jResolvedType);
    sScheme.init(env, jScheme);
    if (hasDataUri == JNI_TRUE) {
        sHost.init(env, jHost);
        sPath.init(env, jPath);
        sSsp.init(env, jSsp);
        sQuery.init(env, jQuery);
        sFrag.init(env, jFragment);
    }

    // Zero-allocation fast path for 0, 1, or 2 categories (99.9%+ of Android intents).
    StackUtf8Slice sCat0, sCat1;
    YasvaraByteSlice stackCats[2];
    std::vector<StackUtf8Slice> extraCatStorage;
    std::vector<YasvaraByteSlice> extraCatSlices;
    const YasvaraByteSlice* catPtr = nullptr;
    size_t catCount = 0;

    if (jExtraCats != nullptr) {
        const jsize n = env->GetArrayLength(jExtraCats);
        if (n > 0) {
            extraCatStorage.resize(static_cast<size_t>(n));
            extraCatSlices.resize(static_cast<size_t>(n));
            for (jsize i = 0; i < n; ++i) {
                jstring jc = static_cast<jstring>(env->GetObjectArrayElement(jExtraCats, i));
                extraCatStorage[i].init(env, jc);
                extraCatSlices[i] = extraCatStorage[i].slice;
                if (jc != nullptr) {
                    env->DeleteLocalRef(jc);
                }
            }
            catPtr = extraCatSlices.data();
            catCount = extraCatSlices.size();
        }
    } else {
        if (jCat0 != nullptr) {
            sCat0.init(env, jCat0);
            stackCats[catCount++] = sCat0.slice;
        }
        if (jCat1 != nullptr) {
            sCat1.init(env, jCat1);
            stackCats[catCount++] = sCat1.slice;
        }
        catPtr = catCount > 0 ? stackCats : nullptr;
    }

    YasvaraIntentQuery q{
        .action = sAction.slice,
        .resolved_type = sType.slice,
        .scheme = sScheme.slice,
        .host = sHost.slice,
        .path = sPath.slice,
        .ssp = sSsp.slice,
        .query = sQuery.slice,
        .fragment = sFrag.slice,
        .categories = catPtr,
        .category_count = catCount,
        .port = static_cast<int32_t>(port),
        .has_data_uri = (hasDataUri == JNI_TRUE),
        .default_only = (defaultOnly == JNI_TRUE),
    };

    const jsize outCap = env->GetArrayLength(jOutPairs);
    if (outCap <= 0) {
        return yasvara_ir_query(static_cast<uint64_t>(handle), &q, nullptr, 0);
    }

    // Stack output buffer for up to 256 ints (128 matches) avoids GetIntArrayElements pinning overhead!
    int32_t stackOut[256];
    if (outCap <= 256) {
        const int32_t total = yasvara_ir_query(
            static_cast<uint64_t>(handle), &q, stackOut, static_cast<size_t>(outCap));
        if (total > 0) {
            const jsize copyCount = total < outCap ? static_cast<jsize>(total) : (outCap & ~1);
            if (copyCount > 0) {
                env->SetIntArrayRegion(
                    jOutPairs, 0, copyCount, reinterpret_cast<const jint*>(stackOut));
            }
        }
        return static_cast<jint>(total);
    }

    jint* outPtr = env->GetIntArrayElements(jOutPairs, nullptr);
    if (outPtr == nullptr) {
        return -1;
    }
    const int32_t total = yasvara_ir_query(
        static_cast<uint64_t>(handle),
        &q,
        reinterpret_cast<int32_t*>(outPtr),
        static_cast<size_t>(outCap));
    env->ReleaseIntArrayElements(jOutPairs, outPtr, total > 0 ? 0 : JNI_ABORT);
    return static_cast<jint>(total);
}

static const JNINativeMethod gMethods[] = {
    {"nativeBuildSnapshot", "([BI)J", reinterpret_cast<void*>(nativeBuildSnapshot)},
    {"nativeCloneSnapshot", "(J)J", reinterpret_cast<void*>(nativeCloneSnapshot)},
    {"nativeReleaseSnapshot", "(J)V", reinterpret_cast<void*>(nativeReleaseSnapshot)},
    {"nativeQuery",
     "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;ILjava/lang/String;"
     "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
     "[Ljava/lang/String;Z[I)I",
     reinterpret_cast<void*>(nativeQuery)},
};

}  // namespace

int register_android_server_pm_YasvaraIntentResolver(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/YasvaraIntentResolverIndex", gMethods, NELEM(gMethods));
}

}  // namespace android
