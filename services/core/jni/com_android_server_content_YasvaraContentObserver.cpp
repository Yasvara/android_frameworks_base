// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraContentObserver"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>
#include <string>
#include <vector>

#include "core_jni_helpers.h"
#include "rust_content_observer/include/yasvara_content_observer.h"

namespace android {

namespace {

// Zero-malloc stack URI assembly (`authority + "/" + encodedPath`) for typical Android URIs
// (< 256 bytes, pure ASCII), with safe UTF-16 -> UTF-8 heap fallback for long or non-ASCII URIs.
// Escapes literal '/' or '%' in `authority` (since `Uri.getAuthority()` is already decoded while
// `Uri.getEncodedPath()` preserves `%2F` within segments).
struct StackUriUtf8 {
    char stackBuf[256];
    std::string heapBuf;
    const uint8_t* ptr = nullptr;
    size_t len = 0;

    static void appendUtf16AsUtf8(JNIEnv* env, jstring s, std::string& out, bool escapeAuth) {
        if (s == nullptr) {
            return;
        }
        const jsize charLen = env->GetStringLength(s);
        if (charLen <= 0) {
            return;
        }
        std::vector<jchar> u16(static_cast<size_t>(charLen));
        env->GetStringRegion(s, 0, charLen, u16.data());
        for (jsize i = 0; i < charLen; ++i) {
            uint32_t cp = u16[i];
            if (cp >= 0xD800 && cp <= 0xDBFF && (i + 1) < charLen) {
                uint32_t lo = u16[i + 1];
                if (lo >= 0xDC00 && lo <= 0xDFFF) {
                    cp = 0x10000 + (((cp - 0xD800) << 10) | (lo - 0xDC00));
                    ++i;
                }
            }
            if (escapeAuth && cp == '/') {
                out.append("%2F");
            } else if (escapeAuth && cp == '%') {
                out.append("%25");
            } else if (cp < 0x80) {
                out.push_back(static_cast<char>(cp));
            } else if (cp < 0x800) {
                out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
                out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            } else if (cp < 0x10000) {
                out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
                out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            } else {
                out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
                out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
                out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
                out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
            }
        }
    }

