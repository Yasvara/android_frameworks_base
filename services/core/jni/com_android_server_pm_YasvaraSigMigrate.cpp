// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraSigMigrate"

#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <stdint.h>

#include "core_jni_helpers.h"
#include "rust_sig_migrate/include/yasvara_sig_migrate.h"

namespace android {

namespace {

static jlong nativeEvaluateMigration(JNIEnv* /* env */, jclass /* clazz */, jint inputFlags) {
    YasvaraSigMigrationDecision decision{};
    yasvara_sig_evaluate_migration(static_cast<uint32_t>(inputFlags), &decision);
    // Pack verdict (bits 0..3), reason_mask (bits 4..19), hardening_mask (bits 20..31) into jlong.
    const uint64_t packed =
        (static_cast<uint64_t>(decision.verdict & 0xFu)) |
        (static_cast<uint64_t>(decision.reason_mask & 0xFFFFu) << 4) |
        (static_cast<uint64_t>(decision.hardening_mask & 0xFFFu) << 20);
    return static_cast<jlong>(packed);
}

static jstring nativeCertSha256Hex(JNIEnv* env, jclass /* clazz */, jbyteArray certDer) {
    if (certDer == nullptr) {
        return nullptr;
    }
    const jsize len = env->GetArrayLength(certDer);
    if (len <= 0) {
        return nullptr;
    }
    jbyte* bytes = env->GetByteArrayElements(certDer, nullptr);
    if (bytes == nullptr) {
        return nullptr;
    }
    uint8_t outHex[96];
    const bool ok = yasvara_sig_cert_sha256_hex(
        reinterpret_cast<const uint8_t*>(bytes),
        static_cast<size_t>(len),
        outHex,
        sizeof(outHex));
    env->ReleaseByteArrayElements(certDer, bytes, JNI_ABORT);
    if (!ok) {
        return nullptr;
    }
    return env->NewStringUTF(reinterpret_cast<const char*>(outHex));
}

static const JNINativeMethod gMethods[] = {
    {"nativeEvaluateMigration", "(I)J", reinterpret_cast<void*>(nativeEvaluateMigration)},
    {"nativeCertSha256Hex", "([B)Ljava/lang/String;", reinterpret_cast<void*>(nativeCertSha256Hex)},
};

} // namespace

int register_com_android_server_pm_YasvaraSigMigrate(JNIEnv* env) {
    return jniRegisterNativeMethods(
        env, "com/android/server/pm/YasvaraSigMigrate", gMethods, NELEM(gMethods));
}

} // namespace android
