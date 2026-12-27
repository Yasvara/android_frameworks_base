/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.am;

import android.annotation.NonNull;
import android.annotation.Nullable;

import dalvik.annotation.optimization.CriticalNative;

import java.util.Arrays;

/**
 * SPEC-0064: Zero-GC native bridge to {@code libyasvara_broadcast_queue} (pure {@code #![no_std]}
 * AArch64 NEON 16-wide urgent-flag scanner and indexed binary min-heap).
 *
 * <p>All methods are invoked under {@code BroadcastQueueImpl}'s {@code mService} lock.
 */
final class YasvaraBroadcastHeap {
    static final int FLAG_URGENT = 0x01;
    static final int FLAG_WARM = 0x02;

    private static final int MAX_CAPACITY = 16384;
    private static final int OVERFLOW_ID = -2;

    private long mNativeHandle;
    private int mMaxQueues;
    private BroadcastProcessQueue[] mSlots;
    private boolean[] mInHeap;
    private int[] mFreeIds;
    private int mFreeTop;
    private int mNextId;
    private int mOverflowCount;

    YasvaraBroadcastHeap(int maxQueues) {
        mMaxQueues = maxQueues;
        mNativeHandle = nativeCreate(maxQueues);
        mSlots = new BroadcastProcessQueue[maxQueues];
        mInHeap = new boolean[maxQueues];
        mFreeIds = new int[maxQueues];
        mFreeTop = 0;
        mNextId = 0;
        mOverflowCount = 0;
    }

    /** Returns {@code true} iff every runnable queue is tracked in the native heap. */
    boolean isComplete() {
        return mNativeHandle != 0L && mOverflowCount == 0;
    }

    private boolean grow() {
        if (mMaxQueues >= MAX_CAPACITY) {
            return false;
        }
        final int newMax = Math.min(mMaxQueues << 1, MAX_CAPACITY);
        final long newHandle = nativeCreate(newMax);
        if (newHandle == 0L) {
            return false;
        }
        final BroadcastProcessQueue[] newSlots = Arrays.copyOf(mSlots, newMax);
        final boolean[] newInHeap = Arrays.copyOf(mInHeap, newMax);
        final int[] newFreeIds = Arrays.copyOf(mFreeIds, newMax);
        for (int id = 0; id < mNextId; id++) {
            if (newInHeap[id]) {
                final BroadcastProcessQueue q = newSlots[id];
                if (q != null) {
                    int flags = 0;
                    if (q.isPendingUrgent()) {
                        flags |= FLAG_URGENT;
                    }
                    if (q.isProcessWarm()) {
                        flags |= FLAG_WARM;
                    }
                    nativeUpsert(newHandle, id, q.getRunnableAt(), flags);
                }
            }
        }
        final long oldHandle = mNativeHandle;
        mNativeHandle = newHandle;
        mMaxQueues = newMax;
        mSlots = newSlots;
        mInHeap = newInHeap;
        mFreeIds = newFreeIds;
        if (oldHandle != 0L) {
            nativeDestroy(oldHandle);
        }
        return true;
    }

    private int ensureId(@NonNull BroadcastProcessQueue queue) {
        int id = queue.mYasvaraHeapId;
        if (id >= 0) {
            return id;
        }
        final boolean wasOverflow = (id == OVERFLOW_ID);
        if (mFreeTop > 0) {
            id = mFreeIds[--mFreeTop];
        } else if (mNextId < mMaxQueues || grow()) {
            id = mNextId++;
        } else {
            return -1;
        }
        if (wasOverflow && mOverflowCount > 0) {
            mOverflowCount--;
        }
        queue.mYasvaraHeapId = id;
        mSlots[id] = queue;
        return id;
    }

    void upsert(@NonNull BroadcastProcessQueue queue) {
        if (mNativeHandle == 0L) {
            if (queue.mYasvaraHeapId != OVERFLOW_ID) {
                queue.mYasvaraHeapId = OVERFLOW_ID;
                mOverflowCount++;
            }
            return;
        }
        final int id = ensureId(queue);
        if (id < 0) {
            if (queue.mYasvaraHeapId != OVERFLOW_ID) {
                queue.mYasvaraHeapId = OVERFLOW_ID;
                mOverflowCount++;
            }
            return;
        }
        int flags = 0;
        if (queue.isPendingUrgent()) {
            flags |= FLAG_URGENT;
        }
        if (queue.isProcessWarm()) {
            flags |= FLAG_WARM;
        }
        mInHeap[id] = true;
        nativeUpsert(mNativeHandle, id, queue.getRunnableAt(), flags);
    }

    void remove(@NonNull BroadcastProcessQueue queue) {
        final int id = queue.mYasvaraHeapId;
        if (id == OVERFLOW_ID) {
            queue.mYasvaraHeapId = -1;
            if (mOverflowCount > 0) {
                mOverflowCount--;
            }
            return;
        }
        if (id < 0 || !mInHeap[id]) {
            return;
        }
        mInHeap[id] = false;
        if (mNativeHandle != 0L) {
            nativeRemove(mNativeHandle, id);
        }
    }

    void release(@NonNull BroadcastProcessQueue queue) {
        final int id = queue.mYasvaraHeapId;
        if (id == OVERFLOW_ID) {
            queue.mYasvaraHeapId = -1;
            if (mOverflowCount > 0) {
                mOverflowCount--;
            }
            return;
        }
        if (id < 0) {
            return;
        }
        if (mInHeap[id]) {
            mInHeap[id] = false;
            if (mNativeHandle != 0L) {
                nativeRemove(mNativeHandle, id);
            }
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

    private static native long nativeCreate(int maxQueues);
    private static native void nativeDestroy(long handle);
    @CriticalNative
    private static native void nativeUpsert(long handle, int queueId, long runnableAt, int flags);
    @CriticalNative
    private static native void nativeRemove(long handle, int queueId);
    @CriticalNative
    private static native int nativeFindMinUrgentId(long handle);
}
