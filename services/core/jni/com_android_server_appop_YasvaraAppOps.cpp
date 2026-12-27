// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraAppOps"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>

#include "core_jni_helpers.h"
#include "rust_appops/include/yasvara_appops.h"

namespace android {

namespace {

// Zero-malloc stack UTF-8 extraction for normal Android package names & attribution tags (<256B),
// with safe automatic fallback to GetStringUTFChars for oversized strings.
struct StackUtf8 {
    char stackBuf[256];
    const char* ptr = nullptr;
    size_t len = 0;
    bool usedHeap = false;
    JNIEnv* env = nullptr;
    jstring jstr = nullptr;

    StackUtf8(JNIEnv* e, jstring s) : env(e), jstr(s) {
        if (s == nullptr) {
            return;
        }
        const jsize utfLen = e->GetStringUTFLength(s);
        if (utfLen <= 0) {
            ptr = "";
            len = 0;
            return;
        }
        if (static_cast<size_t>(utfLen) < sizeof(stackBuf)) {
            const jsize charLen = e->GetStringLength(s);
            e->GetStringUTFRegion(s, 0, charLen, stackBuf);
            ptr = stackBuf;
            len = static_cast<size_t>(utfLen);
        } else {
            ptr = e->GetStringUTFChars(s, nullptr);
            if (ptr != nullptr) {
                len = static_cast<size_t>(utfLen);
                usedHeap = true;
            }
        }
    }

    ~StackUtf8() {
        if (usedHeap && ptr != nullptr) {
            env->ReleaseStringUTFChars(jstr, ptr);
        }
    }

    const uint8_t* bytes() const {
        return reinterpret_cast<const uint8_t*>(ptr);
    }
};

static jboolean nativeInit(JNIEnv* /* env */, jclass /* clazz */) {
    return yasvara_appops_init() ? JNI_TRUE : JNI_FALSE;
}

static void nativeSetDefaultModes(JNIEnv* env, jclass /* clazz */, jbyteArray defaults) {
    if (defaults == nullptr) {
        return;
    }
    const jsize len = env->GetArrayLength(defaults);
    if (len <= 0) {
        return;
    }
    jbyte stackBuf[256];
    if (static_cast<size_t>(len) <= sizeof(stackBuf)) {
        env->GetByteArrayRegion(defaults, 0, len, stackBuf);
        yasvara_appops_set_default_modes(
            reinterpret_cast<const uint8_t*>(stackBuf), static_cast<size_t>(len));
    } else {
        jbyte* ptr = env->GetByteArrayElements(defaults, nullptr);
        if (ptr != nullptr) {
            yasvara_appops_set_default_modes(
                reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len));
            env->ReleaseByteArrayElements(defaults, ptr, JNI_ABORT);
        }
    }
}

static void nativeSetResettableOps(JNIEnv* env, jclass /* clazz */, jbyteArray flags) {
    if (flags == nullptr) {
        return;
    }
    const jsize len = env->GetArrayLength(flags);
    if (len <= 0) {
        return;
    }
    jbyte stackBuf[256];
    if (static_cast<size_t>(len) <= sizeof(stackBuf)) {
        env->GetByteArrayRegion(flags, 0, len, stackBuf);
        yasvara_appops_set_resettable_ops(
            reinterpret_cast<const uint8_t*>(stackBuf), static_cast<size_t>(len));
    } else {
        jbyte* ptr = env->GetByteArrayElements(flags, nullptr);
        if (ptr != nullptr) {
            yasvara_appops_set_resettable_ops(
                reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len));
            env->ReleaseByteArrayElements(flags, ptr, JNI_ABORT);
        }
    }
}

static void nativeSetRestrictionMask(jlong m0, jlong m1, jlong m2) {
    yasvara_appops_set_restriction_mask(
        static_cast<uint64_t>(m0), static_cast<uint64_t>(m1), static_cast<uint64_t>(m2));
}

static jboolean nativeIsOpRestricted(jint op) {
    return yasvara_appops_is_op_restricted(static_cast<int32_t>(op)) ? JNI_TRUE : JNI_FALSE;
}

static jlong nativeGetEpoch() {
    return static_cast<jlong>(yasvara_appops_get_epoch());
}

static jlong nativeBumpEpoch() {
    return static_cast<jlong>(yasvara_appops_bump_epoch());
}

static jint nativeCheckUidMode(jint uid, jint op) {
    return static_cast<jint>(
        yasvara_appops_check_uid_mode(static_cast<uint32_t>(uid), static_cast<int32_t>(op)));
}

