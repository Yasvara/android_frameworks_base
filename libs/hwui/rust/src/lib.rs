//! Rust helpers for HWUI Vulkan pipeline cache persistence, semaphore pooling,
//! and non-blocking sync-fence FD polling.

/// CRC32C-verified asynchronous Vulkan pipeline cache persistence.
pub mod pipeline_cache;
/// Lock-free fixed-capacity Vulkan semaphore handle pool.
pub mod sem_pool;
/// Non-blocking Android sync-fence FD polling helper.
pub mod sync_fd;
