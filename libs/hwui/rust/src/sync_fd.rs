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

//! Non-blocking Android sync-fence FD status check using POSIX `poll(2)`.
//!
//! Uses direct `extern "C"` FFI to `poll` and `std::io::Error::last_os_error()`
//! so that it requires zero external crate dependencies beyond `std`.

use std::os::raw::{c_int, c_short};

#[cfg(target_os = "android")]
type NfdsT = std::os::raw::c_uint;
#[cfg(not(target_os = "android"))]
type NfdsT = std::os::raw::c_ulong;

const POLLIN: c_short = 0x0001;
const POLLERR: c_short = 0x0008;
const POLLHUP: c_short = 0x0010;
const POLLNVAL: c_short = 0x0020;
const EINTR: i32 = 4;

#[repr(C)]
struct PollFd {
    fd: c_int,
    events: c_short,
    revents: c_short,
}

unsafe extern "C" {
    fn poll(fds: *mut PollFd, nfds: NfdsT, timeout: c_int) -> c_int;
}

/// Returns `true` if `fd` is a valid sync fence that is still pending
/// (unsignaled), or if `poll(2)` fails with a non-`EINTR` error (fail-safe so
/// synchronization is never skipped).
///
/// Returns `false` if `fd < 0`, if the fence has signaled (`POLLIN`), or if
/// `poll(2)` reports an error/hangup/invalid FD (`POLLERR | POLLNVAL | POLLHUP`).
#[unsafe(no_mangle)]
pub extern "C" fn hwui_vk_rs_sync_fd_is_pending(fd: c_int) -> bool {
    if fd < 0 {
        return false;
    }

    let mut pfd = PollFd {
        fd,
        events: POLLIN,
        revents: 0,
    };

    loop {
        // SAFETY: `&mut pfd` points to a valid initialized `PollFd` with count 1.
        let ret = unsafe { poll(&mut pfd as *mut PollFd, 1, 0) };
        if ret == 0 {
            return true;
        }
        if ret > 0 {
            if (pfd.revents & POLLIN) != 0 {
                return false;
            }
            if (pfd.revents & (POLLERR | POLLNVAL | POLLHUP)) != 0 {
                return false;
            }
            return true;
        }
        if std::io::Error::last_os_error().raw_os_error() == Some(EINTR) {
            pfd.revents = 0;
            continue;
        }
        return true;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::c_void;

    unsafe extern "C" {
        fn pipe(fds: *mut c_int) -> c_int;
        fn write(fd: c_int, buf: *const c_void, count: usize) -> isize;
        fn close(fd: c_int) -> c_int;
    }

    fn make_pipe() -> (c_int, c_int) {
        let mut fds = [-1 as c_int; 2];
        let rc = unsafe { pipe(fds.as_mut_ptr()) };
        assert_eq!(rc, 0, "pipe() failed");
        (fds[0], fds[1])
    }

    #[test]
    fn negative_fd_is_not_pending() {
        assert!(!hwui_vk_rs_sync_fd_is_pending(-1));
        assert!(!hwui_vk_rs_sync_fd_is_pending(-42));
        assert!(!hwui_vk_rs_sync_fd_is_pending(c_int::MIN));
    }

    #[test]
    fn pipe_empty_is_pending_then_signaled_after_write() {
        let (rfd, wfd) = make_pipe();

        // No data written yet: poll(timeout=0) returns 0 -> pending.
        assert!(hwui_vk_rs_sync_fd_is_pending(rfd));

        // Write a byte so POLLIN becomes set -> signaled (not pending).
        let byte: u8 = 1;
        let written = unsafe { write(wfd, (&byte as *const u8) as *const c_void, 1) };
        assert_eq!(written, 1);
        assert!(!hwui_vk_rs_sync_fd_is_pending(rfd));

        unsafe {
            close(rfd);
            close(wfd);
        }
    }

    #[test]
    fn pipe_with_closed_writer_is_not_pending() {
        let (rfd, wfd) = make_pipe();
        unsafe {
            close(wfd);
        }
        // Writer closed -> POLLHUP set -> not pending.
        assert!(!hwui_vk_rs_sync_fd_is_pending(rfd));
        unsafe {
            close(rfd);
        }
    }

    #[test]
    fn closed_fd_reports_not_pending() {
        let (rfd, wfd) = make_pipe();
        unsafe {
            close(rfd);
            close(wfd);
        }
        // Closed fd -> POLLNVAL set -> not pending.
        assert!(!hwui_vk_rs_sync_fd_is_pending(rfd));
    }
}