static jint nativeCheckPkgMode(
    JNIEnv* env, jclass /* clazz */, jint userId, jstring pkg, jint op) {
    StackUtf8 p(env, pkg);
    return static_cast<jint>(yasvara_appops_check_pkg_mode(
        static_cast<uint32_t>(userId), p.bytes(), p.len, static_cast<int32_t>(op)));
}

static jint nativeCheckOp(
    JNIEnv* env, jclass /* clazz */, jint uid, jint userId, jstring pkg, jint op) {
    StackUtf8 p(env, pkg);
    return static_cast<jint>(yasvara_appops_check_op(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(userId),
        p.bytes(),
        p.len,
        static_cast<int32_t>(op)));
}

static void nativePutUidModeIfEpoch(jint uid, jint op, jint mode, jlong expectedEpoch) {
    yasvara_appops_put_uid_mode_if_epoch(
        static_cast<uint32_t>(uid),
        static_cast<int32_t>(op),
        static_cast<int32_t>(mode),
        static_cast<uint64_t>(expectedEpoch));
}

static void nativePutPkgModeIfEpoch(
    JNIEnv* env,
    jclass /* clazz */,
    jint userId,
    jstring pkg,
    jint op,
    jint mode,
    jlong expectedEpoch) {
    StackUtf8 p(env, pkg);
    yasvara_appops_put_pkg_mode_if_epoch(
        static_cast<uint32_t>(userId),
        p.bytes(),
        p.len,
        static_cast<int32_t>(op),
        static_cast<int32_t>(mode),
        static_cast<uint64_t>(expectedEpoch));
}

static void nativeSetUidMode(jint uid, jint op, jint mode) {
    yasvara_appops_set_uid_mode(
        static_cast<uint32_t>(uid), static_cast<int32_t>(op), static_cast<int32_t>(mode));
}

static void nativeSetPkgMode(
    JNIEnv* env, jclass /* clazz */, jint userId, jstring pkg, jint op, jint mode) {
    StackUtf8 p(env, pkg);
    yasvara_appops_set_pkg_mode(
        static_cast<uint32_t>(userId),
        p.bytes(),
        p.len,
        static_cast<int32_t>(op),
        static_cast<int32_t>(mode));
}

static void nativeRemoveUid(jint uid) {
    yasvara_appops_remove_uid(static_cast<uint32_t>(uid));
}

static void nativeRemovePkg(JNIEnv* env, jclass /* clazz */, jint userId, jstring pkg) {
    StackUtf8 p(env, pkg);
    yasvara_appops_remove_pkg(static_cast<uint32_t>(userId), p.bytes(), p.len);
}

static void nativeResetAllModes() {
    yasvara_appops_reset_all_modes();
}

static jint nativeVerifyCacheCheck(
    JNIEnv* env, jclass /* clazz */, jint uid, jstring pkg, jstring attrTag) {
    StackUtf8 p(env, pkg);
    StackUtf8 t(env, attrTag);
    return static_cast<jint>(yasvara_appops_verify_cache_check(
        static_cast<uint32_t>(uid), p.bytes(), p.len, t.bytes(), t.len));
}

static void nativeVerifyCachePut(
    JNIEnv* env,
    jclass /* clazz */,
    jint uid,
    jstring pkg,
    jstring attrTag,
    jint flags,
    jlong expectedEpoch) {
    StackUtf8 p(env, pkg);
    StackUtf8 t(env, attrTag);
    yasvara_appops_verify_cache_put(
        static_cast<uint32_t>(uid),
        p.bytes(),
        p.len,
        t.bytes(),
        t.len,
        static_cast<uint32_t>(flags),
        static_cast<uint64_t>(expectedEpoch));
}

static void nativeVerifyCacheInvalidateUid(jint uid) {
    yasvara_appops_verify_cache_invalidate_uid(static_cast<uint32_t>(uid));
}

static void nativeVerifyCacheInvalidatePkg(
    JNIEnv* env, jclass /* clazz */, jint uid, jstring pkg) {
    StackUtf8 p(env, pkg);
    yasvara_appops_verify_cache_invalidate_pkg(static_cast<uint32_t>(uid), p.bytes(), p.len);
}

static jint nativeInternPkg(JNIEnv* env, jclass /* clazz */, jstring pkg) {
    StackUtf8 p(env, pkg);
    return static_cast<jint>(yasvara_appops_intern_pkg(p.bytes(), p.len));
}

