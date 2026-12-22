// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Low-level Bionic, Android NDK, libz, liblog, OpenSL ES, LiveBoot, and
//! SurfaceComposerClient shim FFI bindings. Zero external Rust crates.

#![allow(non_camel_case_types, non_upper_case_globals, dead_code)]

use std::ffi::{c_char, c_int, c_long, c_uint, c_ulong, c_void, CString};
use std::ptr;

pub const PRIO_PROCESS: c_int = 0;
pub const ANDROID_PRIORITY_DISPLAY: c_int = -4;

pub const CLOCK_REALTIME: c_int = 0;
pub const CLOCK_MONOTONIC: c_int = 1;
pub const CLOCK_BOOTTIME: c_int = 7;
pub const TIMER_ABSTIME: c_int = 1;

pub const PROT_READ: c_int = 0x1;
pub const MAP_SHARED: c_int = 0x01;
pub const MAP_FAILED: *mut c_void = !0usize as *mut c_void;

pub const O_RDONLY: c_int = 0;
pub const O_NONBLOCK: c_int = 0x800;
pub const O_CLOEXEC: c_int = 0x80000;
pub const SEEK_SET: c_int = 0;

pub const EINTR: c_int = 4;
pub const EAGAIN: c_int = 11;
pub const EPIPE: c_int = 32;

pub const POLLIN: i16 = 0x0001;
pub const IN_ATTRIB: u32 = 0x0000_0004;
pub const IN_CLOSE_WRITE: u32 = 0x0000_0008;
pub const IN_MOVED_TO: u32 = 0x0000_0080;
pub const IN_CREATE: u32 = 0x0000_0100;

pub const PROP_VALUE_MAX: usize = 92;

pub const ANDROID_LOG_VERBOSE: c_int = 2;
pub const ANDROID_LOG_DEBUG: c_int = 3;
pub const ANDROID_LOG_INFO: c_int = 4;
pub const ANDROID_LOG_WARN: c_int = 5;
pub const ANDROID_LOG_ERROR: c_int = 6;
pub const ANDROID_LOG_FATAL: c_int = 7;

// AImageDecoder / AndroidBitmapFormat constants
pub const ANDROID_BITMAP_FORMAT_RGBA_8888: i32 = 1;
pub const ANDROID_BITMAP_FORMAT_RGB_565: i32 = 4;
pub const ANDROID_BITMAP_FORMAT_RGBA_4444: i32 = 7;
pub const ANDROID_BITMAP_FORMAT_A_8: i32 = 8;
pub const ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE: i32 = 1;
pub const ANDROID_IMAGE_DECODER_SUCCESS: c_int = 0;

// liblog logger constants
pub const ANDROID_LOG_NONBLOCK: c_int = O_NONBLOCK;
pub const LOG_ID_MAIN: c_uint = 0;
pub const LOG_ID_SYSTEM: c_uint = 3;
pub const LOG_ID_CRASH: c_uint = 4;

