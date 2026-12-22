/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.am;

import android.annotation.NonNull;
import android.annotation.Nullable;

/**
 * SPEC-0064: Zero-GC native bridge to {@code libyasvara_broadcast_queue} (pure {@code #![no_std]}
 * AArch64 NEON 16-wide urgent-flag scanner, indexed binary min-heap, and ARMv8 CRC32C lookup).
 *
 * <p>All methods are invoked under {@code BroadcastQueueImpl}'s {@code mService} lock.
 */
final class YasvaraBroadcastHeap {
    static final int FLAG_URGENT = 0x01;
    static final int FLAG_WARM = 0x02;

    private final long mNativeHandle;
    private final int mMaxQueues;
    private final BroadcastProcessQueue[] mSlots;
    private final int[] mFreeIds;
    private int mFreeTop;
    private int mNextId;

    YasvaraBroadcastHeap(int maxQueues) {
        mMaxQueues = maxQueues;
        mNativeHandle = nativeCreate(maxQueues);
        mSlots = new BroadcastProcessQueue[maxQueues];
        mFreeIds = new int[maxQueues];
        mFreeTop = 0;
        mNextId = 0;
    }

    private int ensureId(@NonNull BroadcastProcessQueue queue) {
        int id = queue.mYasvaraHeapId;
        if (id >= 0) {
            return id;
        }
        if (mFreeTop > 0) {
            id = mFreeIds[--mFreeTop];
        } else if (mNextId < mMaxQueues) {
            id = mNextId++;
        } else {
            return -1;
        }
        queue.mYasvaraHeapId = id;
        mSlots[id] = queue;
        if (mNativeHandle != 0L) {
            nativeUidTablePut(mNativeHandle, queue.uid, queue.processName.hashCode(), id);
        }
        return id;
    }

    void upsert(@NonNull BroadcastProcessQueue queue) {
        if (mNativeHandle == 0L) {
            return;
        }
        final int id = ensureId(queue);
        if (id < 0) {
            return;
        }
        int flags = 0;
        if (queue.isPendingUrgent()) {
            flags |= FLAG_URGENT;
        }
        if (queue.isProcessWarm()) {
            flags |= FLAG_WARM;
        }
        nativeUpsert(mNativeHandle, id, queue.getRunnableAt(), flags);
    }

    void remove(@NonNull BroadcastProcessQueue queue) {
        final int id = queue.mYasvaraHeapId;
        if (mNativeHandle == 0L || id < 0) {
            return;
        }
        nativeRemove(mNativeHandle, id);
    }

    void release(@NonNull BroadcastProcessQueue queue) {
        final int id = queue.mYasvaraHeapId;
        if (id < 0) {
            return;
        }
        if (mNativeHandle != 0L) {
            nativeRemove(mNativeHandle, id);
            nativeUidTableRemove(mNativeHandle, queue.uid, queue.processName.hashCode());
        }
        mSlots[id] = null;
        queue.mYasvaraHeapId = -1;
        if (mFreeTop < mFreeIds.length) {
            mFreeIds[mFreeTop++] = id;
        }
    }

    @Nullable
    BroadcastProcessQueue findMinUrgent() {
        if (mNativeHandle == 0L) {
            return null;
        }
        final int id = nativeFindMinUrgentId(mNativeHandle);
        if (id < 0 || id >= mMaxQueues) {
            return null;
        }
        return mSlots[id];
    }

    @Nullable
    BroadcastProcessQueue lookupByUidAndName(int uid, @NonNull String processName) {
        if (mNativeHandle == 0L) {
            return null;
        }
        final int id = nativeUidTableGet(mNativeHandle, uid, processName.hashCode());
        if (id < 0 || id >= mMaxQueues) {
            return null;
        }
        final BroadcastProcessQueue q = mSlots[id];
        return (q != null && q.uid == uid && processName.equals(q.processName)) ? q : null;
    }

    private static native long nativeCreate(int maxQueues);
    private static native void nativeDestroy(long handle);
    private static native void nativeUpsert(long handle, int queueId, long runnableAt, int flags);
    private static native void nativeRemove(long handle, int queueId);
    private static native int nativeFindMinUrgentId(long handle);
    private static native void nativeUidTablePut(long handle, int uid, int nameHash, int queueId);
    private static native int nativeUidTableGet(long handle, int uid, int nameHash);
    private static native void nativeUidTableRemove(long handle, int uid, int nameHash);
}