static jlong nativeHashTag(JNIEnv* env, jclass /* clazz */, jstring tag) {
    StackUtf8 t(env, tag);
    return static_cast<jlong>(yasvara_appops_hash_tag(t.bytes(), t.len));
}

static jlong nativeNoteOp(
    JNIEnv* env,
    jclass /* clazz */,
    jint uid,
    jint userId,
    jstring pkg,
    jstring attrTag,
    jint op,
    jint switchOp,
    jint uidState,
    jint opFlags,
    jlong noteTimeMs,
    jlong durationMs,
    jint count) {
    StackUtf8 p(env, pkg);
    StackUtf8 t(env, attrTag);
    return static_cast<jlong>(yasvara_appops_note_op(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(userId),
        p.bytes(),
        p.len,
        t.bytes(),
        t.len,
        static_cast<int32_t>(op),
        static_cast<int32_t>(switchOp),
        static_cast<int32_t>(uidState),
        static_cast<int32_t>(opFlags),
        static_cast<int64_t>(noteTimeMs),
        static_cast<int64_t>(durationMs),
        static_cast<int32_t>(count)));
}

static jint nativeRecordAccess(
    jint uid,
    jint pkgId,
    jlong tagHash,
    jint op,
    jint uidState,
    jint opFlags,
    jlong noteTimeMs,
    jlong durationMs,
    jint count,
    jboolean forceOverwrite) {
    return static_cast<jint>(yasvara_appops_record_access(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(pkgId),
        static_cast<uint64_t>(tagHash),
        static_cast<int32_t>(op),
        static_cast<int32_t>(uidState),
        static_cast<int32_t>(opFlags),
        static_cast<int64_t>(noteTimeMs),
        static_cast<int64_t>(durationMs),
        static_cast<int32_t>(count),
        forceOverwrite == JNI_TRUE));
}

static jint nativeRecordReject(
    jint uid,
    jint pkgId,
    jlong tagHash,
    jint op,
    jint uidState,
    jint opFlags,
    jlong noteTimeMs,
    jint count) {
    return static_cast<jint>(yasvara_appops_record_reject(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(pkgId),
        static_cast<uint64_t>(tagHash),
        static_cast<int32_t>(op),
        static_cast<int32_t>(uidState),
        static_cast<int32_t>(opFlags),
        static_cast<int64_t>(noteTimeMs),
        static_cast<int32_t>(count)));
}

static jint nativeFlushEvents(
    JNIEnv* env,
    jclass /* clazz */,
    jint uid,
    jint pkgId,
    jlong tagHash,
    jint op,
    jlong bucketMask,
    jlongArray outPacked) {
    if (outPacked == nullptr) {
        return 0;
    }
    const jsize cap = env->GetArrayLength(outPacked);
    if (cap < 5) {
        return 0;
    }
    // Max 35 buckets * 5 longs = 175 longs; fits comfortably on stack!
    int64_t stackOut[175];
    const size_t useCap = static_cast<size_t>(cap) < 175 ? static_cast<size_t>(cap) : 175;
    const int32_t count = yasvara_appops_flush_events(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(pkgId),
        static_cast<uint64_t>(tagHash),
        static_cast<int32_t>(op),
        static_cast<uint64_t>(bucketMask),
        stackOut,
        useCap);
    if (count > 0) {
        env->SetLongArrayRegion(
            outPacked, 0, static_cast<jsize>(count * 5), reinterpret_cast<const jlong*>(stackOut));
    }
    return static_cast<jint>(count);
}

static jlong nativeMergeEvents(
    jint uid,
    jint pkgId,
    jlong dstTagHash,
    jlong dstBucketMask,
    jlong srcTagHash,
    jlong srcBucketMask,
    jint op) {
    return static_cast<jlong>(yasvara_appops_merge_events(
        static_cast<uint32_t>(uid),
        static_cast<uint32_t>(pkgId),
        static_cast<uint64_t>(dstTagHash),
        static_cast<uint64_t>(dstBucketMask),
        static_cast<uint64_t>(srcTagHash),
        static_cast<uint64_t>(srcBucketMask),
        static_cast<int32_t>(op)));
}

static void nativeEvictPkgEvents(jint uid, jint pkgId) {
    yasvara_appops_evict_pkg_events(static_cast<uint32_t>(uid), static_cast<uint32_t>(pkgId));
}

