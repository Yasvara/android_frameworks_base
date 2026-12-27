// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

package com.android.server.appop;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.AppOpsManager;
import android.app.AppOpsManager.RestrictionBypass;

import dalvik.annotation.optimization.CriticalNative;
import dalvik.annotation.optimization.FastNative;

/**
 * Zero-GC bridge to the off-heap Rust AppOps engine ({@code libyasvara_appops}).
 *
 * <p>Provides wait-free LSE atomic mode checks, epoch-coherent invalidation hooked into
 * {@code AccessCheckingService}, verified-package caching, and off-heap {@link AttributedOp}
 * timestamp/reject storage.
 */
public final class YasvaraAppOps {
    public static final int MODE_MISS = -1;
    public static final int STATUS_OK = 0;

    // Verify-cache packed bit flags
    public static final int VERIFY_FLAG_ATTR_VALID = 1 << 0;
    public static final int VERIFY_FLAG_BYPASS_PRESENT = 1 << 1;
    public static final int VERIFY_FLAG_BYPASS_SYSTEM = 1 << 2;
    public static final int VERIFY_FLAG_BYPASS_PRIVILEGED = 1 << 3;
    public static final int VERIFY_FLAG_BYPASS_AUDIO_EXEMPT = 1 << 4;

    private static volatile boolean sReady = false;
    private static final Object sInitLock = new Object();

    // Pre-allocated immutable RestrictionBypass combinations (0 heap alloc on verify-cache hit).
    private static final RestrictionBypass[] BYPASS_POOL = new RestrictionBypass[8];

    // Reusable per-thread buffer for flushing up to 35 buckets * 5 longs = 175 longs.
    private static final ThreadLocal<long[]> sFlushBuf =
            ThreadLocal.withInitial(() -> new long[175]);

    static {
        for (int i = 0; i < 8; i++) {
            BYPASS_POOL[i] = new RestrictionBypass(
                    (i & 1) != 0, (i & 2) != 0, (i & 4) != 0);
        }
    }

    private YasvaraAppOps() {}

    /** Initializes the native off-heap arena and populates static op metadata tables once. */
    public static boolean ensureInitialized() {
        if (sReady) {
            return true;
        }
        synchronized (sInitLock) {
            if (sReady) {
                return true;
            }
            if (!nativeInit()) {
                return false;
            }
            final int numOps = AppOpsManager._NUM_OP;
            final byte[] defaults = new byte[numOps];
            final byte[] resettable = new byte[numOps];
            for (int op = 0; op < numOps; op++) {
                defaults[op] = (byte) AppOpsManager.opToDefaultMode(op);
                resettable[op] = (byte) (AppOpsManager.opAllowsReset(op) ? 1 : 0);
            }
            nativeSetDefaultModes(defaults);
            nativeSetResettableOps(resettable);
            sReady = true;
            return true;
        }
    }

    public static boolean isReady() {
        return sReady || ensureInitialized();
    }

    public static long getEpoch() {
        return sReady ? nativeGetEpoch() : 0L;
    }

    /** Called by {@code AccessCheckingService} on {@code initialize()} and {@code mutateState()}. */
    public static void onAccessStateMutated() {
        if (sReady) {
            nativeBumpEpoch();
        }
    }

    public static int checkUidMode(int uid, int op) {
        return sReady ? nativeCheckUidMode(uid, op) : MODE_MISS;
    }

    public static int checkPkgMode(int userId, @NonNull String packageName, int op) {
        return sReady ? nativeCheckPkgMode(userId, packageName, op) : MODE_MISS;
    }

    public static int checkOp(int uid, int userId, @NonNull String packageName, int switchOp) {
        return sReady ? nativeCheckOp(uid, userId, packageName, switchOp) : MODE_MISS;
    }

    public static void putUidModeIfEpoch(int uid, int op, int mode, long expectedEpoch) {
        if (sReady && expectedEpoch != 0L) {
            nativePutUidModeIfEpoch(uid, op, mode, expectedEpoch);
        }
    }

    public static void putPkgModeIfEpoch(
            int userId, @NonNull String packageName, int op, int mode, long expectedEpoch) {
        if (sReady && expectedEpoch != 0L) {
            nativePutPkgModeIfEpoch(userId, packageName, op, mode, expectedEpoch);
        }
    }

    public static void setUidMode(int uid, int op, int mode) {
        if (sReady) {
            nativeSetUidMode(uid, op, mode);
        }
    }

    public static void setPkgMode(int userId, @NonNull String packageName, int op, int mode) {
        if (sReady) {
            nativeSetPkgMode(userId, packageName, op, mode);
        }
    }

    public static void removeUid(int uid) {
        if (sReady) {
            nativeRemoveUid(uid);
        }
    }