    StackUriUtf8(JNIEnv* env, jstring jAuth, jstring jEncodedPath) {
        if (jAuth == nullptr) {
            return;
        }
        const jsize authChars = env->GetStringLength(jAuth);
        if (authChars <= 0) {
            return;
        }
        const jsize authUtf = env->GetStringUTFLength(jAuth);
        const jsize pathChars = (jEncodedPath != nullptr) ? env->GetStringLength(jEncodedPath) : 0;
        const jsize pathUtf = (jEncodedPath != nullptr && pathChars > 0)
                                  ? env->GetStringUTFLength(jEncodedPath)
                                  : 0;

        // Fast zero-alloc ASCII path (99.9%+ of Android content:// URIs).
        const bool authAscii = (authUtf == authChars);
        const bool pathAscii = (pathUtf == pathChars);
        const size_t totalNeeded = static_cast<size_t>(authUtf) + 1U + static_cast<size_t>(pathUtf);

        if (authAscii && pathAscii && totalNeeded < sizeof(stackBuf)) {
            env->GetStringUTFRegion(jAuth, 0, authChars, stackBuf);
            bool authNeedsEscape = false;
            for (jsize i = 0; i < authChars; ++i) {
                if (stackBuf[i] == '/' || stackBuf[i] == '%') {
                    authNeedsEscape = true;
                    break;
                }
            }
            if (!authNeedsEscape) {
                size_t pos = static_cast<size_t>(authUtf);
                if (pathChars > 0) {
                    stackBuf[pos++] = '/';
                    env->GetStringUTFRegion(jEncodedPath, 0, pathChars, stackBuf + pos);
                    pos += static_cast<size_t>(pathUtf);
                }
                ptr = reinterpret_cast<const uint8_t*>(stackBuf);
                len = pos;
                return;
            }
        }

        // General heap fallback (handles >256B URIs, non-ASCII, or escaped '/' in authority).
        heapBuf.reserve(totalNeeded + 8);
        appendUtf16AsUtf8(env, jAuth, heapBuf, /* escapeAuth= */ true);
        if (pathChars > 0) {
            heapBuf.push_back('/');
            appendUtf16AsUtf8(env, jEncodedPath, heapBuf, /* escapeAuth= */ false);
        }
        ptr = reinterpret_cast<const uint8_t*>(heapBuf.data());
        len = heapBuf.size();
    }
};

static jlong nativeCreate(JNIEnv* /* env */, jclass /* clazz */) {
    return static_cast<jlong>(yasvara_co_create());
}

static void nativeDestroy(JNIEnv* /* env */, jclass /* clazz */, jlong engine) {
    yasvara_co_destroy(static_cast<uint64_t>(engine));
}

static jboolean nativeInsert(
    JNIEnv* env,
    jclass /* clazz */,
    jlong engine,
    jint handle,
    jstring jAuth,
    jstring jEncodedPath,
    jint userId,
    jboolean notifyDescendants) {
    if (engine == 0 || handle < 0) {
        return JNI_FALSE;
    }
    StackUriUtf8 uri(env, jAuth, jEncodedPath);
    if (uri.ptr == nullptr || uri.len == 0) {
        return JNI_FALSE;
    }
    return yasvara_co_insert(
               static_cast<uint64_t>(engine),
               static_cast<uint32_t>(handle),
               uri.ptr,
               uri.len,
               static_cast<int32_t>(userId),
               notifyDescendants == JNI_TRUE)
               ? JNI_TRUE
               : JNI_FALSE;
}

static jint nativeRemoveHandle(jlong engine, jint handle) {
    if (engine == 0 || handle < 0) {
        return 0;
    }
    return static_cast<jint>(
        yasvara_co_remove_handle(static_cast<uint64_t>(engine), static_cast<uint32_t>(handle)));
}

static jint nativeCollect(
    JNIEnv* env,
    jclass /* clazz */,
    jlong engine,
    jstring jAuth,
    jstring jEncodedPath,
    jint targetUserId,
    jint notifyFlags,
    jint senderHandle,
    jboolean wantsSelf,
    jintArray jOutHandles) {
    if (engine == 0 || jOutHandles == nullptr) {
        return 0;
    }
    StackUriUtf8 uri(env, jAuth, jEncodedPath);
    if (uri.ptr == nullptr || uri.len == 0) {
        return 0;
    }
    const jsize outCap = env->GetArrayLength(jOutHandles);
    if (outCap <= 0) {
        return static_cast<jint>(yasvara_co_collect(
            static_cast<uint64_t>(engine),
            uri.ptr,
            uri.len,
            static_cast<int32_t>(targetUserId),
            static_cast<uint32_t>(notifyFlags),
            static_cast<int32_t>(senderHandle),
            wantsSelf == JNI_TRUE,
            nullptr,
            0));
    }

    // Zero-pinning stack output buffer for <= 128 matched observers (covers 99.9%+ of notifyChange).
    int32_t stackOut[128];
    if (outCap <= 128) {
        const int32_t rc = yasvara_co_collect(
            static_cast<uint64_t>(engine),
            uri.ptr,
            uri.len,
            static_cast<int32_t>(targetUserId),
            static_cast<uint32_t>(notifyFlags),
            static_cast<int32_t>(senderHandle),
            wantsSelf == JNI_TRUE,
            stackOut,
            static_cast<int32_t>(outCap));
        if (rc > 0) {
            env->SetIntArrayRegion(
                jOutHandles, 0, static_cast<jsize>(rc), reinterpret_cast<const jint*>(stackOut));
        }
        return static_cast<jint>(rc);
    }

    jint* outPtr = env->GetIntArrayElements(jOutHandles, nullptr);
    if (outPtr == nullptr) {
        return 0;
    }
    const int32_t rc = yasvara_co_collect(
        static_cast<uint64_t>(engine),
        uri.ptr,
        uri.len,
        static_cast<int32_t>(targetUserId),
        static_cast<uint32_t>(notifyFlags),
        static_cast<int32_t>(senderHandle),
        wantsSelf == JNI_TRUE,
        reinterpret_cast<int32_t*>(outPtr),
        static_cast<int32_t>(outCap));
    env->ReleaseIntArrayElements(jOutHandles, outPtr, rc > 0 ? 0 : JNI_ABORT);
    return static_cast<jint>(rc);
}

static jint nativeNodeCount(jlong engine) {
    if (engine == 0) {
        return 0;
    }
    return static_cast<jint>(yasvara_co_node_count(static_cast<uint64_t>(engine)));
}

static const JNINativeMethod gMethods[] = {
    {"nativeCreate", "()J", reinterpret_cast<void*>(nativeCreate)},
    {"nativeDestroy", "(J)V", reinterpret_cast<void*>(nativeDestroy)},
    {"nativeInsert", "(JILjava/lang/String;Ljava/lang/String;IZ)Z",
     reinterpret_cast<void*>(nativeInsert)},
    {"nativeRemoveHandle", "(JI)I", reinterpret_cast<void*>(nativeRemoveHandle)},
    {"nativeCollect", "(JLjava/lang/String;Ljava/lang/String;IIIZ[I)I",
     reinterpret_cast<void*>(nativeCollect)},
    {"nativeNodeCount", "(J)I", reinterpret_cast<void*>(nativeNodeCount)},
};

}  // namespace

int register_android_server_content_YasvaraContentObserver(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/content/YasvaraContentObserver", gMethods, NELEM(gMethods));
}

}  // namespace android
