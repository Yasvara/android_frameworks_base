/*
 * Copyright (C) 2017 The Android Open Source Project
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

#define LOG_TAG "UsbHostManagerJNI"
#include <nativehelper/JNIHelp.h>
#include <stdlib.h>
#include <usbhost/usbhost.h>
#include <usbhost/usbhost_jni.h>

#include "jni.h"
#include "rust_usb_fuse/include/yasvara_usb_fuse.h"
#include "utils/Log.h"

static const int USB_CONTROL_TRANSFER_TIMEOUT_MS = 200;

// com.android.server.usb.descriptors
extern "C" {
jbyteArray JNICALL Java_com_android_server_usb_descriptors_UsbDescriptorParser_getRawDescriptors_1native(
        JNIEnv* env, jobject thiz, jstring deviceAddr) {
    const char *deviceAddrStr = env->GetStringUTFChars(deviceAddr, NULL);
    struct usb_device* device = usb_device_open(deviceAddrStr);
    env->ReleaseStringUTFChars(deviceAddr, deviceAddrStr);

    if (!device) {
        ALOGE("usb_device_open failed");
        return NULL;
    }

    int fd = usb_device_get_fd(device);
    jbyteArray descriptors = usb_jni_read_descriptors(env, fd);
    usb_device_close(device);
    if (descriptors != NULL) {
        const jsize rawLen = env->GetArrayLength(descriptors);
        if (rawLen > 0) {
            jbyte* ptr = env->GetByteArrayElements(descriptors, NULL);
            if (ptr != NULL) {
                const size_t validLen = yasvara_usb_validate_descriptors(
                        reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(rawLen));
                env->ReleaseByteArrayElements(descriptors, ptr, JNI_ABORT);
                if (validLen < static_cast<size_t>(rawLen)) {
                    jbyteArray trimmed = env->NewByteArray(static_cast<jsize>(validLen));
                    if (trimmed != NULL) {
                        if (validLen > 0) {
                            jbyte* srcPtr = env->GetByteArrayElements(descriptors, NULL);
                            if (srcPtr != NULL) {
                                env->SetByteArrayRegion(trimmed, 0, static_cast<jsize>(validLen), srcPtr);
                                env->ReleaseByteArrayElements(descriptors, srcPtr, JNI_ABORT);
                            }
                        }
                        env->DeleteLocalRef(descriptors);
                        descriptors = trimmed;
                    }
                }
            }
        }
    }
    return descriptors;
}

jstring JNICALL Java_com_android_server_usb_descriptors_UsbDescriptorParser_getDescriptorString_1native(
        JNIEnv* env, jobject thiz, jstring deviceAddr, jint stringId) {

    const char *deviceAddrStr = env->GetStringUTFChars(deviceAddr, NULL);
    struct usb_device* device = usb_device_open(deviceAddrStr);
    env->ReleaseStringUTFChars(deviceAddr, deviceAddrStr);

    if (!device) {
        ALOGE("usb_device_open failed");
        return NULL;
    }

    int fd = usb_device_get_fd(device);
    if (fd < 0) {
        ALOGE("usb_device_get_fd failed");
        usb_device_close(device);
        return NULL;
    }

    void* raw_data = NULL;
    size_t raw_len = 0;
    int ret = usb_device_get_string_ucs2(device, stringId, USB_CONTROL_TRANSFER_TIMEOUT_MS,
                                         &raw_data, &raw_len);

    jstring j_str = NULL;

    if (ret >= 0 && raw_data != NULL && raw_len >= 2) {
        // SPEC-0068: AArch64 NEON UTF-16LE NUL-truncation sanitizer.
        size_t clean_chars = yasvara_usb_clean_ucs2_len(
                reinterpret_cast<const uint16_t*>(raw_data), raw_len / 2);
        j_str = env->NewString((const jchar*)raw_data, static_cast<jsize>(clean_chars));
    }
    if (raw_data != NULL) {
        free(raw_data);
    }

    usb_device_close(device);

    return j_str;
}

} // extern "C"
