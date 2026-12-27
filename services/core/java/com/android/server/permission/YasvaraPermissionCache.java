// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

package com.android.server.permission;

import android.annotation.NonNull;

import dalvik.annotation.optimization.CriticalNative;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-string-JNI wait-free permission cache backed by {@code libyasvara_permission_cache}.
 *
 * <p>Permission names are interned into dense {@code u16} IDs ({@code 0..65534}) in Java via a
 * lock-free {@link ConcurrentHashMap} seeded at boot so all hot-path native crossings use
 * {@code @CriticalNative} primitive arguments only (~5-10 ns per lookup, 0 heap allocations).
 */
public final class YasvaraPermissionCache {
    public static final int RESULT_GRANTED = 0;
    public static final int RESULT_DENIED = -1;
    public static final int RESULT_MISS = -2;
    public static final int PERM_ID_OVERFLOW = 0xFFFF;

    private static volatile boolean sReady = false;
    private static volatile boolean sHasCheckPermissionDelegate = false;
    private static final Object sInitLock = new Object();

    private static final ConcurrentHashMap<String, Integer> sPermNameToId =
            new ConcurrentHashMap<>(512);
    private static final AtomicInteger sNextPermId = new AtomicInteger(0);

    private YasvaraPermissionCache() {}

    /** Initializes the off-heap wait-free permission cache singleton once. */
    public static boolean ensureInitialized() {
        if (sReady) {
            return true;
        }
        synchronized (sInitLock) {
            if (sReady) {
                return true;
            }
            try {
                if (!nativeInit()) {
                    return false;
                }
            } catch (UnsatisfiedLinkError e) {
                return false;
            }
            sReady = true;
            return true;
        }
    }

    public static boolean isReady() {
        return sReady || ensureInitialized();
    }

    /** Tracks whether {@code PermissionManagerService.mCheckPermissionDelegate != null}. */
    public static void setHasCheckPermissionDelegate(boolean hasDelegate) {
        sHasCheckPermissionDelegate = hasDelegate;
    }

    public static boolean hasCheckPermissionDelegate() {
        return sHasCheckPermissionDelegate;
    }

    /**
     * Lock-free interner mapping a permission name string to a dense {@code u16} ID
     * ({@code 0..65534}), or {@link #PERM_ID_OVERFLOW} if capacity is exhausted.
     */
    public static int getOrInternPermissionId(@NonNull String permissionName) {
        final Integer existing = sPermNameToId.get(permissionName);
        if (existing != null) {
            return existing;
        }
        if (sNextPermId.get() >= PERM_ID_OVERFLOW) {
            return PERM_ID_OVERFLOW;
        }
        return sPermNameToId.computeIfAbsent(permissionName, k -> {
            final int id = sNextPermId.getAndIncrement();
            return (id >= 0 && id < PERM_ID_OVERFLOW) ? id : PERM_ID_OVERFLOW;
        });
    }

    /** Called by {@code AccessCheckingService} on {@code initialize()} and {@code mutateState()}. */
    public static void onAccessStateMutated() {
        if (sReady) {
            nativeBumpEpoch();
        }
    }

    public static long getEpoch() {
        return sReady ? nativeGetEpoch() : 0L;
    }

    public static int check(int userId, int appId, int permId) {
        if (!sReady || permId < 0 || permId >= PERM_ID_OVERFLOW) {
            return RESULT_MISS;
        }
        return nativeCheck(userId, appId, permId);
    }

    public static void putIfEpoch(
            int userId, int appId, int permId, int result, long expectedEpoch) {
        if (sReady && expectedEpoch != 0L && permId >= 0 && permId < PERM_ID_OVERFLOW) {
            nativePutIfEpoch(userId, appId, permId, result, expectedEpoch);
        }
    }

    static native boolean nativeInit();
    @CriticalNative
    static native long nativeGetEpoch();
    @CriticalNative
    static native long nativeBumpEpoch();
    @CriticalNative
    static native int nativeCheck(int userId, int appId, int permId);
    @CriticalNative
    static native void nativePutIfEpoch(
            int userId, int appId, int permId, int result, long expectedEpoch);
}
