// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#define LOG_TAG "YasvaraSnapshotNative"

#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/ScopedUtfChars.h>
#include <utils/Log.h>
#include <yasvara_snapshot.h>

#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>

namespace android {

namespace {

static_assert(sizeof(YasvaraTaskSnapshotMeta) == 80,
              "YasvaraTaskSnapshotMeta size ABI mismatch with Rust");
static_assert(alignof(YasvaraTaskSnapshotMeta) == 8,
              "YasvaraTaskSnapshotMeta alignment ABI mismatch with Rust");

constexpr jint kStatusOk = 0;
constexpr jint kStatusFallback = 1;
constexpr jint kStatusIoError = -1;

struct ScopedAhbUnlock {
    AHardwareBuffer* buf = nullptr;
    ~ScopedAhbUnlock() {
        if (buf != nullptr) {
            AHardwareBuffer_unlock(buf, nullptr);
        }
    }
    void release() {
        if (buf != nullptr) {
            AHardwareBuffer_unlock(buf, nullptr);
            buf = nullptr;
        }
    }
};

struct ScopedAhbRelease {
    AHardwareBuffer* buf = nullptr;
    ~ScopedAhbRelease() {
        if (buf != nullptr) {
            AHardwareBuffer_release(buf);
        }
    }
};

bool writeAllFd(int fd, const uint8_t* data, size_t len) {
    size_t written = 0;
    while (written < len) {
        ssize_t n = TEMP_FAILURE_RETRY(write(fd, data + written, len - written));
        if (n <= 0) {
            return false;
        }
        written += static_cast<size_t>(n);
    }
    return true;
}

bool fdWriteCallback(void* ctx, const uint8_t* data, size_t len) {
    int fd = *static_cast<int*>(ctx);
    return writeAllFd(fd, data, len);
}

bool writeFileAtomic(const char* path, const uint8_t* data, size_t len) {
    std::string tmpPath(path);
    tmpPath.append(".tmp");

    int fd = TEMP_FAILURE_RETRY(
            open(tmpPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600));
    if (fd < 0) {
        ALOGE("open(%s) failed: %s", tmpPath.c_str(), strerror(errno));
        return false;
    }

    bool ok = writeAllFd(fd, data, len) && (TEMP_FAILURE_RETRY(fsync(fd)) == 0);
    int closeRc = close(fd);
    if (!ok || closeRc != 0) {
        unlink(tmpPath.c_str());
        return false;
    }
    if (rename(tmpPath.c_str(), path) != 0) {
        ALOGE("rename(%s -> %s) failed: %s", tmpPath.c_str(), path, strerror(errno));
        unlink(tmpPath.c_str());
        return false;
    }
    return true;
}

bool encodeBufferToJpegFile(const char* path, const void* srcBits, uint32_t width, uint32_t height,
                            uint32_t stridePixels, bool is565, int quality) {
    int fd = TEMP_FAILURE_RETRY(
            open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600));
    if (fd < 0) {
        ALOGE("open(%s) failed: %s", path, strerror(errno));
        return false;
    }