static void nativeEvictUidEvents(jint uid) {
    yasvara_appops_evict_uid_events(static_cast<uint32_t>(uid));
}

static const JNINativeMethod gMethods[] = {
    {"nativeInit", "()Z", reinterpret_cast<void*>(nativeInit)},
    {"nativeSetDefaultModes", "([B)V", reinterpret_cast<void*>(nativeSetDefaultModes)},
    {"nativeSetResettableOps", "([B)V", reinterpret_cast<void*>(nativeSetResettableOps)},
    {"nativeSetRestrictionMask", "(JJJ)V", reinterpret_cast<void*>(nativeSetRestrictionMask)},
    {"nativeIsOpRestricted", "(I)Z", reinterpret_cast<void*>(nativeIsOpRestricted)},
    {"nativeGetEpoch", "()J", reinterpret_cast<void*>(nativeGetEpoch)},
    {"nativeBumpEpoch", "()J", reinterpret_cast<void*>(nativeBumpEpoch)},
    {"nativeCheckUidMode", "(II)I", reinterpret_cast<void*>(nativeCheckUidMode)},
    {"nativeCheckPkgMode", "(ILjava/lang/String;I)I", reinterpret_cast<void*>(nativeCheckPkgMode)},
    {"nativeCheckOp", "(IILjava/lang/String;I)I", reinterpret_cast<void*>(nativeCheckOp)},
    {"nativePutUidModeIfEpoch", "(IIIJ)V", reinterpret_cast<void*>(nativePutUidModeIfEpoch)},
    {"nativePutPkgModeIfEpoch", "(ILjava/lang/String;IIJ)V",
     reinterpret_cast<void*>(nativePutPkgModeIfEpoch)},
    {"nativeSetUidMode", "(III)V", reinterpret_cast<void*>(nativeSetUidMode)},
    {"nativeSetPkgMode", "(ILjava/lang/String;II)V", reinterpret_cast<void*>(nativeSetPkgMode)},
    {"nativeRemoveUid", "(I)V", reinterpret_cast<void*>(nativeRemoveUid)},
    {"nativeRemovePkg", "(ILjava/lang/String;)V", reinterpret_cast<void*>(nativeRemovePkg)},
    {"nativeResetAllModes", "()V", reinterpret_cast<void*>(nativeResetAllModes)},
    {"nativeVerifyCacheCheck", "(ILjava/lang/String;Ljava/lang/String;)I",
     reinterpret_cast<void*>(nativeVerifyCacheCheck)},
    {"nativeVerifyCachePut", "(ILjava/lang/String;Ljava/lang/String;IJ)V",
     reinterpret_cast<void*>(nativeVerifyCachePut)},
    {"nativeVerifyCacheInvalidateUid", "(I)V",
     reinterpret_cast<void*>(nativeVerifyCacheInvalidateUid)},
    {"nativeVerifyCacheInvalidatePkg", "(ILjava/lang/String;)V",
     reinterpret_cast<void*>(nativeVerifyCacheInvalidatePkg)},
    {"nativeInternPkg", "(Ljava/lang/String;)I", reinterpret_cast<void*>(nativeInternPkg)},
    {"nativeHashTag", "(Ljava/lang/String;)J", reinterpret_cast<void*>(nativeHashTag)},
    {"nativeNoteOp", "(IILjava/lang/String;Ljava/lang/String;IIIIJJI)J",
     reinterpret_cast<void*>(nativeNoteOp)},
    {"nativeRecordAccess", "(IIJIIIJJIZ)I", reinterpret_cast<void*>(nativeRecordAccess)},
    {"nativeRecordReject", "(IIJIIIJI)I", reinterpret_cast<void*>(nativeRecordReject)},
    {"nativeFlushEvents", "(IIJIJ[J)I", reinterpret_cast<void*>(nativeFlushEvents)},
    {"nativeMergeEvents", "(IIJJJJI)J", reinterpret_cast<void*>(nativeMergeEvents)},
    {"nativeEvictPkgEvents", "(II)V", reinterpret_cast<void*>(nativeEvictPkgEvents)},
    {"nativeEvictUidEvents", "(I)V", reinterpret_cast<void*>(nativeEvictUidEvents)},
};

}  // namespace

int register_android_server_appop_YasvaraAppOps(JNIEnv* env) {
    return RegisterMethodsOrDie(
        env, "com/android/server/appop/YasvaraAppOps", gMethods, NELEM(gMethods));
}

}  // namespace android