    public static void removePkg(int userId, @NonNull String packageName) {
        if (sReady) {
            nativeRemovePkg(userId, packageName);
        }
    }

    public static void resetAllModes() {
        if (sReady) {
            nativeResetAllModes();
        }
    }

    public static void setRestrictionMask(long mask0, long mask1, long mask2) {
        if (isReady()) {
            nativeSetRestrictionMask(mask0, mask1, mask2);
        }
    }

    public static boolean isOpRestricted(int op) {
        return !sReady || nativeIsOpRestricted(op);
    }

    public static int verifyCacheCheck(
            int uid, @NonNull String packageName, @Nullable String attributionTag) {
        return sReady ? nativeVerifyCacheCheck(uid, packageName, attributionTag) : -1;
    }

    public static void verifyCachePut(
            int uid,
            @NonNull String packageName,
            @Nullable String attributionTag,
            int flags,
            long expectedEpoch) {
        if (sReady && expectedEpoch != 0L) {
            nativeVerifyCachePut(uid, packageName, attributionTag, flags, expectedEpoch);
        }
    }

    public static void verifyCacheInvalidateUid(int uid) {
        if (sReady) {
            nativeVerifyCacheInvalidateUid(uid);
        }
    }

    public static void verifyCacheInvalidatePkg(int uid, @NonNull String packageName) {
        if (sReady) {
            nativeVerifyCacheInvalidatePkg(uid, packageName);
        }
    }

    public static int packBypassFlags(@Nullable RestrictionBypass bypass, boolean validAttrTag) {
        int flags = validAttrTag ? VERIFY_FLAG_ATTR_VALID : 0;
        if (bypass != null) {
            flags |= VERIFY_FLAG_BYPASS_PRESENT;
            if (bypass.isSystemUid) flags |= VERIFY_FLAG_BYPASS_SYSTEM;
            if (bypass.isPrivileged) flags |= VERIFY_FLAG_BYPASS_PRIVILEGED;
            if (bypass.isRecordAudioRestrictionExcept) flags |= VERIFY_FLAG_BYPASS_AUDIO_EXEMPT;
        }
        return flags;
    }

    @Nullable
    public static RestrictionBypass unpackBypass(int flags) {
        if ((flags & VERIFY_FLAG_BYPASS_PRESENT) == 0) {
            return null;
        }
        final int idx = ((flags & VERIFY_FLAG_BYPASS_SYSTEM) != 0 ? 1 : 0)
                | ((flags & VERIFY_FLAG_BYPASS_PRIVILEGED) != 0 ? 2 : 0)
                | ((flags & VERIFY_FLAG_BYPASS_AUDIO_EXEMPT) != 0 ? 4 : 0);
        return BYPASS_POOL[idx];
    }

    public static int internPkg(@NonNull String packageName) {
        return isReady() ? nativeInternPkg(packageName) : 0;
    }

    public static long hashTag(@Nullable String attributionTag) {
        if (attributionTag == null || attributionTag.isEmpty()) {
            return 0L;
        }
        return isReady() ? nativeHashTag(attributionTag) : 0L;
    }

    /** Maps standard Android 17 (uidState, opFlags) to dense bit index 0..34, or -1 if non-standard. */
    public static int uidStateToBucketBit(int uidState, int opFlags) {
        final int sIdx;
        switch (uidState) {
            case 100: sIdx = 0; break;
            case 200: sIdx = 1; break;
            case 300: sIdx = 2; break;
            case 400: sIdx = 3; break;
            case 500: sIdx = 4; break;
            case 600: sIdx = 5; break;
            case 700: sIdx = 6; break;
            default: return -1;
        }
        final int fIdx;
        switch (opFlags) {
            case 0x01: fIdx = 0; break;
            case 0x02: fIdx = 1; break;
            case 0x04: fIdx = 2; break;
            case 0x08: fIdx = 3; break;
            case 0x10: fIdx = 4; break;
            default: return -1;
        }
        return sIdx * 5 + fIdx;
    }

    public static long noteOpFast(
            int uid,
            int userId,
            @NonNull String packageName,
            @Nullable String attributionTag,
            int op,
            int switchOp,
            int uidState,
            int opFlags,
            long noteTimeMs,
            long durationMs,
            int count) {
        if (!sReady) {
            return 0xFFL;
        }
        return nativeNoteOp(uid, userId, packageName, attributionTag, op, switchOp,
                uidState, opFlags, noteTimeMs, durationMs, count);
    }

    public static int recordAccess(
            int uid,
            int pkgId,
            long tagHash,
            int op,
            int uidState,
            int opFlags,
            long noteTimeMs,
            long durationMs,
            int count,
            boolean forceOverwrite) {
        if (!sReady || pkgId == 0) {
            return -1;
        }
        return nativeRecordAccess(uid, pkgId, tagHash, op, uidState, opFlags,
                noteTimeMs, durationMs, count, forceOverwrite);
    }

