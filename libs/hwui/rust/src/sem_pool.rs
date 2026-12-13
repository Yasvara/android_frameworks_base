/*
 * Copyright (C) 2026 The Android Open Source Project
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

//! Fixed-capacity, lock-free, ABA-safe Vulkan semaphore handle pool.
//!
//! Stores non-zero `VkSemaphore` handles (`u64`, with `0` representing an empty
//! slot / `VK_NULL_HANDLE`) in a bounded array of `AtomicU64` slots so that
//! `pop()` and `push()` perform zero heap allocations.

use std::ffi::c_void;
use std::sync::atomic::{AtomicU64, Ordering};

/// Default pool capacity when `0` is passed to [`hwui_vk_rs_sem_pool_create`].
pub const DEFAULT_CAPACITY: usize = 16;

/// Hard upper bound on the number of slots in a [`HwuiVkSemPool`].
pub const MAX_CAPACITY: usize = 32;

/// Lock-free fixed-capacity pool of signal-only `VkSemaphore` handles.
pub struct HwuiVkSemPool {
    slots: [AtomicU64; MAX_CAPACITY],
    capacity: usize,
}

impl HwuiVkSemPool {
    /// Creates a new empty pool with `capacity` clamped to `1..=MAX_CAPACITY`
    /// (`0` selects [`DEFAULT_CAPACITY`]).
    pub fn new(capacity: usize) -> Self {
        let effective_cap = if capacity == 0 {
            DEFAULT_CAPACITY
        } else {
            capacity.min(MAX_CAPACITY)
        };
        Self {
            slots: std::array::from_fn(|_| AtomicU64::new(0)),
            capacity: effective_cap,
        }
    }

    /// Returns the effective slot capacity of this pool.
    #[inline]
    pub fn capacity(&self) -> usize {
        self.capacity
    }

    /// Pops an available non-zero semaphore handle from the pool, or returns `0`
    /// if the pool is empty.
    pub fn pop(&self) -> u64 {
        for slot in &self.slots[..self.capacity] {
            let mut handle = slot.load(Ordering::Acquire);
            while handle != 0 {
                match slot.compare_exchange_weak(
                    handle,
                    0,
                    Ordering::AcqRel,
                    Ordering::Relaxed,
                ) {
                    Ok(_) => return handle,
                    Err(observed) => handle = observed,
                }
            }
        }
        0
    }

    /// Pushes a non-zero semaphore handle into the pool.
    ///
    /// Returns `false` if `sem_handle == 0` or if all slots are currently full.
    pub fn push(&self, sem_handle: u64) -> bool {
        if sem_handle == 0 {
            return false;
        }
        for slot in &self.slots[..self.capacity] {
            if slot.load(Ordering::Relaxed) == 0
                && slot
                    .compare_exchange(0, sem_handle, Ordering::AcqRel, Ordering::Relaxed)
                    .is_ok()
            {
                return true;
            }
        }
        false
    }

    /// Drains all non-zero handles currently stored in the pool, invoking `f`
    /// for each drained handle.
    pub fn drain_with<F: FnMut(u64)>(&self, mut f: F) {
        for slot in &self.slots[..self.capacity] {
            let handle = slot.swap(0, Ordering::AcqRel);
            if handle != 0 {
                f(handle);
            }
        }
    }
}

/// Allocates and returns a new [`HwuiVkSemPool`] with the requested capacity
/// (`0` defaults to 16; values above 32 are clamped to 32).
#[unsafe(no_mangle)]
pub extern "C" fn hwui_vk_rs_sem_pool_create(capacity: u32) -> *mut HwuiVkSemPool {
    Box::into_raw(Box::new(HwuiVkSemPool::new(capacity as usize)))
}

/// Drains all remaining semaphore handles in `pool`, invoking `destroy_fn(ctx, handle)`
/// for each non-zero handle if `destroy_fn` is non-null, then frees `pool`.
///
/// Passing a null `pool` pointer is a safe no-op.
///
/// # Safety
/// `pool` must be null or a pointer previously returned by
/// [`hwui_vk_rs_sem_pool_create`] that is no longer accessed by any other thread.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_vk_rs_sem_pool_destroy(
    pool: *mut HwuiVkSemPool,
    destroy_fn: Option<unsafe extern "C" fn(*mut c_void, u64)>,
    ctx: *mut c_void,
) {
    if pool.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `pool` was created by `hwui_vk_rs_sem_pool_create` and is destroyed at most once.
    let boxed = unsafe { Box::from_raw(pool) };
    boxed.drain_with(|handle| {
        if let Some(cb) = destroy_fn {
            // SAFETY: Caller guarantees `destroy_fn` is valid to invoke with `ctx` and each drained handle.
            unsafe { cb(ctx, handle) };
        }
    });
}

/// Pops a semaphore handle from `pool`, or returns `0` if `pool` is null or empty.
///
/// # Safety
/// `pool` must be null or a valid pointer to a live [`HwuiVkSemPool`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_vk_rs_sem_pool_pop(pool: *mut HwuiVkSemPool) -> u64 {
    if pool.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `pool` is a valid pointer to a live `HwuiVkSemPool`.
    unsafe { (&*pool).pop() }
}

/// Pushes `sem_handle` into `pool`. Returns `false` if `pool` is null,
/// `sem_handle == 0`, or the pool is full.
///
/// # Safety
/// `pool` must be null or a valid pointer to a live [`HwuiVkSemPool`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_vk_rs_sem_pool_push(
    pool: *mut HwuiVkSemPool,
    sem_handle: u64,
) -> bool {
    if pool.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `pool` is a valid pointer to a live `HwuiVkSemPool`.
    unsafe { (&*pool).push(sem_handle) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;
    use std::ptr;
    use std::sync::atomic::{AtomicBool, AtomicUsize};
    use std::sync::{Arc, Mutex};
    use std::thread;

    #[test]
    fn create_default_and_capped_capacity() {
        let default_pool = HwuiVkSemPool::new(0);
        assert_eq!(default_pool.capacity(), DEFAULT_CAPACITY);

        let small_pool = HwuiVkSemPool::new(5);
        assert_eq!(small_pool.capacity(), 5);

        let capped_pool = HwuiVkSemPool::new(128);
        assert_eq!(capped_pool.capacity(), MAX_CAPACITY);
    }

    #[test]
    fn pop_push_basic_and_zero_handle_rejected() {
        let pool = hwui_vk_rs_sem_pool_create(4);
        assert!(!pool.is_null());

        unsafe {
            assert_eq!(hwui_vk_rs_sem_pool_pop(pool), 0);
            assert!(!hwui_vk_rs_sem_pool_push(pool, 0));
            assert_eq!(hwui_vk_rs_sem_pool_pop(pool), 0);

            assert!(hwui_vk_rs_sem_pool_push(pool, 0x1001));
            assert!(hwui_vk_rs_sem_pool_push(pool, 0x1002));

            let mut popped = HashSet::new();
            popped.insert(hwui_vk_rs_sem_pool_pop(pool));
            popped.insert(hwui_vk_rs_sem_pool_pop(pool));
            assert_eq!(popped.len(), 2);
            assert!(popped.contains(&0x1001));
            assert!(popped.contains(&0x1002));
            assert_eq!(hwui_vk_rs_sem_pool_pop(pool), 0);

            hwui_vk_rs_sem_pool_destroy(pool, None, ptr::null_mut());
        }
    }

    #[test]
    fn overflow_returns_false_and_preserves_existing() {
        let cap = 6u32;
        let pool = hwui_vk_rs_sem_pool_create(cap);
        unsafe {
            for i in 1..=(cap as u64) {
                assert!(hwui_vk_rs_sem_pool_push(pool, i * 10));
            }
            assert!(!hwui_vk_rs_sem_pool_push(pool, 9999));

            let mut seen = HashSet::new();
            for _ in 0..cap {
                let h = hwui_vk_rs_sem_pool_pop(pool);
                assert_ne!(h, 0);
                assert!(seen.insert(h), "duplicate handle popped: {h}");
            }
            assert_eq!(hwui_vk_rs_sem_pool_pop(pool), 0);
            assert_eq!(seen.len(), cap as usize);

            hwui_vk_rs_sem_pool_destroy(pool, None, ptr::null_mut());
        }
    }

    #[test]
    fn null_pool_pointer_is_safe() {
        unsafe {
            assert_eq!(hwui_vk_rs_sem_pool_pop(ptr::null_mut()), 0);
            assert!(!hwui_vk_rs_sem_pool_push(ptr::null_mut(), 42));
            hwui_vk_rs_sem_pool_destroy(ptr::null_mut(), None, ptr::null_mut());
        }
    }

    #[test]
    fn destroy_invokes_callback_for_all_remaining_handles() {
        unsafe extern "C" fn record_destroy(ctx: *mut c_void, sem_handle: u64) {
            let log = unsafe { &*(ctx as *const Mutex<Vec<u64>>) };
            log.lock().unwrap().push(sem_handle);
        }

        let pool = hwui_vk_rs_sem_pool_create(0); // default 16
        let destroyed = Mutex::new(Vec::<u64>::new());

        unsafe {
            for h in 1..=10u64 {
                assert!(hwui_vk_rs_sem_pool_push(pool, h + 100));
            }
            // Pop 3 handles so 7 remain at destroy time.
            for _ in 0..3 {
                assert_ne!(hwui_vk_rs_sem_pool_pop(pool), 0);
            }
            hwui_vk_rs_sem_pool_destroy(
                pool,
                Some(record_destroy),
                (&destroyed as *const Mutex<Vec<u64>>) as *mut c_void,
            );
        }

        let log = destroyed.lock().unwrap();
        assert_eq!(log.len(), 7);
        let unique: HashSet<u64> = log.iter().copied().collect();
        assert_eq!(unique.len(), 7);
    }

    #[test]
    fn multithreaded_stress_duplicate_free_and_conserved() {
        const TOTAL_HANDLES: usize = 24;
        const THREADS: usize = 8;
        const ITERS_PER_THREAD: usize = 10_000;

        let pool = Arc::new(HwuiVkSemPool::new(MAX_CAPACITY));
        // Track whether each handle (1..=TOTAL_HANDLES) is currently checked out.
        let checked_out: Arc<Vec<AtomicBool>> = Arc::new(
            (0..=TOTAL_HANDLES)
                .map(|_| AtomicBool::new(false))
                .collect(),
        );
        let total_ops = Arc::new(AtomicUsize::new(0));

        for h in 1..=(TOTAL_HANDLES as u64) {
            assert!(pool.push(h));
        }

        let mut workers = Vec::with_capacity(THREADS);
        for _ in 0..THREADS {
            let pool = Arc::clone(&pool);
            let checked_out = Arc::clone(&checked_out);
            let total_ops = Arc::clone(&total_ops);
            workers.push(thread::spawn(move || {
                for _ in 0..ITERS_PER_THREAD {
                    let h = pool.pop();
                    if h != 0 {
                        let idx = h as usize;
                        assert!(idx >= 1 && idx <= TOTAL_HANDLES);
                        let was_out = checked_out[idx].swap(true, Ordering::AcqRel);
                        assert!(!was_out, "duplicate checkout detected for handle {h}");

                        total_ops.fetch_add(1, Ordering::Relaxed);

                        let was_out_before_return =
                            checked_out[idx].swap(false, Ordering::AcqRel);
                        assert!(was_out_before_return);
                        assert!(pool.push(h), "pool unexpectedly full for handle {h}");
                    } else {
                        thread::yield_now();
                    }
                }
            }));
        }

        for w in workers {
            w.join().unwrap();
        }

        assert!(total_ops.load(Ordering::Relaxed) > 0);

        let mut drained = HashSet::new();
        pool.drain_with(|h| {
            assert!(drained.insert(h), "duplicate handle drained: {h}");
        });
        assert_eq!(drained.len(), TOTAL_HANDLES);
        for h in 1..=(TOTAL_HANDLES as u64) {
            assert!(drained.contains(&h), "handle {h} lost during stress test");
        }
    }
}