// zlib constants
pub const Z_OK: c_int = 0;
pub const Z_STREAM_END: c_int = 1;
pub const Z_NO_FLUSH: c_int = 0;
pub const Z_FINISH: c_int = 4;

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct Timespec {
    pub tv_sec: c_long,
    pub tv_nsec: c_long,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct PollFd {
    pub fd: c_int,
    pub events: i16,
    pub revents: i16,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct Tm {
    pub tm_sec: c_int,
    pub tm_min: c_int,
    pub tm_hour: c_int,
    pub tm_mday: c_int,
    pub tm_mon: c_int,
    pub tm_year: c_int,
    pub tm_wday: c_int,
    pub tm_yday: c_int,
    pub tm_isdst: c_int,
    pub tm_gmtoff: c_long,
    pub tm_zone: *const c_char,
}

#[repr(C)]
pub struct InotifyEvent {
    pub wd: c_int,
    pub mask: u32,
    pub cookie: u32,
    pub len: u32,
}

#[repr(C)]
pub struct ZStream {
    pub next_in: *const u8,
    pub avail_in: c_uint,
    pub total_in: c_ulong,
    pub next_out: *mut u8,
    pub avail_out: c_uint,
    pub total_out: c_ulong,
    pub msg: *const c_char,
    pub state: *mut c_void,
    pub zalloc: *mut c_void,
    pub zfree: *mut c_void,
    pub opaque: *mut c_void,
    pub data_type: c_int,
    pub adler: c_ulong,
    pub reserved: c_ulong,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct BootAnimDisplayC {
    pub native_window: *mut c_void,
    pub width: i32,
    pub height: i32,
    pub display_id: u64,
}

pub enum BootAnimSurfaceHandle {}
pub enum AImageDecoder {}
pub enum AImageDecoderHeaderInfo {}
pub enum LoggerList {}
pub enum Logger {}

/// Matches `struct logger_entry` + `union log_msg` (5120 bytes) in `<log/log_read.h>`.
#[repr(C, align(4))]
pub struct LogMsg {
    pub buf: [u8; 5120],
}

impl LogMsg {
    pub fn zeroed() -> Self {
        Self { buf: [0u8; 5120] }
    }

    /// Parses `logger_entry` fields (`len: u16`, `hdr_size: u16`, `pid: i32`) and returns
    /// `(pid, payload_slice)` safely.
    pub fn payload(&self) -> Option<(i32, &[u8])> {
        let len = u16::from_le_bytes([self.buf[0], self.buf[1]]) as usize;
        let hdr_size = u16::from_le_bytes([self.buf[2], self.buf[3]]) as usize;
        let pid = i32::from_le_bytes([self.buf[4], self.buf[5], self.buf[6], self.buf[7]]);
        let hdr = if hdr_size == 0 { 20 } else { hdr_size };
        if len < 2 || hdr + len > self.buf.len() {
            return None;
        }
        Some((pid, &self.buf[hdr..hdr + len]))
    }
}

extern "C" {
    // Bionic libc
    pub fn setpriority(which: c_int, who: c_uint, prio: c_int) -> c_int;
    pub fn clock_gettime(clk_id: c_int, tp: *mut Timespec) -> c_int;
    pub fn clock_nanosleep(
        clk_id: c_int,
        flags: c_int,
        req: *const Timespec,
        rem: *mut Timespec,
    ) -> c_int;
    pub fn usleep(usec: c_uint) -> c_int;
    pub fn localtime_r(timep: *const c_long, result: *mut Tm) -> *mut Tm;
    pub fn open(pathname: *const c_char, flags: c_int, ...) -> c_int;
    pub fn read(fd: c_int, buf: *mut c_void, count: usize) -> isize;
    pub fn lseek(fd: c_int, offset: c_long, whence: c_int) -> c_long;
    pub fn close(fd: c_int) -> c_int;
    pub fn mmap(
        addr: *mut c_void,
        length: usize,
        prot: c_int,
        flags: c_int,
        fd: c_int,
        offset: c_long,
    ) -> *mut c_void;
    pub fn munmap(addr: *mut c_void, length: usize) -> c_int;
    pub fn poll(fds: *mut PollFd, nfds: c_ulong, timeout: c_int) -> c_int;
    pub fn inotify_init() -> c_int;
    pub fn inotify_add_watch(fd: c_int, pathname: *const c_char, mask: u32) -> c_int;
    pub fn inotify_rm_watch(fd: c_int, wd: c_int) -> c_int;
    pub fn __errno() -> *mut c_int;

    // Bionic system properties
    pub fn __system_property_get(name: *const c_char, value: *mut c_char) -> c_int;
    pub fn __system_property_set(key: *const c_char, value: *const c_char) -> c_int;

    // liblog
    pub fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    pub fn android_logger_list_alloc(mode: c_int, tail: c_uint, pid: c_int) -> *mut LoggerList;
    pub fn android_logger_open(list: *mut LoggerList, id: c_uint) -> *mut Logger;
    pub fn android_logger_list_read(list: *mut LoggerList, msg: *mut LogMsg) -> c_int;
    pub fn android_logger_list_free(list: *mut LoggerList);

    // libz (raw deflate for compressed ZIP entries)
    pub fn inflateInit2_(
        strm: *mut ZStream,
        window_bits: c_int,
        version: *const c_char,
        stream_size: c_int,
    ) -> c_int;
    pub fn inflate(strm: *mut ZStream, flush: c_int) -> c_int;
    pub fn inflateEnd(strm: *mut ZStream) -> c_int;

    // libjnigraphics_preapex (AImageDecoder NDK C ABI)
    pub fn AImageDecoder_createFromBuffer(
        buffer: *const c_void,
        length: usize,
        out_decoder: *mut *mut AImageDecoder,
    ) -> c_int;
    pub fn AImageDecoder_getHeaderInfo(
        decoder: *const AImageDecoder,
    ) -> *const AImageDecoderHeaderInfo;
    pub fn AImageDecoderHeaderInfo_getWidth(info: *const AImageDecoderHeaderInfo) -> i32;
    pub fn AImageDecoderHeaderInfo_getHeight(info: *const AImageDecoderHeaderInfo) -> i32;
    pub fn AImageDecoderHeaderInfo_getAndroidBitmapFormat(
        info: *const AImageDecoderHeaderInfo,
    ) -> i32;
    pub fn AImageDecoderHeaderInfo_getAlphaFlags(info: *const AImageDecoderHeaderInfo) -> i32;
    pub fn AImageDecoder_setAndroidBitmapFormat(decoder: *mut AImageDecoder, format: i32) -> c_int;
    pub fn AImageDecoder_setUnpremultipliedRequired(
        decoder: *mut AImageDecoder,
        required: bool,
    ) -> c_int;
    pub fn AImageDecoder_getMinimumStride(decoder: *mut AImageDecoder) -> usize;
    pub fn AImageDecoder_decodeImage(
        decoder: *mut AImageDecoder,
        pixels: *mut c_void,
        stride: usize,
        size: usize,
    ) -> c_int;
    pub fn AImageDecoder_delete(decoder: *mut AImageDecoder);

    // libyasvara_liveboot_rs
    pub fn yas_liveboot_state_size() -> usize;
    pub fn yas_liveboot_init(state_buf: *mut u8, state_len: usize, color_coded: bool);
    pub fn yas_liveboot_push_line(
        state_buf: *mut u8,
        state_len: usize,
        line: *const u8,
        line_len: usize,
        is_kernel: bool,
    );
    pub fn yas_liveboot_render_rgba(
        state_buf: *const u8,
        state_len: usize,
        rgba_out: *mut u8,
        width: u32,
        height: u32,
        scale: u32,
    );

    // surface_shim.cpp
    pub fn bootanim_binder_init_and_wait_sf();
    pub fn bootanim_check_audio_service() -> i32;
    pub fn bootanim_surface_open(
        max_w: i32,
        max_h: i32,
        multidisplay: i32,
        out_displays: *mut BootAnimDisplayC,
        max_displays: usize,
        out_count: *mut usize,
    ) -> *mut BootAnimSurfaceHandle;
    pub fn bootanim_surface_poll_hotplug(
        handle: *mut BootAnimSurfaceHandle,
        out_new_w: *mut i32,
        out_new_h: *mut i32,
    ) -> i32;
    pub fn bootanim_surface_resize(
        handle: *mut BootAnimSurfaceHandle,
        idx: usize,
        w: i32,
        h: i32,
    );
    pub fn bootanim_surface_set_crop(
        handle: *mut BootAnimSurfaceHandle,
        idx: usize,
        top: i32,
        width: i32,
        height: i32,
    );
    pub fn bootanim_surface_commit_inset(
        handle: *mut BootAnimSurfaceHandle,
        idx: usize,
        inset: i32,
        width: i32,
        height: i32,
    );
    pub fn bootanim_surface_close(handle: *mut BootAnimSurfaceHandle);
}

#[inline]
pub fn errno() -> c_int {
    unsafe { *__errno() }
}

pub fn log_write(prio: c_int, msg: &str) {
    let tag = b"BootAnimation\0";
    if let Ok(cmsg) = CString::new(msg) {
        unsafe {
            __android_log_write(prio, tag.as_ptr() as *const c_char, cmsg.as_ptr());
        }
    }
}

#[macro_export]
macro_rules! alogd {
    ($($arg:tt)*) => {
        $crate::sys::log_write($crate::sys::ANDROID_LOG_DEBUG, &format!($($arg)*))
    };
}

#[macro_export]
macro_rules! alogi {
    ($($arg:tt)*) => {
        $crate::sys::log_write($crate::sys::ANDROID_LOG_INFO, &format!($($arg)*))
    };
}

#[macro_export]
macro_rules! alogw {
    ($($arg:tt)*) => {
        $crate::sys::log_write($crate::sys::ANDROID_LOG_WARN, &format!($($arg)*))
    };
}

#[macro_export]
macro_rules! aloge {
    ($($arg:tt)*) => {
        $crate::sys::log_write($crate::sys::ANDROID_LOG_ERROR, &format!($($arg)*))
    };
}

pub fn get_prop(name: &str) -> String {
    let Ok(cname) = CString::new(name) else {
        return String::new();
    };
    let mut buf = [0u8; PROP_VALUE_MAX];
    let len = unsafe { __system_property_get(cname.as_ptr(), buf.as_mut_ptr() as *mut c_char) };
    if len <= 0 {
        return String::new();
    }
    let n = (len as usize).min(PROP_VALUE_MAX - 1);
    String::from_utf8_lossy(&buf[..n]).into_owned()
}

pub fn get_prop_int(name: &str, default: i32) -> i32 {
    let v = get_prop(name);
    if v.is_empty() {
        return default;
    }
    v.trim().parse::<i32>().unwrap_or(default)
}

pub fn get_prop_bool(name: &str, default: bool) -> bool {
    let v = get_prop(name);
    match v.trim() {
        "1" | "y" | "yes" | "on" | "true" => true,
        "0" | "n" | "no" | "off" | "false" => false,
        _ => default,
    }
}

pub fn set_prop(name: &str, value: &str) {
    if let (Ok(k), Ok(v)) = (CString::new(name), CString::new(value)) {
        unsafe {
            __system_property_set(k.as_ptr(), v.as_ptr());
        }
    }
}

pub fn monotonic_ns() -> i64 {
    let mut ts = Timespec::default();
    unsafe {
        clock_gettime(CLOCK_MONOTONIC, &mut ts);
    }
    (ts.tv_sec as i64) * 1_000_000_000 + (ts.tv_nsec as i64)
}

pub fn elapsed_realtime_ms() -> i64 {
    let mut ts = Timespec::default();
    unsafe {
        clock_gettime(CLOCK_BOOTTIME, &mut ts);
    }
    (ts.tv_sec as i64) * 1_000 + (ts.tv_nsec as i64) / 1_000_000
}

pub fn realtime_ms() -> i64 {
    let mut ts = Timespec::default();
    unsafe {
        clock_gettime(CLOCK_REALTIME, &mut ts);
    }
    (ts.tv_sec as i64) * 1_000 + (ts.tv_nsec as i64) / 1_000_000
}

pub fn sleep_until_monotonic_ns(target_ns: i64) {
    if target_ns <= 0 {
        return;
    }
    let spec = Timespec {
        tv_sec: (target_ns / 1_000_000_000) as c_long,
        tv_nsec: (target_ns % 1_000_000_000) as c_long,
    };
    loop {
        let err = unsafe { clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &spec, ptr::null_mut()) };
        if err != EINTR {
            break;
        }
    }
}

pub fn sleep_us(us: u32) {
    unsafe {
        usleep(us);
    }
}

pub struct DecodedImage {
    pub pixels: Vec<u8>,
    pub width: i32,
    pub height: i32,
    pub format: i32,
    pub stride: usize,
}

/// Decodes a PNG/JPEG/WebP buffer using Android's `AImageDecoder` C ABI (`libjnigraphics_preapex`).
pub fn decode_image(
    encoded: &[u8],
    premultiply_alpha: bool,
    decode_opaque_565: bool,
) -> Option<DecodedImage> {
    if encoded.is_empty() {
        return None;
    }
    let mut decoder: *mut AImageDecoder = ptr::null_mut();
    let res = unsafe {
        AImageDecoder_createFromBuffer(
            encoded.as_ptr() as *const c_void,
            encoded.len(),
            &mut decoder,
        )
    };
    if res != ANDROID_IMAGE_DECODER_SUCCESS || decoder.is_null() {
        return None;
    }

    let info = unsafe { AImageDecoder_getHeaderInfo(decoder) };
    let width = unsafe { AImageDecoderHeaderInfo_getWidth(info) };
    let height = unsafe { AImageDecoderHeaderInfo_getHeight(info) };
    let mut format = unsafe { AImageDecoderHeaderInfo_getAndroidBitmapFormat(info) };
    let alpha = unsafe { AImageDecoderHeaderInfo_getAlphaFlags(info) };

    if decode_opaque_565 && alpha == ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE {
        unsafe {
            AImageDecoder_setAndroidBitmapFormat(decoder, ANDROID_BITMAP_FORMAT_RGB_565);
        }
        format = ANDROID_BITMAP_FORMAT_RGB_565;
    }
    if !premultiply_alpha {
        unsafe {
            AImageDecoder_setUnpremultipliedRequired(decoder, true);
        }
    }

    let stride = unsafe { AImageDecoder_getMinimumStride(decoder) };
    if width <= 0 || height <= 0 || stride == 0 {
        unsafe { AImageDecoder_delete(decoder) };
        return None;
    }
    let size = stride.checked_mul(height as usize)?;
    let mut pixels = vec![0u8; size];
    let decode_res = unsafe {
        AImageDecoder_decodeImage(decoder, pixels.as_mut_ptr() as *mut c_void, stride, size)
    };
    unsafe { AImageDecoder_delete(decoder) };

    if decode_res != ANDROID_IMAGE_DECODER_SUCCESS {
        return None;
    }
    Some(DecodedImage {
        pixels,
        width,
        height,
        format,
        stride,
    })
}

/// Inflates a raw DEFLATE stream (ZIP method 8) using `libz.so`.
pub fn inflate_raw(compressed: &[u8], expected_size: usize) -> Option<Vec<u8>> {
    let mut strm = ZStream {
        next_in: compressed.as_ptr(),
        avail_in: compressed.len() as c_uint,
        total_in: 0,
        next_out: ptr::null_mut(),
        avail_out: 0,
        total_out: 0,
        msg: ptr::null(),
        state: ptr::null_mut(),
        zalloc: ptr::null_mut(),
        zfree: ptr::null_mut(),
        opaque: ptr::null_mut(),
        data_type: 0,
        adler: 0,
        reserved: 0,
    };
    let ver = b"1.2.11\0";
    let init = unsafe {
        inflateInit2_(
            &mut strm,
            -15, // raw deflate
            ver.as_ptr() as *const c_char,
            std::mem::size_of::<ZStream>() as c_int,
        )
    };
    if init != Z_OK {
        return None;
    }

    let mut out = vec![0u8; expected_size.max(64)];
    loop {
        let produced = strm.total_out as usize;
        if produced == out.len() {
            out.resize(out.len().saturating_mul(2).max(256), 0);
        }
        strm.next_out = unsafe { out.as_mut_ptr().add(produced) };
        strm.avail_out = (out.len() - produced) as c_uint;
        let ret = unsafe { inflate(&mut strm, Z_NO_FLUSH) };
        if ret == Z_STREAM_END {
            let final_len = strm.total_out as usize;
            unsafe { inflateEnd(&mut strm) };
            out.truncate(final_len);
            return Some(out);
        }
        if ret != Z_OK {
            unsafe { inflateEnd(&mut strm) };
            return None;
        }
    }
}

/// OpenSL ES minimal FFI for `audio.wav` boot sound playback.
pub mod opensles {
    use super::*;

    pub type SLresult = u32;
    pub type SLuint32 = u32;
    pub type SLint32 = i32;
    pub type SLboolean = u32;
    pub type SLInterfaceID = *const c_void;
    pub type SLObjectItf = *const *const SLObjectItfVtbl;
    pub type SLEngineItf = *const *const SLEngineItfVtbl;
    pub type SLPlayItf = *const *const SLPlayItfVtbl;
    pub type SLAndroidSimpleBufferQueueItf = *const *const SLAndroidSimpleBufferQueueItfVtbl;
    pub type SLAndroidConfigurationItf = *const *const SLAndroidConfigurationItfVtbl;

    pub const SL_RESULT_SUCCESS: SLresult = 0;
    pub const SL_BOOLEAN_FALSE: SLboolean = 0;
    pub const SL_BOOLEAN_TRUE: SLboolean = 1;
    pub const SL_PLAYSTATE_STOPPED: SLuint32 = 1;
    pub const SL_PLAYSTATE_PLAYING: SLuint32 = 3;
    pub const SL_DATALOCATOR_OUTPUTMIX: SLuint32 = 0x0000_0004;
    pub const SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE: SLuint32 = 0x8000_07BD;
    pub const SL_DATAFORMAT_PCM: SLuint32 = 0x0000_0002;
    pub const SL_BYTEORDER_LITTLEENDIAN: SLuint32 = 0x0000_0002;
    pub const SL_SPEAKER_FRONT_LEFT: SLuint32 = 0x0000_0001;
    pub const SL_SPEAKER_FRONT_RIGHT: SLuint32 = 0x0000_0002;
    pub const SL_SPEAKER_FRONT_CENTER: SLuint32 = 0x0000_0004;
    pub const SL_ANDROID_STREAM_SYSTEM: SLint32 = 1;
    pub const SL_ANDROID_PERFORMANCE_NONE: SLuint32 = 0;

    #[repr(C)]
    pub struct SLDataLocator_AndroidSimpleBufferQueue {
        pub locator_type: SLuint32,
        pub num_buffers: SLuint32,
    }

    #[repr(C)]
    pub struct SLDataLocator_OutputMix {
        pub locator_type: SLuint32,
        pub output_mix: SLObjectItf,
    }

    #[repr(C)]
    pub struct SLDataFormat_PCM {
        pub format_type: SLuint32,
        pub num_channels: SLuint32,
        pub samples_per_sec: SLuint32,
        pub bits_per_sample: SLuint32,
        pub container_size: SLuint32,
        pub channel_mask: SLuint32,
        pub endianness: SLuint32,
    }

    #[repr(C)]
    pub struct SLDataSource {
        pub p_locator: *mut c_void,
        pub p_format: *mut c_void,
    }

    #[repr(C)]
    pub struct SLDataSink {
        pub p_locator: *mut c_void,
        pub p_format: *mut c_void,
    }

    #[repr(C)]
    pub struct SLObjectItfVtbl {
        pub realize: unsafe extern "C" fn(SLObjectItf, SLboolean) -> SLresult,
        pub resume: *const c_void,
        pub get_state: *const c_void,
        pub get_interface:
            unsafe extern "C" fn(SLObjectItf, SLInterfaceID, *mut c_void) -> SLresult,
        pub register_callback: *const c_void,
        pub abort_async_operation: *const c_void,
        pub destroy: unsafe extern "C" fn(SLObjectItf),
        pub set_priority: *const c_void,
        pub get_priority: *const c_void,
        pub set_sync_to_realize: *const c_void,
    }

    #[repr(C)]
    pub struct SLEngineItfVtbl {
        pub create_led_device: *const c_void,
        pub create_vibra_device: *const c_void,
        pub create_audio_player: unsafe extern "C" fn(
            SLEngineItf,
            *mut SLObjectItf,
            *const SLDataSource,
            *const SLDataSink,
            SLuint32,
            *const SLInterfaceID,
            *const SLboolean,
        ) -> SLresult,
        pub create_audio_recorder: *const c_void,
        pub create_midi_player: *const c_void,
        pub create_listener: *const c_void,
        pub create_3d_group: *const c_void,
        pub create_output_mix: unsafe extern "C" fn(
            SLEngineItf,
            *mut SLObjectItf,
            SLuint32,
            *const SLInterfaceID,
            *const SLboolean,
        ) -> SLresult,
    }

    #[repr(C)]
    pub struct SLPlayItfVtbl {
        pub set_play_state: unsafe extern "C" fn(SLPlayItf, SLuint32) -> SLresult,
    }

    #[repr(C)]
    pub struct SLAndroidSimpleBufferQueueItfVtbl {
        pub enqueue: unsafe extern "C" fn(
            SLAndroidSimpleBufferQueueItf,
            *const c_void,
            SLuint32,
        ) -> SLresult,
        pub clear: unsafe extern "C" fn(SLAndroidSimpleBufferQueueItf) -> SLresult,
        pub get_state: *const c_void,
        pub register_callback: unsafe extern "C" fn(
            SLAndroidSimpleBufferQueueItf,
            unsafe extern "C" fn(SLAndroidSimpleBufferQueueItf, *mut c_void),
            *mut c_void,
        ) -> SLresult,
    }

    #[repr(C)]
    pub struct SLAndroidConfigurationItfVtbl {
        pub set_configuration: unsafe extern "C" fn(
            SLAndroidConfigurationItf,
            *const c_char,
            *const c_void,
            SLuint32,
        ) -> SLresult,
    }

    extern "C" {
        pub static SL_IID_ENGINE: SLInterfaceID;
        pub static SL_IID_PLAY: SLInterfaceID;
        pub static SL_IID_BUFFERQUEUE: SLInterfaceID;
        pub static SL_IID_VOLUME: SLInterfaceID;
        pub static SL_IID_ANDROIDCONFIGURATION: SLInterfaceID;

        pub fn slCreateEngine(
            p_engine: *mut SLObjectItf,
            num_options: SLuint32,
            p_engine_options: *const c_void,
            num_interfaces: SLuint32,
            p_interface_ids: *const SLInterfaceID,
            p_interface_required: *const SLboolean,
        ) -> SLresult;
    }
}
