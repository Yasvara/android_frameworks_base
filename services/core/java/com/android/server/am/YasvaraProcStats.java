/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.am;

/**
 * SPEC-0062: Zero-GC native bridge to {@code libyasvara_proc_stats} (pure {@code #![no_std]}
 * AArch64 NEON {@code /proc} parser and SoA delta engine).
 */
final class YasvaraProcStats {
    private YasvaraProcStats() {}

    /**
     * Reads {@code /proc/<pid>/stat} via stack-allocated fd + NEON parser and returns
     * {@code (utime + stime) * jiffyMillis}, or {@code -1} on failure.
     */
    static native long nativeGetCpuTimeForPid(int pid);

    /**
     * Reads {@code /proc/<pid>/schedstat} via stack-allocated fd + fast decimal parser and
     * returns CPU runnable wait delay in milliseconds, or {@code -1} on failure.
     */
    static native long nativeGetCpuDelayTimeForPid(int pid);

    /**
     * Reads the aggregate {@code cpu } line of {@code /proc/stat} into {@code out7}
     * ({@code [user, nice, system, idle, iowait, irq, softirq]} in milliseconds).
     */
    static native boolean nativeReadSystemCpuTotals(long[] out7);
}