    public static int recordReject(
            int uid,
            int pkgId,
            long tagHash,
            int op,
            int uidState,
            int opFlags,
            long noteTimeMs,
            int count) {
        if (!sReady || pkgId == 0) {
            return -1;
        }
        return nativeRecordReject(uid, pkgId, tagHash, op, uidState, opFlags, noteTimeMs, count);
    }

    public static long[] acquireFlushBuffer() {
        return sFlushBuf.get();
    }

    public static int flushEvents(
            int uid, int pkgId, long tagHash, int op, long bucketMask, @NonNull long[] outPacked) {
        if (!sReady || pkgId == 0 || bucketMask == 0L) {
            return 0;
        }
        return nativeFlushEvents(uid, pkgId, tagHash, op, bucketMask, outPacked);
    }

    public static long mergeEvents(
            int uid,
            int pkgId,
            long dstTagHash,
            long dstBucketMask,
            long srcTagHash,
            long srcBucketMask,
            int op) {
        if (!sReady || pkgId == 0 || srcBucketMask == 0L) {
            return dstBucketMask;
        }
        return nativeMergeEvents(
                uid, pkgId, dstTagHash, dstBucketMask, srcTagHash, srcBucketMask, op);
    }

    public static void evictPkgEvents(int uid, int pkgId) {
        if (sReady && pkgId != 0) {
            nativeEvictPkgEvents(uid, pkgId);
        }
    }

    public static void evictUidEvents(int uid) {
        if (sReady) {
            nativeEvictUidEvents(uid);
        }
    }

    private static native boolean nativeInit();
    private static native void nativeSetDefaultModes(byte[] defaults);
    private static native void nativeSetResettableOps(byte[] resettableFlags);
    @CriticalNative
    private static native void nativeSetRestrictionMask(long mask0, long mask1, long mask2);
    @CriticalNative
    private static native boolean nativeIsOpRestricted(int op);
    @CriticalNative
    private static native long nativeGetEpoch();
    @CriticalNative
    private static native long nativeBumpEpoch();
    @CriticalNative
    private static native int nativeCheckUidMode(int uid, int op);
    @FastNative
    private static native int nativeCheckPkgMode(int userId, String pkg, int op);
    @FastNative
    private static native int nativeCheckOp(int uid, int userId, String pkg, int op);
    @CriticalNative
    private static native void nativePutUidModeIfEpoch(
            int uid, int op, int mode, long expectedEpoch);
    @FastNative
    private static native void nativePutPkgModeIfEpoch(
            int userId, String pkg, int op, int mode, long expectedEpoch);
    @CriticalNative
    private static native void nativeSetUidMode(int uid, int op, int mode);
    @FastNative
    private static native void nativeSetPkgMode(int userId, String pkg, int op, int mode);
    @CriticalNative
    private static native void nativeRemoveUid(int uid);
    @FastNative
    private static native void nativeRemovePkg(int userId, String pkg);
    @CriticalNative
    private static native void nativeResetAllModes();
    @FastNative
    private static native int nativeVerifyCacheCheck(int uid, String pkg, String attrTag);
    @FastNative
    private static native void nativeVerifyCachePut(
            int uid, String pkg, String attrTag, int flags, long expectedEpoch);
    @CriticalNative
    private static native void nativeVerifyCacheInvalidateUid(int uid);
    @FastNative
    private static native void nativeVerifyCacheInvalidatePkg(int uid, String pkg);
    @FastNative
    private static native int nativeInternPkg(String pkg);
    @FastNative
    private static native long nativeHashTag(String attrTag);
    @FastNative
    private static native long nativeNoteOp(
            int uid, int userId, String pkg, String attrTag, int op, int switchOp,
            int uidState, int opFlags, long noteTimeMs, long durationMs, int count);
    @CriticalNative
    private static native int nativeRecordAccess(
            int uid, int pkgId, long tagHash, int op, int uidState, int opFlags,
            long noteTimeMs, long durationMs, int count, boolean forceOverwrite);
    @CriticalNative
    private static native int nativeRecordReject(
            int uid, int pkgId, long tagHash, int op, int uidState, int opFlags,
            long noteTimeMs, int count);
    @FastNative
    private static native int nativeFlushEvents(
            int uid, int pkgId, long tagHash, int op, long bucketMask, long[] outPacked);
    @CriticalNative
    private static native long nativeMergeEvents(
            int uid, int pkgId, long dstTagHash, long dstBucketMask,
            long srcTagHash, long srcBucketMask, int op);
    @CriticalNative
    private static native void nativeEvictPkgEvents(int uid, int pkgId);
    @CriticalNative
    private static native void nativeEvictUidEvents(int uid);
}
