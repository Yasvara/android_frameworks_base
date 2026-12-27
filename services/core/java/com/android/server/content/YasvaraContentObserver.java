// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

package com.android.server.content;

import android.annotation.NonNull;
import android.annotation.Nullable;

import dalvik.annotation.optimization.CriticalNative;

import java.lang.ref.Cleaner;

/**
 * Zero-GC bridge to the off-heap Rust URI observer radix trie ({@code libyasvara_content_observer}).
 *
 * <p>Java retains full ownership of {@code IContentObserver} binders and death links; native
 * exclusively stores dense integer handles, flat UTF-8 segment arenas, CRC32C high-fanout tables,
 * and O(1) reverse-index removal pointers.
 */
final class YasvaraContentObserver {
    private static final int INITIAL_SCRATCH_CAP = 64;
    private static final Cleaner sCleaner = Cleaner.create();

    private static final ThreadLocal<int[]> sScratchBuf =
            ThreadLocal.withInitial(() -> new int[INITIAL_SCRATCH_CAP]);

    private final long mEngine;
    @SuppressWarnings("unused")
    private final Cleaner.Cleanable mCleanable;

    private YasvaraContentObserver(long engine) {
        mEngine = engine;
        mCleanable = sCleaner.register(this, new Releaser(engine));
    }

    @Nullable
    static YasvaraContentObserver create() {
        try {
            final long engine = nativeCreate();
            return engine != 0L ? new YasvaraContentObserver(engine) : null;
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    boolean insert(
            int handle,
            @NonNull String authority,
            @Nullable String encodedPath,
            int userId,
            boolean notifyDescendants) {
        return nativeInsert(mEngine, handle, authority, encodedPath, userId, notifyDescendants);
    }

    int removeHandle(int handle) {
        return nativeRemoveHandle(mEngine, handle);
    }

    int nodeCount() {
        return nativeNodeCount(mEngine);
    }

    /**
     * Collects matching handles into a thread-local reusable {@code int[]} buffer, automatically
     * growing it if Rust signals overflow via a negative required capacity.
     *
     * @return count of matched handles written to {@link #getLastScratchBuffer()}; caller must
     *         consume the buffer before invoking {@code collect} again on the same thread.
     */
    int collect(
            @NonNull String authority,
            @Nullable String encodedPath,
            int targetUserId,
            int notifyFlags,
            int senderHandle,
            boolean wantsSelf) {
        int[] buf = sScratchBuf.get();
        int rc = nativeCollect(
                mEngine,
                authority,
                encodedPath,
                targetUserId,
                notifyFlags,
                senderHandle,
                wantsSelf,
                buf);
        if (rc < 0) {
            final int required = -rc;
            int newCap = buf.length << 1;
            while (newCap < required) {
                newCap <<= 1;
            }
            buf = new int[newCap];
            sScratchBuf.set(buf);
            rc = nativeCollect(
                    mEngine,
                    authority,
                    encodedPath,
                    targetUserId,
                    notifyFlags,
                    senderHandle,
                    wantsSelf,
                    buf);
        }
        return Math.max(rc, 0);
    }

    int[] getLastScratchBuffer() {
        return sScratchBuf.get();
    }

    private static final class Releaser implements Runnable {
        private final long mPtr;

        Releaser(long ptr) {
            mPtr = ptr;
        }

        @Override
        public void run() {
            if (mPtr != 0L) {
                nativeDestroy(mPtr);
            }
        }
    }

    private static native long nativeCreate();
    private static native void nativeDestroy(long engine);
    private static native boolean nativeInsert(
            long engine,
            int handle,
            String authority,
            String encodedPath,
            int userId,
            boolean notifyDescendants);
    @CriticalNative
    private static native int nativeRemoveHandle(long engine, int handle);
    private static native int nativeCollect(
            long engine,
            String authority,
            String encodedPath,
            int targetUserId,
            int notifyFlags,
            int senderHandle,
            boolean wantsSelf,
            int[] outHandles);
    @CriticalNative
    private static native int nativeNodeCount(long engine);
}
