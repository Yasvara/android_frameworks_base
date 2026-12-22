/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.am.psc;

import dalvik.annotation.optimization.CriticalNative;

/**
 * SPEC-0063: Zero-GC native bridge to {@code libyasvara_oom_adj} (pure {@code #![no_std]}
 * AArch64 NEON branchless {@code adjToSlot} and bitset reachability engine).
 */
final class OomAdjusterNative {
    private OomAdjusterNative() {}

    /**
     * Branchless AArch64 NEON 18-slot {@code adjToSlot} via {@code @CriticalNative}.
     */
    @CriticalNative
    static native int nativeAdjToSlot(int adj);

    /**
     * Batch branchless AArch64 NEON {@code adjToSlot} over {@code count} entries.
     */
    static native void nativeAdjToSlotBatch(int[] adjs, int[] outSlots, int count);

    /**
     * NEON 128-bit {@code vorrq_u64} bitset union: {@code dst[i] |= src[i]} for {@code words}.
     */
    static native void nativeBitsetOr(long[] dst, long[] src, int words);
}
