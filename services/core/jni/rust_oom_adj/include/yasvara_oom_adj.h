// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraOomQueueConfig {
    uint32_t max_nodes;   // e.g. 2048
    uint32_t num_slots;   // 1..=32 (18 for adj, 21 for procState)
} YasvaraOomQueueConfig;

#ifdef __cplusplus
static_assert(sizeof(YasvaraOomQueueConfig) == 8, "YasvaraOomQueueConfig size");
static_assert(alignof(YasvaraOomQueueConfig) == 4, "YasvaraOomQueueConfig align");
#else
_Static_assert(sizeof(YasvaraOomQueueConfig) == 8, "YasvaraOomQueueConfig size");
#endif

/// Writes ABI parity pairs [size, align] for YasvaraOomQueueConfig.
void yasvara_oom_adj_abi_sizes(size_t out[2]);

/// Branchless AArch64 NEON 18-slot adjToSlot (exact parity with OomAdjusterImpl.adjToSlot).
int32_t yasvara_oom_adj_to_slot(int32_t adj);

/// Batch branchless AArch64 NEON adjToSlot over `len` raw adj values.
void yasvara_oom_adj_to_slot_batch(const int32_t* adjs, int32_t* out_slots, size_t len);

/// Returns required 64-byte-aligned arena bytes for the O(1) bitmask bucketed queue, or 0 if invalid.
size_t yasvara_oom_adj_queue_bytes(const YasvaraOomQueueConfig* cfg);

/// Initializes a 64-byte-aligned O(1) bitmask bucketed priority queue. Returns 0 on success.
int32_t yasvara_oom_adj_queue_init(
    uint8_t* arena,
    size_t arena_len,
    const YasvaraOomQueueConfig* cfg);

/// Resets all buckets and node links in O(num_slots). Returns 0 on success.
int32_t yasvara_oom_adj_queue_reset(uint8_t* arena, size_t arena_len);

/// Unlinks `node_id` if currently linked, then inserts it into `slot` ordered by ascending `value`.
/// Returns 0 on success.
int32_t yasvara_oom_adj_queue_offer(
    uint8_t* arena,
    size_t arena_len,
    uint32_t node_id,
    uint32_t slot,
    int32_t value);

/// Unlinks `node_id` from its current bucket in O(1). Returns 0 on success.
int32_t yasvara_oom_adj_queue_unlink(uint8_t* arena, size_t arena_len, uint32_t node_id);

/// Pops the highest-priority (lowest slot, lowest value) node_id in O(1) via bitmask CTZ.
/// Returns node_id >= 0, or -1 if empty / invalid.
int32_t yasvara_oom_adj_queue_poll(uint8_t* arena, size_t arena_len);

/// Flat CSR BFS reachability from `roots[0..roots_len]`.
/// Writes reachable bitset into `out_bits[0..words]` (64 bits per word) and returns reachable count.
/// `scratch_queue` must have capacity >= `num_nodes`.
uint32_t yasvara_oom_adj_bfs_reachability(
    uint32_t num_nodes,
    const uint32_t* row_offsets,
    const uint32_t* col_indices,
    size_t num_edges,
    const uint32_t* roots,
    size_t roots_len,
    uint32_t* scratch_queue,
    uint64_t* out_bits,
    size_t words);

/// NEON-accelerated bitwise OR: `dst[i] |= src[i]` for `i in 0..words`.
void yasvara_oom_adj_bitset_or(uint64_t* dst, const uint64_t* src, size_t words);

/// Level 1 Persistent Incremental SoA Graph (zero-alloc, off-heap BSS arena).
int32_t yasvara_oom_graph_alloc_node(void);
void yasvara_oom_graph_free_node(uint32_t node_id);
int32_t yasvara_oom_graph_add_edge(uint32_t from, uint32_t to);
int32_t yasvara_oom_graph_remove_edge(uint32_t from, uint32_t to);
void yasvara_oom_graph_clear_edges(uint32_t from);
void yasvara_oom_graph_set_high_prio(uint32_t node_id, uint32_t is_high_prio);
int32_t yasvara_oom_graph_bfs_reachable(
    const int32_t* roots,
    size_t roots_len,
    int32_t* out_nodes,
    size_t max_out);

#ifdef __cplusplus
}
#endif