    bool ok;
    if (is565) {
        ok = yasvara_encode_jpeg_rgb565(
                static_cast<const uint16_t*>(srcBits),
                width, height, stridePixels, quality, fdWriteCallback, &fd);
    } else {
        ok = yasvara_encode_jpeg_rgba8888(
                static_cast<const uint8_t*>(srcBits),
                width, height, stridePixels, quality, fdWriteCallback, &fd);
    }
    int closeRc = close(fd);
    if (!ok || closeRc != 0) {
        unlink(path);
        return false;
    }
    return true;
}

bool encodeLowResAndOptionalHwBuffer(
        const char* lowResPath, const void* srcBits, const AHardwareBuffer_Desc& srcDesc,
        float scale, int quality, bool wantLowResHwBuffer,
        AHardwareBuffer** outLowResAhb) {
    const uint32_t dstW = std::max<uint32_t>(1, static_cast<uint32_t>(srcDesc.width * scale));
    const uint32_t dstH = std::max<uint32_t>(1, static_cast<uint32_t>(srcDesc.height * scale));
    const bool is565 = (srcDesc.format == AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM);
    const bool exact2x = (dstW * 2 <= srcDesc.width) && (dstH * 2 <= srcDesc.height)
            && (fabsf(scale - 0.5f) < 0.005f);

    ScopedAhbRelease dstAhbHolder;
    ScopedAhbUnlock dstUnlock;
    std::vector<uint8_t> scratchRgba;
    std::vector<uint16_t> scratch565;

    void* dstBits = nullptr;
    uint32_t dstStride = dstW;

    if (wantLowResHwBuffer) {
        AHardwareBuffer_Desc dstDesc{};
        dstDesc.width = dstW;
        dstDesc.height = dstH;
        dstDesc.layers = 1;
        dstDesc.format = srcDesc.format;
        dstDesc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE
                | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
                | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
        if (AHardwareBuffer_allocate(&dstDesc, &dstAhbHolder.buf) != 0
                || dstAhbHolder.buf == nullptr) {
            return false;
        }
        AHardwareBuffer_Desc actualDesc{};
        AHardwareBuffer_describe(dstAhbHolder.buf, &actualDesc);
        dstStride = actualDesc.stride;
        if (AHardwareBuffer_lock(
                    dstAhbHolder.buf,
                    AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                    -1, nullptr, &dstBits) != 0 || dstBits == nullptr) {
            return false;
        }
        dstUnlock.buf = dstAhbHolder.buf;
    } else if (lowResPath != nullptr) {
        if (is565) {
            scratch565.resize(static_cast<size_t>(dstW) * dstH);
            dstBits = scratch565.data();
        } else {
            scratchRgba.resize(static_cast<size_t>(dstW) * dstH * 4);
            dstBits = scratchRgba.data();
        }
    } else {
        return true;
    }

    const uint64_t stepYQ16 = (static_cast<uint64_t>(srcDesc.height) << 16) / dstH;

    if (is565) {
        const auto* srcBase = static_cast<const uint16_t*>(srcBits);
        auto* dstBase = static_cast<uint16_t*>(dstBits);
        for (uint32_t y = 0; y < dstH; ++y) {
            uint16_t* dstRow565 = dstBase + static_cast<size_t>(y) * dstStride;
            if (exact2x) {
                const uint32_t sy = y * 2;
                yasvara_downscale_2x_rgb565_row(
                        srcBase + static_cast<size_t>(sy) * srcDesc.stride,
                        srcBase + static_cast<size_t>(sy + 1) * srcDesc.stride,
                        srcDesc.width, nullptr, dstRow565, dstW);
            } else {
                const uint64_t syQ16 = static_cast<uint64_t>(y) * stepYQ16;
                const uint32_t y0 = std::min<uint32_t>(
                        static_cast<uint32_t>(syQ16 >> 16), srcDesc.height - 1);
                const uint32_t y1 = std::min<uint32_t>(y0 + 1, srcDesc.height - 1);
                const uint32_t fyQ8 = static_cast<uint32_t>((syQ16 >> 8) & 0xFF);
                yasvara_downscale_bilinear_rgb565_row(
                        srcBase + static_cast<size_t>(y0) * srcDesc.stride,
                        srcBase + static_cast<size_t>(y1) * srcDesc.stride,
                        srcDesc.width, fyQ8, nullptr, dstRow565, dstW);
            }
        }
    } else {
        const auto* srcBase = static_cast<const uint8_t*>(srcBits);
        auto* dstBase = static_cast<uint8_t*>(dstBits);
        const size_t srcStrideBytes = static_cast<size_t>(srcDesc.stride) * 4;
        const size_t dstStrideBytes = static_cast<size_t>(dstStride) * 4;
        for (uint32_t y = 0; y < dstH; ++y) {
            uint8_t* dstRowRgba = dstBase + static_cast<size_t>(y) * dstStrideBytes;
            if (exact2x) {
                const uint32_t sy = y * 2;
                yasvara_downscale_2x_rgba8888_row(
                        srcBase + static_cast<size_t>(sy) * srcStrideBytes,
                        srcBase + static_cast<size_t>(sy + 1) * srcStrideBytes,
                        srcDesc.width, nullptr, dstRowRgba, dstW);
            } else {
                const uint64_t syQ16 = static_cast<uint64_t>(y) * stepYQ16;
                const uint32_t y0 = std::min<uint32_t>(
                        static_cast<uint32_t>(syQ16 >> 16), srcDesc.height - 1);
                const uint32_t y1 = std::min<uint32_t>(y0 + 1, srcDesc.height - 1);
                const uint32_t fyQ8 = static_cast<uint32_t>((syQ16 >> 8) & 0xFF);
                yasvara_downscale_bilinear_rgba8888_row(
                        srcBase + static_cast<size_t>(y0) * srcStrideBytes,
                        srcBase + static_cast<size_t>(y1) * srcStrideBytes,
                        srcDesc.width, fyQ8, nullptr, dstRowRgba, dstW);
            }
        }
    }

    if (lowResPath != nullptr) {
        if (!encodeBufferToJpegFile(lowResPath, dstBits, dstW, dstH, dstStride, is565, quality)) {
            return false;
        }
    }

    dstUnlock.release();

    if (wantLowResHwBuffer && outLowResAhb != nullptr) {
        *outLowResAhb = dstAhbHolder.buf;
        dstAhbHolder.buf = nullptr;
    }
    return true;
}

jboolean nativeWriteProto(
        JNIEnv* env, jclass /* clazz */, jstring jPath,
        jlong id, jint orientation, jint rotation, jint taskWidth, jint taskHeight,
        jint insetLeft, jint insetTop, jint insetRight, jint insetBottom,
        jint lbLeft, jint lbTop, jint lbRight, jint lbBottom,
        jint windowingMode, jint appearance, jint uiMode, jint densityDpi,
        jboolean isRealSnapshot, jboolean isTranslucent, jstring jTopComponent) {
    if (jPath == nullptr) {
        return JNI_FALSE;
    }
    ScopedUtfChars path(env, jPath);
    if (path.c_str() == nullptr) {
        return JNI_FALSE;
    }

    YasvaraTaskSnapshotMeta meta{};
    meta.id = static_cast<int64_t>(id);
    meta.orientation = static_cast<int32_t>(orientation);
    meta.rotation = static_cast<int32_t>(rotation);
    meta.task_width = static_cast<int32_t>(taskWidth);
    meta.task_height = static_cast<int32_t>(taskHeight);
    meta.inset_left = static_cast<int32_t>(insetLeft);
    meta.inset_top = static_cast<int32_t>(insetTop);
    meta.inset_right = static_cast<int32_t>(insetRight);
    meta.inset_bottom = static_cast<int32_t>(insetBottom);
    meta.letterbox_inset_left = static_cast<int32_t>(lbLeft);
    meta.letterbox_inset_top = static_cast<int32_t>(lbTop);
    meta.letterbox_inset_right = static_cast<int32_t>(lbRight);
    meta.letterbox_inset_bottom = static_cast<int32_t>(lbBottom);
    meta.windowing_mode = static_cast<int32_t>(windowingMode);
    meta.appearance = static_cast<int32_t>(appearance);
    meta.ui_mode = static_cast<int32_t>(uiMode);
    meta.density_dpi = static_cast<int32_t>(densityDpi);
    meta.is_real_snapshot = isRealSnapshot ? 1 : 0;
    meta.is_translucent = isTranslucent ? 1 : 0;

    const uint8_t* compPtr = nullptr;
    size_t compLen = 0;
    std::string compStorage;
    if (jTopComponent != nullptr) {
        ScopedUtfChars comp(env, jTopComponent);
        if (comp.c_str() != nullptr) {
            compStorage.assign(comp.c_str(), comp.size());
            compPtr = reinterpret_cast<const uint8_t*>(compStorage.data());
            compLen = compStorage.size();
        }
    }

    uint8_t stackBuf[512];
    size_t encoded = yasvara_snapshot_encode_proto(&meta, compPtr, compLen, stackBuf,
                                                   sizeof(stackBuf));
    if (encoded > 0) {
        return writeFileAtomic(path.c_str(), stackBuf, encoded) ? JNI_TRUE : JNI_FALSE;
    }

    // Rare long component string fallback (>~350 bytes).
    std::vector<uint8_t> dynBuf(compLen + 256);
    encoded = yasvara_snapshot_encode_proto(&meta, compPtr, compLen, dynBuf.data(), dynBuf.size());
    if (encoded == 0 && compLen > 0) {
        return JNI_FALSE;
    }
    return writeFileAtomic(path.c_str(), dynBuf.data(), encoded) ? JNI_TRUE : JNI_FALSE;
}

jobject nativePersistBuffer(
        JNIEnv* env, jclass /* clazz */, jobject jHwBuffer,
        jstring jHighResPath, jstring jLowResPath, jfloat lowResScale,
        jint quality, jboolean wantLowResHwBuffer, jintArray jOutStatus) {
    auto setStatus = [&](jint status) {
        if (jOutStatus != nullptr && env->GetArrayLength(jOutStatus) >= 1) {
            env->SetIntArrayRegion(jOutStatus, 0, 1, &status);
        }
    };

    if (jHwBuffer == nullptr) {
        setStatus(kStatusFallback);
        return nullptr;
    }

    AHardwareBuffer* srcBuf = AHardwareBuffer_fromHardwareBuffer(env, jHwBuffer);
    if (srcBuf == nullptr) {
        setStatus(kStatusFallback);
        return nullptr;
    }

    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(srcBuf, &desc);
    const bool supportedFmt = (desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM)
            || (desc.format == AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM)
            || (desc.format == AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM);
    if (!supportedFmt || desc.width == 0 || desc.height == 0 || desc.stride < desc.width
            || (desc.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) != 0) {
        setStatus(kStatusFallback);
        return nullptr;
    }

    void* srcBits = nullptr;
    if (AHardwareBuffer_lock(srcBuf, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &srcBits)
                != 0 || srcBits == nullptr) {
        setStatus(kStatusFallback);
        return nullptr;
    }
    ScopedAhbUnlock srcUnlock{srcBuf};

    std::string highPath;
    if (jHighResPath != nullptr) {
        ScopedUtfChars s(env, jHighResPath);
        if (s.c_str() != nullptr) {
            highPath.assign(s.c_str(), s.size());
        }
    }
    std::string lowPath;
    if (jLowResPath != nullptr) {
        ScopedUtfChars s(env, jLowResPath);
        if (s.c_str() != nullptr) {
            lowPath.assign(s.c_str(), s.size());
        }
    }

    const bool is565 = (desc.format == AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM);
    ScopedAhbRelease lowResAhb;

    const bool doLowRes = (!lowPath.empty() || wantLowResHwBuffer)
            && (lowResScale > 0.0f && lowResScale < 1.0f);
    if (doLowRes) {
        if (!encodeLowResAndOptionalHwBuffer(
                    lowPath.empty() ? nullptr : lowPath.c_str(),
                    srcBits, desc, lowResScale, quality, wantLowResHwBuffer == JNI_TRUE,
                    &lowResAhb.buf)) {
            setStatus(kStatusIoError);
            return nullptr;
        }
    }

    if (!highPath.empty()) {
        if (!encodeBufferToJpegFile(highPath.c_str(), srcBits, desc.width, desc.height,
                                    desc.stride, is565, quality)) {
            setStatus(kStatusIoError);
            return nullptr;
        }
    }

    srcUnlock.release();

    jobject jLowResHwBuf = nullptr;
    if (wantLowResHwBuffer == JNI_TRUE && lowResAhb.buf != nullptr) {
        jLowResHwBuf = AHardwareBuffer_toHardwareBuffer(env, lowResAhb.buf);
        if (jLowResHwBuf == nullptr) {
            setStatus(kStatusFallback);
            return nullptr;
        }
    }

    setStatus(kStatusOk);
    return jLowResHwBuf;
}

const JNINativeMethod gMethods[] = {
    {"nativeWriteProto",
     "(Ljava/lang/String;JIIIIIIIIIIIIIIIIZZLjava/lang/String;)Z",
     reinterpret_cast<void*>(nativeWriteProto)},
    {"nativePersistBuffer",
     "(Landroid/hardware/HardwareBuffer;Ljava/lang/String;Ljava/lang/String;FIZ[I)"
     "Landroid/hardware/HardwareBuffer;",
     reinterpret_cast<void*>(nativePersistBuffer)},
};

} // namespace

int register_com_android_server_wm_SnapshotPersistNative(JNIEnv* env) {
    return jniRegisterNativeMethods(
            env, "com/android/server/wm/SnapshotPersistQueue", gMethods, NELEM(gMethods));
}

} // namespace android
