/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.am.psc;

import android.annotation.Nullable;

import dalvik.annotation.optimization.CriticalNative;
import dalvik.annotation.optimization.FastNative;

/**
 * SPEC-0063 + Wave 3C: Zero-GC native bridge to {@code libyasvara_oom_adj} (pure {@code #![no_std]}
 * AArch64 NEON branchless {@code adjToSlot}, Level 1 Persistent Incremental SoA Graph, and
 * hardware L3 MPAM {@code qcom_mpam} task isolation).
 */
final class OomAdjusterNative {
    static final int MAX_NODES = 2048;

    private static final ProcessRecordInternal[] sNodeTable = new ProcessRecordInternal[MAX_NODES];

    private OomAdjusterNative() {}

    /** Branchless AArch64 NEON 18-slot {@code adjToSlot} via {@code @CriticalNative}. */
    @CriticalNative
    static native int nativeAdjToSlot(int adj);

    @CriticalNative
    static native int nativeGraphAllocNode();

    @CriticalNative
    static native void nativeGraphFreeNode(int nodeId);

    @CriticalNative
    static native int nativeGraphAddEdge(int fromId, int toId);

    @CriticalNative
    static native int nativeGraphRemoveEdge(int fromId, int toId);

    @CriticalNative
    static native void nativeGraphClearEdges(int fromId);

    @CriticalNative
    static native void nativeGraphSetHighPrio(int nodeId, boolean isHighPrio);

    @FastNative
    static native int nativeGraphBfsReachable(int[] roots, int rootsLen, int[] outNodes);

    /** Assigns {@code pid} to hardware L3 MPAM bg (2/6 ways) or fg (6/6 ways) group. */
    @CriticalNative
    static native void nativeSetMpamGroup(int pid, boolean isBg);

    /** Matches {@code OomAdjusterImpl.isHighPriorityProcess} for Rust BFS parity. */
    static boolean isHighPriority(@Nullable ProcessRecordInternal proc) {
        if (proc == null) {
            return false;
        }
        final int maxAdj = proc.getMaxAdj();
        if (maxAdj >= -900 /* SYSTEM_ADJ */ && maxAdj < 0 /* FOREGROUND_APP_ADJ */) {
            return true;
        }
        return proc.getCurAdj() <= 0 /* FOREGROUND_APP_ADJ */
                && proc.getCurrentSchedulingGroup() > 0 /* SCHED_GROUP_BACKGROUND */
                && proc.getCurProcState() <= 2 /* PROCESS_STATE_TOP */;
    }

    static void syncHighPrio(@Nullable ProcessRecordInternal proc) {
        if (proc != null && proc.mYasvaraGraphId >= 0) {
            nativeGraphSetHighPrio(proc.mYasvaraGraphId, isHighPriority(proc));
        }
    }

    static int ensureNodeId(@Nullable ProcessRecordInternal proc) {
        if (proc == null) {
            return -1;
        }
        int id = proc.mYasvaraGraphId;
        if (id >= 0 && id < MAX_NODES && sNodeTable[id] == proc) {
            return id;
        }
        id = nativeGraphAllocNode();
        if (id >= 0 && id < MAX_NODES) {
            proc.mYasvaraGraphId = id;
            sNodeTable[id] = proc;
            nativeGraphSetHighPrio(id, isHighPriority(proc));
        }
        return id;
    }

    static void releaseNodeId(@Nullable ProcessRecordInternal proc) {
        if (proc == null) {
            return;
        }
        final int id = proc.mYasvaraGraphId;
        if (id >= 0 && id < MAX_NODES) {
            if (sNodeTable[id] == proc) {
                sNodeTable[id] = null;
            }
            proc.mYasvaraGraphId = -1;
            nativeGraphFreeNode(id);
        }
    }

    static @Nullable ProcessRecordInternal getNode(int id) {
        return (id >= 0 && id < MAX_NODES) ? sNodeTable[id] : null;
    }

    static void onAddEdge(@Nullable ProcessRecordInternal from,
            @Nullable ProcessRecordInternal to) {
        if (from == null || to == null || from == to) {
            return;
        }
        final int u = ensureNodeId(from);
        final int v = ensureNodeId(to);
        if (u >= 0 && v >= 0) {
            nativeGraphAddEdge(u, v);
        }
    }

    static void onRemoveEdge(@Nullable ProcessRecordInternal from,
            @Nullable ProcessRecordInternal to) {
        if (from == null || to == null || from == to) {
            return;
        }
        final int u = from.mYasvaraGraphId;
        final int v = to.mYasvaraGraphId;
        if (u >= 0 && v >= 0) {
            nativeGraphRemoveEdge(u, v);
        }
    }

    static void onClearEdges(@Nullable ProcessRecordInternal from) {
        if (from != null && from.mYasvaraGraphId >= 0) {
            nativeGraphClearEdges(from.mYasvaraGraphId);
        }
    }
}
