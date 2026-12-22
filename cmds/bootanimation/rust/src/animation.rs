// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Core Android 17 + Yasvara bootanimation state machine, multi-threaded frame
//! decode pool, Yasvara LiveBoot console renderer, clock inotify watcher,
//! OpenSL ES WAV player, and fallback Android logo animation.

use std::collections::{HashSet, VecDeque};
use std::ffi::{c_char, c_int, c_void, CString};
use std::fs;
use std::path::Path;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};

use crate::desc_parser::{
    self, AnimationDesc, PartDesc, DYNAMIC_COLOR_COUNT, TEXT_CENTER_VALUE,
};
use crate::egl_gl::{self, EglRenderer, Font, GLuint, Texture};
use crate::sys::{
    self, BootAnimDisplayC, BootAnimSurfaceHandle, DecodedImage, LogMsg,
};
use crate::zip_reader::{ZipArchive, ZipEntry, METHOD_STORED};
use crate::{alogd, aloge, alogi, alogw};

const OEM_BOOTANIMATION_FILE: &str = "/oem/media/bootanimation.zip";
const PRODUCT_BOOTANIMATION_DIR: &str = "/product/media/";
const PRODUCT_BOOTANIMATION_DARK_FILE: &str = "bootanimation-dark.zip";
const PRODUCT_BOOTANIMATION_FILE: &str = "bootanimation.zip";
const SYSTEM_BOOTANIMATION_FILE: &str = "/system/media/bootanimation.zip";
const APEX_BOOTANIMATION_FILE: &str = "/apex/com.android.bootanimation/etc/bootanimation.zip";
const YASVARA_THEME_BOOTANIMATION_FILE: &str = "/data/system/yasvara_theme/bootanimation.zip";
const FRAMEWORK_RES_APK: &str = "/system/framework/framework-res.apk";

const OEM_SHUTDOWNANIMATION_FILE: &str = "/oem/media/shutdownanimation.zip";
const PRODUCT_SHUTDOWNANIMATION_FILE: &str = "/product/media/shutdownanimation.zip";
const SYSTEM_SHUTDOWNANIMATION_FILE: &str = "/system/media/shutdownanimation.zip";

const PRODUCT_USERSPACE_REBOOT_FILE: &str = "/product/media/userspace-reboot.zip";
const OEM_USERSPACE_REBOOT_FILE: &str = "/oem/media/userspace-reboot.zip";
const SYSTEM_USERSPACE_REBOOT_FILE: &str = "/system/media/userspace-reboot.zip";

const LIVEBOOT_METADATA_CFG: &str = "/metadata/yasvara_boot/liveboot";
const LIVE_ALERT_METADATA_FILE: &str = "/metadata/yasvara/boot_fail/live_alert.txt";
const BOOTANIM_DATA_DIR_PATH: &str = "/data/misc/bootanim";
const BOOTANIM_TIME_DIR_PATH: &str = "/data/misc/bootanim/time";
const LAST_TIME_CHANGED_FILE_PATH: &str = "/data/misc/bootanim/time/last_time_change";
const ACCURATE_TIME_FLAG_FILE_PATH: &str = "/data/misc/bootanim/time/time_is_accurate";
const TIME_FORMAT_12_HOUR_FLAG_FILE_PATH: &str = "/data/misc/bootanim/time/time_format_12_hour";

const EXIT_PROP_NAME: &str = "service.bootanim.exit";
const PROGRESS_PROP_NAME: &str = "service.bootanim.progress";
const CLOCK_ENABLED_PROP_NAME: &str = "persist.sys.bootanim.clock.enabled";
const DECODE_RGB565_PROP_NAME: &str = "persist.sys.bootanim.decode.rgb565";

const ACCURATE_TIME_EPOCH_MS: i64 = 946_684_800_000; // 2000-01-01 00:00:00 UTC
const MAX_CHECK_EXIT_INTERVAL_US: i64 = 50_000;
const MAX_FADED_FRAMES_COUNT: i32 = i32::MAX;
const MAX_DISPLAYS: usize = 8;

pub fn boot_animation_disabled() -> bool {
    if sys::get_prop_int("debug.sf.nobootanimation", 0) > 0 {
        return true;
    }
    if sys::get_prop_int("ro.boot.quiescent", 0) > 0
        && !sys::get_prop_bool("ro.bootanim.quiescent.enabled", false)
    {
        return true;
    }
    false
}

pub fn play_sounds_allowed() -> bool {
    if sys::get_prop_bool("sys.boot_completed", false) {
        return false;
    }
    if !sys::get_prop("sys.powerctl").is_empty() {
        return false;
    }
    if !sys::get_prop_bool("persist.sys.bootanim.play_sound", true) {
        return false;
    }
    let reason = sys::get_prop("ro.boot.bootreason");
    for blacklisted in &["kernel_panic", "Panic", "Watchdog"] {
        if reason.eq_ignore_ascii_case(blacklisted) {
            return false;
        }
    }
    true
}

pub fn read_liveboot_spec(shutting_down: bool) -> String {
    if shutting_down {
        return "0".to_string();
    }
    if let Ok(raw) = fs::read_to_string(LIVEBOOT_METADATA_CFG) {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    let prop = sys::get_prop("persist.yasvara.liveboot");
    if prop.is_empty() {
        "0".to_string()
    } else {
        prop
    }
}

pub fn is_liveboot_enabled_early(shutting_down: bool) -> bool {
    read_liveboot_spec(shutting_down).starts_with('1')
}

pub fn find_boot_animation_file(shutting_down: bool) -> Option<String> {
    if sys::get_prop_bool("sys.init.userspace_reboot.in_progress", false) {
        for f in &[
            PRODUCT_USERSPACE_REBOOT_FILE,
            OEM_USERSPACE_REBOOT_FILE,
            SYSTEM_USERSPACE_REBOOT_FILE,
        ] {
            if Path::new(f).exists() {
                return Some((*f).to_string());
            }
        }
        return None;
    }

    if shutting_down {
        for f in &[
            PRODUCT_SHUTDOWNANIMATION_FILE,
            OEM_SHUTDOWNANIMATION_FILE,
            SYSTEM_SHUTDOWNANIMATION_FILE,
        ] {
            if Path::new(f).exists() {
                return Some((*f).to_string());
            }
        }
        return None;
    }

    let play_dark = sys::get_prop_int("ro.boot.theme", 0) == 1;
    let product_file = sys::get_prop("ro.product.bootanim.file");
    let mut candidates = Vec::with_capacity(7);
    candidates.push(YASVARA_THEME_BOOTANIMATION_FILE.to_string());
    candidates.push(APEX_BOOTANIMATION_FILE.to_string());
    if product_file.is_empty() {
        candidates.push(format!(
            "{}{}",
            PRODUCT_BOOTANIMATION_DIR,
            if play_dark {
                PRODUCT_BOOTANIMATION_DARK_FILE
            } else {
                PRODUCT_BOOTANIMATION_FILE
            }
        ));
    } else {
        if play_dark {
            candidates.push(format!("{PRODUCT_BOOTANIMATION_DIR}dark-{product_file}"));
        }
        candidates.push(format!("{PRODUCT_BOOTANIMATION_DIR}{product_file}"));
    }
    candidates.push(OEM_BOOTANIMATION_FILE.to_string());
    candidates.push(SYSTEM_BOOTANIMATION_FILE.to_string());

    candidates.into_iter().find(|p| Path::new(p).exists())
}

// ---------------------------------------------------------------------------
// Loaded Animation structures
// ---------------------------------------------------------------------------

pub struct Frame {
    pub name: String,
    pub entry: ZipEntry,
    pub trim_x: i32,
    pub trim_y: i32,
    pub trim_w: i32,
    pub trim_h: i32,
    pub tid: GLuint,
    pub thread_idx: usize,
    pub frame_id: u64,
}

pub struct LoadedPart {
    pub desc: PartDesc,
    pub frames: Vec<Frame>,
    pub audio_data: Option<Vec<u8>>,
    pub nested_animation: Option<Box<LoadedAnimation>>,
}

pub struct LoadedAnimation {
    #[allow(dead_code)]
    pub file_name: String,
    pub zip: Arc<ZipArchive>,
    pub desc: AnimationDesc,
    pub parts: Vec<LoadedPart>,
    pub end_colors: [[f32; 3]; DYNAMIC_COLOR_COUNT],
    pub clock_font_bytes: Option<Vec<u8>>,
    pub progress_font_bytes: Option<Vec<u8>>,
    pub custom_shader: Option<String>,
}

pub fn load_animation(
    path: &str,
    visited: &mut HashSet<String>,
    unified_bootanim: bool,
    next_frame_id: &mut u64,
) -> Option<LoadedAnimation> {
    if visited.contains(path) {
        aloge!("File \"{path}\" is already loaded. Cyclic ref is not allowed");
        return None;
    }
    let Some(zip_raw) = ZipArchive::open(path) else {
        aloge!("Failed to open animation zip \"{path}\"");
        return None;
    };
    let zip = Arc::new(zip_raw);
    alogd!("{path} is loaded successfully");

    visited.insert(path.to_string());

    let desc_text = zip.read_entry_string("desc.txt")?;
    let desc = desc_parser::parse_desc(&desc_text, unified_bootanim);
    let custom_shader = zip.read_entry_string("shader.txt");

    let mut parts: Vec<LoadedPart> = Vec::with_capacity(desc.parts.len());
    let mut trim_strings: Vec<Option<String>> = vec![None; desc.parts.len()];

    for p in &desc.parts {
        let nested = if p.is_system_include {
            load_animation(SYSTEM_BOOTANIMATION_FILE, visited, unified_bootanim, next_frame_id)
                .map(Box::new)
        } else {
            None
        };
        parts.push(LoadedPart {
            desc: p.clone(),
            frames: Vec::new(),
            audio_data: None,
            nested_animation: nested,
        });
    }

    let mut clock_font_bytes = None;
    let mut progress_font_bytes = None;

    for entry in zip.entries() {
        if entry.name == "clock_font.png" {
            clock_font_bytes = zip.read_entry_data(entry);
            continue;
        }
        if entry.name == "progress_font.png" {
            progress_font_bytes = zip.read_entry_data(entry);
            continue;
        }
        let Some((parent, leaf)) = entry.name.rsplit_once('/') else {
            continue;
        };
        if leaf.is_empty() {
            continue;
        }
        for (part_idx, part) in parts.iter_mut().enumerate() {
            if part.desc.is_system_include || part.desc.path != parent {
                continue;
            }
            if leaf == "audio.wav" {
                part.audio_data = zip.read_entry_data(entry);
            } else if leaf == "trim.txt" {
                if let Some(bytes) = zip.read_entry_data(entry) {
                    trim_strings[part_idx] = Some(String::from_utf8_lossy(&bytes).into_owned());
                }
            } else if entry.method == METHOD_STORED {
                let fid = *next_frame_id;
                *next_frame_id += 1;
                part.frames.push(Frame {
                    name: leaf.to_string(),
                    entry: entry.clone(),
                    trim_x: 0,
                    trim_y: 0,
                    trim_w: desc.width,
                    trim_h: desc.height,
                    tid: 0,
                    thread_idx: 0,
                    frame_id: fid,
                });
            } else {
                aloge!("bootanimation.zip entry {} is compressed; must be stored", entry.name);
            }
        }
    }

    for (part_idx, part) in parts.iter_mut().enumerate() {
        part.frames.sort_by(|a, b| a.name.cmp(&b.name));
        if let Some(trim_txt) = &trim_strings[part_idx] {
            let rects = desc_parser::parse_trim_txt(trim_txt);
            for (frame, rect) in part.frames.iter_mut().zip(rects.into_iter()) {
                frame.trim_w = rect.width;
                frame.trim_h = rect.height;
                frame.trim_x = rect.x;
                frame.trim_y = rect.y;
            }
        }
    }

    visited.remove(path);

    Some(LoadedAnimation {
        file_name: path.to_string(),
        zip,
        end_colors: desc.start_colors,
        desc,
        parts,
        clock_font_bytes,
        progress_font_bytes,
        custom_shader,
    })
}

// ---------------------------------------------------------------------------
// Multi-threaded Image Decode Pool (bounded queue = 2 frames/worker)
// ---------------------------------------------------------------------------

struct DecodeRequest {
    frame_id: u64,
    zip: Arc<ZipArchive>,
    entry: ZipEntry,
    decode_opaque_565: bool,
}

struct WorkerShared {
    load_queue: VecDeque<DecodeRequest>,
    decoded_queue: VecDeque<(u64, Option<DecodedImage>)>,
    decoding: bool,
    exit: bool,
}

struct DecodeWorker {
    shared: Arc<(Mutex<WorkerShared>, Condvar, Condvar)>,
    handle: Option<JoinHandle<()>>,
}

impl DecodeWorker {
    fn spawn() -> Self {
        let shared = Arc::new((
            Mutex::new(WorkerShared {
                load_queue: VecDeque::new(),
                decoded_queue: VecDeque::new(),
                decoding: false,
                exit: false,
            }),
            Condvar::new(), // load_cv
            Condvar::new(), // decoded_cv
        ));
        let bg = Arc::clone(&shared);
        let handle = thread::spawn(move || {
            let (lock, load_cv, decoded_cv) = &*bg;
            loop {
                let req = {
                    let mut st = lock.lock().unwrap();
                    while !st.exit && st.load_queue.is_empty() {
                        st = load_cv.wait(st).unwrap();
                    }
                    if st.exit {
                        return;
                    }
                    st.decoding = true;
                    st.load_queue.pop_front().unwrap()
                };

                let decoded = req
                    .zip
                    .entry_stored_slice(&req.entry)
                    .and_then(|slice| sys::decode_image(slice, false, req.decode_opaque_565));

                let mut st = lock.lock().unwrap();
                while !st.exit && st.decoded_queue.len() >= 2 {
                    st = decoded_cv.wait(st).unwrap();
                }
                st.decoding = false;
                if st.exit {
                    decoded_cv.notify_all();
                    return;
                }
                st.decoded_queue.push_back((req.frame_id, decoded));
                decoded_cv.notify_all();
            }
        });
        Self {
            shared,
            handle: Some(handle),
        }
    }

    fn enqueue(&self, req: DecodeRequest) {
        let (lock, load_cv, _) = &*self.shared;
        let mut st = lock.lock().unwrap();
        st.load_queue.push_back(req);
        load_cv.notify_one();
    }

    fn take_decoded(&self, target_id: u64) -> Option<DecodedImage> {
        let (lock, _, decoded_cv) = &*self.shared;
        let mut st = lock.lock().unwrap();
        loop {
            if st.exit {
                return None;
            }
            if let Some(pos) = st.decoded_queue.iter().position(|(id, _)| *id == target_id) {
                for _ in 0..pos {
                    st.decoded_queue.pop_front();
                }
                let (_, img) = st.decoded_queue.pop_front().unwrap();
                decoded_cv.notify_all();
                return img;
            }
            // Drain stale skipped frames so worker cannot stall at len >= 2.
            if !st.decoded_queue.is_empty() {
                st.decoded_queue.clear();
                decoded_cv.notify_all();
            }
            if st.load_queue.is_empty() && !st.decoding {
                return None;
            }
            st = decoded_cv.wait(st).unwrap();
        }
    }
}

impl Drop for DecodeWorker {
    fn drop(&mut self) {
        let (lock, load_cv, decoded_cv) = &*self.shared;
        {
            let mut st = lock.lock().unwrap();
            st.exit = true;
            load_cv.notify_all();
            decoded_cv.notify_all();
        }
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

fn enqueue_animation_frames(
    workers: &[DecodeWorker],
    anim: &mut LoadedAnimation,
    decode_opaque_565: bool,
    thread_idx: &mut usize,
) {
    let n = workers.len();
    if n == 0 {
        return;
    }
    for part in &mut anim.parts {
        if let Some(nested) = &mut part.nested_animation {
            enqueue_animation_frames(workers, nested, decode_opaque_565, thread_idx);
        } else {
            for frame in &mut part.frames {
                let idx = *thread_idx % n;
                frame.thread_idx = idx;
                *thread_idx = (*thread_idx + 1) % n;
                workers[idx].enqueue(DecodeRequest {
                    frame_id: frame.frame_id,
                    zip: Arc::clone(&anim.zip),
                    entry: frame.entry.clone(),
                    decode_opaque_565,
                });
            }
        }
    }
}

// ---------------------------------------------------------------------------
// OpenSL ES WAV Audio Player (matching audioplay.cpp)
// ---------------------------------------------------------------------------

struct WavFormat {
    num_channels: u16,
    sample_rate: u32,
    bits_per_sample: u16,
}

fn parse_wav<'a>(buf: &'a [u8]) -> Option<(WavFormat, &'a [u8])> {
    if buf.len() < 12 || &buf[0..4] != b"RIFF" || &buf[8..12] != b"WAVE" {
        return None;
    }
    let mut off = 12usize;
    let mut fmt: Option<WavFormat> = None;
    while off + 8 <= buf.len() {
        let id = &buf[off..off + 4];
        let sz = u32::from_le_bytes([buf[off + 4], buf[off + 5], buf[off + 6], buf[off + 7]])
            as usize;
        off += 8;
        if off + sz > buf.len() {
            break;
        }
        if id == b"fmt " && sz >= 16 {
            let num_channels = u16::from_le_bytes([buf[off + 2], buf[off + 3]]);
            let sample_rate =
                u32::from_le_bytes([buf[off + 4], buf[off + 5], buf[off + 6], buf[off + 7]]);
            let bits_per_sample = u16::from_le_bytes([buf[off + 14], buf[off + 15]]);
            fmt = Some(WavFormat {
                num_channels,
                sample_rate,
                bits_per_sample,
            });
        } else if id == b"data" {
            let f = fmt?;
            return Some((f, &buf[off..off + sz]));
        }
        off += sz;
    }
    None
}

struct AudioEngineState {
    engine_obj: sys::opensles::SLObjectItf,
    output_mix_obj: sys::opensles::SLObjectItf,
    player_obj: sys::opensles::SLObjectItf,
    player_play: sys::opensles::SLPlayItf,
    player_bq: sys::opensles::SLAndroidSimpleBufferQueueItf,
    active_pcm: Vec<u8>,
}

// SAFETY: Access to OpenSL ES pointers is serialized by `Mutex<AudioEngineState>`.
unsafe impl Send for AudioEngineState {}

unsafe extern "C" fn bq_player_callback(
    _bq: sys::opensles::SLAndroidSimpleBufferQueueItf,
    _ctx: *mut c_void,
) {
    // Buffer finished playing; playback naturally stops when queue drains.
}

impl AudioEngineState {
    fn empty() -> Self {
        Self {
            engine_obj: ptr::null(),
            output_mix_obj: ptr::null(),
            player_obj: ptr::null(),
            player_play: ptr::null(),
            player_bq: ptr::null(),
            active_pcm: Vec::new(),
        }
    }

    fn create(&mut self, example_wav: &[u8]) -> bool {
        use sys::opensles::*;
        let Some((fmt, _)) = parse_wav(example_wav) else {
            return false;
        };
        unsafe {
            let mut engine_obj: SLObjectItf = ptr::null();
            if slCreateEngine(&mut engine_obj, 0, ptr::null(), 0, ptr::null(), ptr::null())
                != SL_RESULT_SUCCESS
            {
                return false;
            }
            if ((**engine_obj).realize)(engine_obj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS {
                return false;
            }
            let mut engine_itf: SLEngineItf = ptr::null();
            if ((**engine_obj).get_interface)(
                engine_obj,
                SL_IID_ENGINE,
                &mut engine_itf as *mut _ as *mut c_void,
            ) != SL_RESULT_SUCCESS
            {
                return false;
            }
            let mut mix_obj: SLObjectItf = ptr::null();
            if ((**engine_itf).create_output_mix)(
                engine_itf,
                &mut mix_obj,
                0,
                ptr::null(),
                ptr::null(),
            ) != SL_RESULT_SUCCESS
            {
                return false;
            }
            if ((**mix_obj).realize)(mix_obj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS {
                return false;
            }

            let mut loc_bufq = SLDataLocator_AndroidSimpleBufferQueue {
                locator_type: SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE,
                num_buffers: 1,
            };
            let channel_mask = match fmt.num_channels {
                1 => SL_SPEAKER_FRONT_CENTER,
                2 => SL_SPEAKER_FRONT_LEFT | SL_SPEAKER_FRONT_RIGHT,
                _ => 0,
            };
            let mut format_pcm = SLDataFormat_PCM {
                format_type: SL_DATAFORMAT_PCM,
                num_channels: fmt.num_channels as u32,
                samples_per_sec: fmt.sample_rate * 1000,
                bits_per_sample: fmt.bits_per_sample as u32,
                container_size: 16,
                channel_mask,
                endianness: SL_BYTEORDER_LITTLEENDIAN,
            };
            let audio_src = SLDataSource {
                p_locator: &mut loc_bufq as *mut _ as *mut c_void,
                p_format: &mut format_pcm as *mut _ as *mut c_void,
            };
            let mut loc_mix = SLDataLocator_OutputMix {
                locator_type: SL_DATALOCATOR_OUTPUTMIX,
                output_mix: mix_obj,
            };
            let audio_snk = SLDataSink {
                p_locator: &mut loc_mix as *mut _ as *mut c_void,
                p_format: ptr::null_mut(),
            };
            let ids = [SL_IID_BUFFERQUEUE, SL_IID_VOLUME, SL_IID_ANDROIDCONFIGURATION];
            let req = [SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE];
            let mut player_obj: SLObjectItf = ptr::null();
            if ((**engine_itf).create_audio_player)(
                engine_itf,
                &mut player_obj,
                &audio_src,
                &audio_snk,
                3,
                ids.as_ptr(),
                req.as_ptr(),
            ) != SL_RESULT_SUCCESS
            {
                return false;
            }

            let mut cfg_itf: SLAndroidConfigurationItf = ptr::null();
            if ((**player_obj).get_interface)(
                player_obj,
                SL_IID_ANDROIDCONFIGURATION,
                &mut cfg_itf as *mut _ as *mut c_void,
            ) == SL_RESULT_SUCCESS
            {
                let stream_type: SLint32 = SL_ANDROID_STREAM_SYSTEM;
                let _ = ((**cfg_itf).set_configuration)(
                    cfg_itf,
                    b"androidPlaybackStreamType\0".as_ptr() as *const c_char,
                    &stream_type as *const _ as *const c_void,
                    std::mem::size_of::<SLint32>() as u32,
                );
                let perf_mode: SLuint32 = SL_ANDROID_PERFORMANCE_NONE;
                let _ = ((**cfg_itf).set_configuration)(
                    cfg_itf,
                    b"androidPerformanceMode\0".as_ptr() as *const c_char,
                    &perf_mode as *const _ as *const c_void,
                    std::mem::size_of::<SLuint32>() as u32,
                );
            }

            if ((**player_obj).realize)(player_obj, SL_BOOLEAN_FALSE) != SL_RESULT_SUCCESS {
                return false;
            }
            let mut play_itf: SLPlayItf = ptr::null();
            let mut bq_itf: SLAndroidSimpleBufferQueueItf = ptr::null();
            if ((**player_obj).get_interface)(
                player_obj,
                SL_IID_PLAY,
                &mut play_itf as *mut _ as *mut c_void,
            ) != SL_RESULT_SUCCESS
            {
                return false;
            }
            if ((**player_obj).get_interface)(
                player_obj,
                SL_IID_BUFFERQUEUE,
                &mut bq_itf as *mut _ as *mut c_void,
            ) != SL_RESULT_SUCCESS
            {
                return false;
            }
            let _ = ((**bq_itf).register_callback)(bq_itf, bq_player_callback, ptr::null_mut());
            let _ = ((**play_itf).set_play_state)(play_itf, SL_PLAYSTATE_PLAYING);

            self.engine_obj = engine_obj;
            self.output_mix_obj = mix_obj;
            self.player_obj = player_obj;
            self.player_play = play_itf;
            self.player_bq = bq_itf;
            true
        }
    }

    fn play_clip(&mut self, wav_bytes: &[u8]) {
        use sys::opensles::*;
        if self.player_bq.is_null() || self.player_play.is_null() {
            return;
        }
        let Some((_, pcm)) = parse_wav(wav_bytes) else {
            return;
        };
        if pcm.is_empty() {
            return;
        }
        self.active_pcm = pcm.to_vec();
        unsafe {
            let _ = ((**self.player_bq).enqueue)(
                self.player_bq,
                self.active_pcm.as_ptr() as *const c_void,
                self.active_pcm.len() as u32,
            );
            let _ = ((**self.player_play).set_play_state)(self.player_play, SL_PLAYSTATE_PLAYING);
        }
    }

    fn destroy(&mut self) {
        use sys::opensles::*;
        unsafe {
            if !self.player_play.is_null() {
                let _ =
                    ((**self.player_play).set_play_state)(self.player_play, SL_PLAYSTATE_STOPPED);
            }
            if !self.player_obj.is_null() {
                ((**self.player_obj).destroy)(self.player_obj);
            }
            if !self.output_mix_obj.is_null() {
                ((**self.output_mix_obj).destroy)(self.output_mix_obj);
            }
            if !self.engine_obj.is_null() {
                ((**self.engine_obj).destroy)(self.engine_obj);
            }
        }
        self.engine_obj = ptr::null();
        self.output_mix_obj = ptr::null();
        self.player_obj = ptr::null();
        self.player_play = ptr::null();
        self.player_bq = ptr::null();
    }
}

pub struct AudioHook {
    state: Arc<Mutex<AudioEngineState>>,
    init_thread: Option<JoinHandle<()>>,
}

impl AudioHook {
    pub fn new() -> Self {
        Self {
            state: Arc::new(Mutex::new(AudioEngineState::empty())),
            init_thread: None,
        }
    }

    pub fn init_for_animation(&mut self, anim: &LoadedAnimation) {
        if !play_sounds_allowed() {
            return;
        }
        let mut example: Option<Vec<u8>> = None;
        for part in &anim.parts {
            if let Some(wav) = &part.audio_data {
                example = Some(wav.clone());
                break;
            }
            if let Some(nested) = &part.nested_animation {
                for np in &nested.parts {
                    if let Some(wav) = &np.audio_data {
                        example = Some(wav.clone());
                        break;
                    }
                }
            }
            if example.is_some() {
                break;
            }
        }
        let Some(wav) = example else { return };
        alogd!("found audio.wav, creating OpenSL ES playback engine");
        let state = Arc::clone(&self.state);
        self.init_thread = Some(thread::spawn(move || {
            if unsafe { sys::bootanim_check_audio_service() } == 0 {
                alogw!("Audio service is not ready yet, skipping boot audio");
                return;
            }
            let mut guard = state.lock().unwrap();
            guard.create(&wav);
        }));
    }

    pub fn play_part(&mut self, part_idx: usize, audio_data: Option<&[u8]>, play_num: i32) {
        if play_num != 0 || !play_sounds_allowed() {
            return;
        }
        let Some(wav) = audio_data else { return };
        if let Some(h) = self.init_thread.take() {
            let _ = h.join();
        }
        alogd!("playing clip for part{part_idx}, size={}", wav.len());
        let mut guard = self.state.lock().unwrap();
        guard.play_clip(wav);
    }

    pub fn shutdown(&mut self) {
        if let Some(h) = self.init_thread.take() {
            let _ = h.join();
        }
        let mut guard = self.state.lock().unwrap();
        guard.destroy();
    }
}

// ---------------------------------------------------------------------------
// Clock accuracy check & inotify watcher
// ---------------------------------------------------------------------------

struct ClockState {
    accurate: AtomicBool,
    format_12h: AtomicBool,
    stop: AtomicBool,
}

fn update_is_time_accurate(state: &ClockState, shutting_down: bool) -> bool {
    const MAX_PAST_MS: i64 = 60_000 * 60 * 24 * 30;
    const MAX_FUTURE_MS: i64 = 60_000 * 90;

    if state.accurate.load(Ordering::Relaxed) || shutting_down {
        state.accurate.store(true, Ordering::Relaxed);
        return true;
    }
    if Path::new(TIME_FORMAT_12_HOUR_FLAG_FILE_PATH).exists() {
        state.format_12h.store(true, Ordering::Relaxed);
    }
    if Path::new(ACCURATE_TIME_FLAG_FILE_PATH).exists() {
        state.accurate.store(true, Ordering::Relaxed);
        return true;
    }
    if let Ok(text) = fs::read_to_string(LAST_TIME_CHANGED_FILE_PATH) {
        if let Ok(last_changed) = text.trim().parse::<i64>() {
            let now = sys::realtime_ms();
            if now > ACCURATE_TIME_EPOCH_MS
                && last_changed > now - MAX_PAST_MS
                && last_changed < now + MAX_FUTURE_MS
            {
                state.accurate.store(true, Ordering::Relaxed);
                return true;
            }
        }
    }
    false
}

fn spawn_time_check_thread(state: Arc<ClockState>, shutting_down: bool) -> JoinHandle<()> {
    thread::spawn(move || unsafe {
        let fd = sys::inotify_init();
        if fd < 0 {
            return;
        }
        let data_dir = CString::new(BOOTANIM_DATA_DIR_PATH).unwrap();
        let time_dir = CString::new(BOOTANIM_TIME_DIR_PATH).unwrap();
        let mut boot_wd =
            sys::inotify_add_watch(fd, data_dir.as_ptr(), sys::IN_CREATE | sys::IN_ATTRIB);
        let mut time_wd = sys::inotify_add_watch(
            fd,
            time_dir.as_ptr(),
            sys::IN_CLOSE_WRITE | sys::IN_MOVED_TO | sys::IN_ATTRIB,
        );
        if time_wd >= 0 && boot_wd >= 0 {
            sys::inotify_rm_watch(fd, boot_wd);
            boot_wd = -1;
        }

        let mut buf = [0u8; 4096];
        while !state.stop.load(Ordering::Relaxed) && !state.accurate.load(Ordering::Relaxed) {
            let mut pfd = sys::PollFd {
                fd,
                events: sys::POLLIN,
                revents: 0,
            };
            let pr = sys::poll(&mut pfd, 1, 1000);
            if pr <= 0 {
                continue;
            }
            let n = sys::read(fd, buf.as_mut_ptr() as *mut c_void, buf.len());
            if n <= 0 {
                break;
            }
            let mut off = 0usize;
            while off + std::mem::size_of::<sys::InotifyEvent>() <= n as usize {
                let ev = &*(buf.as_ptr().add(off) as *const sys::InotifyEvent);
                let name_start = off + std::mem::size_of::<sys::InotifyEvent>();
                let name_end = (name_start + ev.len as usize).min(n as usize);
                let name_bytes = &buf[name_start..name_end];
                let name = name_bytes
                    .split(|&b| b == 0)
                    .next()
                    .map(|s| String::from_utf8_lossy(s))
                    .unwrap_or_default();

                if ev.wd == boot_wd && name == "time" {
                    time_wd = sys::inotify_add_watch(
                        fd,
                        time_dir.as_ptr(),
                        sys::IN_CLOSE_WRITE | sys::IN_MOVED_TO | sys::IN_ATTRIB,
                    );
                    if time_wd >= 0 {
                        sys::inotify_rm_watch(fd, boot_wd);
                        boot_wd = -1;
                    }
                } else if ev.wd == time_wd
                    && (name == "last_time_change" || name == "time_is_accurate")
                    && update_is_time_accurate(&state, shutting_down)
                {
                    break;
                }
                off += std::mem::size_of::<sys::InotifyEvent>() + ev.len as usize;
            }
        }
        sys::close(fd);
    })
}

// ---------------------------------------------------------------------------
// BootAnimation runner
// ---------------------------------------------------------------------------

pub struct BootAnimation {
    pub shutting_down: bool,
    pub exit_pending: bool,
    pub zip_file_name: Option<String>,
    pub animation: Option<LoadedAnimation>,
    pub dynamic_colors_applied: bool,
    pub current_inset: i32,
    pub target_inset: i32,
    pub decode_opaque_565: bool,
    pub multithreaded_decode: bool,
    pub unified_bootanim: bool,
    pub clock_enabled: bool,
    clock_state: Arc<ClockState>,
    audio: AudioHook,
    next_frame_id: u64,
}

struct LiveAlertOverlay {
    last_check_ns: i64,
    last_text: String,
    tex_name: GLuint,
    tex_w: u32,
    tex_h: u32,
}

impl LiveAlertOverlay {
    fn new() -> Self {
        Self {
            last_check_ns: 0,
            last_text: String::new(),
            tex_name: 0,
            tex_w: 640,
            tex_h: 224,
        }
    }

    fn maybe_refresh(&mut self) {
        let now = sys::monotonic_ns();
        if now - self.last_check_ns < 1_000_000_000 {
            return;
        }
        self.last_check_ns = now;
        let Ok(text) = fs::read_to_string(LIVE_ALERT_METADATA_FILE) else {
            self.last_text.clear();
            return;
        };
        let trimmed = text.trim();
        if trimmed.is_empty() {
            self.last_text.clear();
            return;
        }
        if trimmed == self.last_text {
            return;
        }
        self.last_text = trimmed.to_string();

        let state_sz = unsafe { sys::yas_liveboot_state_size() };
        let mut state_buf = vec![0u8; state_sz.max(64)];
        unsafe { sys::yas_liveboot_init(state_buf.as_mut_ptr(), state_buf.len(), true) };
        for line in self.last_text.lines() {
            let b = line.as_bytes();
            unsafe {
                sys::yas_liveboot_push_line(
                    state_buf.as_mut_ptr(),
                    state_buf.len(),
                    b.as_ptr(),
                    b.len(),
                    true,
                );
            }
        }
        let mut rgba = vec![0u8; (self.tex_w as usize) * (self.tex_h as usize) * 4];
        unsafe {
            sys::yas_liveboot_render_rgba(
                state_buf.as_ptr(),
                state_buf.len(),
                rgba.as_mut_ptr(),
                self.tex_w,
                self.tex_h,
                1,
            );
            if self.tex_name == 0 {
                egl_gl::glGenTextures(1, &mut self.tex_name);
            }
            egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, self.tex_name);
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_MIN_FILTER,
                egl_gl::GL_LINEAR as i32,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_MAG_FILTER,
                egl_gl::GL_LINEAR as i32,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_WRAP_S,
                egl_gl::GL_CLAMP_TO_EDGE as i32,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_WRAP_T,
                egl_gl::GL_CLAMP_TO_EDGE as i32,
            );
            egl_gl::glTexImage2D(
                egl_gl::GL_TEXTURE_2D,
                0,
                egl_gl::GL_RGBA as i32,
                self.tex_w as i32,
                self.tex_h as i32,
                0,
                egl_gl::GL_RGBA,
                egl_gl::GL_UNSIGNED_BYTE,
                rgba.as_ptr() as *const c_void,
            );
        }
    }

    fn draw(&self, renderer: &mut EglRenderer, dw: i32, dh: i32) {
        if self.tex_name == 0 || self.last_text.is_empty() {
            return;
        }
        unsafe {
            if let Some(s) = &renderer.shaders {
                egl_gl::glUseProgram(s.image_program);
                egl_gl::glActiveTexture(egl_gl::GL_TEXTURE0);
                egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, self.tex_name);
                if s.image_tex >= 0 {
                    egl_gl::glUniform1i(s.image_tex, 0);
                }
                if s.image_fade >= 0 {
                    egl_gl::glUniform1f(s.image_fade, 0.0);
                }
            }
        }
        let margin = 24.0_f32;
        let banner_w = (dw as f32 - margin * 2.0).max(200.0);
        let banner_h = (dh as f32 * 0.24).clamp(180.0, 380.0);
        renderer.draw_textured_quad(margin, margin, banner_w, banner_h, dw, dh);
    }

    fn destroy(&mut self) {
        if self.tex_name != 0 {
            unsafe { egl_gl::glDeleteTextures(1, &self.tex_name) };
            self.tex_name = 0;
        }
    }
}

impl BootAnimation {
    pub fn new() -> Self {
        let shutting_down = !sys::get_prop("sys.powerctl").is_empty();
        alogd!(
            "{}AnimationStartTiming start time: {}ms",
            if shutting_down { "Shutdown" } else { "Boot" },
            sys::elapsed_realtime_ms()
        );
        Self {
            shutting_down,
            exit_pending: false,
            zip_file_name: None,
            animation: None,
            dynamic_colors_applied: false,
            current_inset: 0,
            target_inset: -1,
            decode_opaque_565: false,
            multithreaded_decode: true,
            unified_bootanim: true,
            clock_enabled: true,
            clock_state: Arc::new(ClockState {
                accurate: AtomicBool::new(false),
                format_12h: AtomicBool::new(false),
                stop: AtomicBool::new(false),
            }),
            audio: AudioHook::new(),
            next_frame_id: 1,
        }
    }

    pub fn preload(&mut self) {
        if is_liveboot_enabled_early(self.shutting_down) {
            alogd!("LiveBoot enabled early; skipping bootanimation preload");
            return;
        }
        let start = sys::elapsed_realtime_ms();
        alogd!(
            "{}AnimationPreloadTiming start time: {start}ms",
            if self.shutting_down { "Shutdown" } else { "Boot" }
        );
        self.zip_file_name = find_boot_animation_file(self.shutting_down);
        if let Some(ref path) = self.zip_file_name {
            let mut visited = HashSet::new();
            self.animation = load_animation(
                path,
                &mut visited,
                self.unified_bootanim,
                &mut self.next_frame_id,
            );
        }
        alogd!(
            "{}AnimationPreloadTiming stop time: {}ms",
            if self.shutting_down { "Shutdown" } else { "Boot" },
            sys::elapsed_realtime_ms()
        );
    }

    fn check_exit(&mut self) {
        if sys::get_prop_int(EXIT_PROP_NAME, 0) != 0 {
            self.exit_pending = true;
        }
    }

    pub fn run(&mut self) {
        let max_w = sys::get_prop_int("ro.surface_flinger.max_graphics_width", 0);
        let max_h = sys::get_prop_int("ro.surface_flinger.max_graphics_height", 0);
        let multidisplay = if sys::get_prop_bool("persist.sys.bootanim.multidisplay", false) {
            1
        } else {
            0
        };

        let mut raw_displays = [BootAnimDisplayC {
            native_window: ptr::null_mut(),
            width: 0,
            height: 0,
            display_id: 0,
        }; MAX_DISPLAYS];
        let mut display_count: usize = 0;

        let surface_handle = unsafe {
            sys::bootanim_surface_open(
                max_w,
                max_h,
                multidisplay,
                raw_displays.as_mut_ptr(),
                MAX_DISPLAYS,
                &mut display_count,
            )
        };
        if surface_handle.is_null() || display_count == 0 {
            aloge!("Failed to initialize SurfaceComposerClient displays");
            return;
        }

        let Some(mut renderer) = EglRenderer::init(&raw_displays[..display_count]) else {
            unsafe { sys::bootanim_surface_close(surface_handle) };
            return;
        };

        let liveboot_spec = read_liveboot_spec(self.shutting_down);
        let use_liveboot = liveboot_spec.starts_with('1');

        let custom_shader = self
            .animation
            .as_ref()
            .and_then(|a| a.custom_shader.clone());
        let has_anim = self.animation.is_some();
        let dyn_enabled = self
            .animation
            .as_ref()
            .map(|a| a.desc.dynamic_coloring_enabled)
            .unwrap_or(false);

        renderer.init_shaders(
            custom_shader.as_deref(),
            has_anim,
            dyn_enabled,
            use_liveboot,
        );

        if use_liveboot {
            self.run_liveboot(&mut renderer, &liveboot_spec);
        } else if self.zip_file_name.is_none() || self.animation.is_none() {
            alogd!("No animation file; running fallback Android logo");
            self.run_fallback_android(&mut renderer, surface_handle);
        } else {
            self.run_movie(&mut renderer, surface_handle);
        }

        self.audio.shutdown();
        drop(renderer);
        unsafe { sys::bootanim_surface_close(surface_handle) };

        alogd!(
            "{}AnimationStopTiming start time: {}ms",
            if self.shutting_down { "Shutdown" } else { "Boot" },
            sys::elapsed_realtime_ms()
        );
    }

    fn poll_hotplug(&self, renderer: &mut EglRenderer, surface_handle: *mut BootAnimSurfaceHandle) {
        let mut new_w: i32 = 0;
        let mut new_h: i32 = 0;
        let changed =
            unsafe { sys::bootanim_surface_poll_hotplug(surface_handle, &mut new_w, &mut new_h) };
        if changed != 0 {
            renderer.resize_display(0, new_w, new_h, surface_handle);
        }
    }

    fn handle_viewport(
        &mut self,
        timestep_ns: i64,
        display_idx: usize,
        display_w: i32,
        display_h: i32,
        surface_handle: *mut BootAnimSurfaceHandle,
    ) {
        if self.shutting_down || self.target_inset == 0 {
            return;
        }
        if self.target_inset < 0 {
            let v = sys::get_prop_int("persist.sys.displayinset.top", -1);
            self.target_inset = v.clamp(-1, display_h / 2);
        }
        if self.target_inset <= 0 {
            return;
        }
        if self.current_inset < self.target_inset {
            let frac = (self.current_inset as f32) / (self.target_inset as f32);
            let interp =
                (((frac + 1.0) * std::f32::consts::PI).cos() * 0.5 + 0.5) * (self.target_inset as f32);
            unsafe {
                sys::bootanim_surface_set_crop(
                    surface_handle,
                    display_idx,
                    interp as i32,
                    display_w,
                    display_h,
                );
            }
        } else {
            unsafe {
                sys::bootanim_surface_commit_inset(
                    surface_handle,
                    display_idx,
                    self.target_inset,
                    display_w,
                    display_h,
                );
            }
            self.target_inset = 0;
            self.current_inset = 0;
            return;
        }
        let delta = (timestep_ns * (self.target_inset as i64)) / 200_000_000;
        self.current_inset += delta as i32;
    }

    fn init_dynamic_colors(
        &mut self,
        anim: &mut LoadedAnimation,
        renderer: &EglRenderer,
    ) {
        let is_first_boot = sys::get_prop_int("ro.boot.theme", 0) == 0;
        if self.unified_bootanim && is_first_boot && anim.desc.has_device_colors {
            let sku = sys::get_prop("ro.boot.hardware.color");
            let matched = anim
                .desc
                .color_palettes
                .iter()
                .find(|p| !sku.is_empty() && p.sku == sku)
                .or_else(|| anim.desc.color_palettes.first());
            if let Some(palette) = matched {
                anim.end_colors = palette.colors;
                self.dynamic_colors_applied = true;
            }
        }

        if !self.dynamic_colors_applied {
            for i in 0..DYNAMIC_COLOR_COUNT {
                let prop = format!("persist.bootanim.color{}", i + 1);
                let val = sys::get_prop(&prop);
                if !val.is_empty() {
                    alogi!("Loaded dynamic color: {prop} -> {val}");
                    self.dynamic_colors_applied = true;
                }
                anim.end_colors[i] =
                    desc_parser::parse_color_decimal_string(&val, anim.desc.start_colors[i]);
            }
        }
        renderer.upload_dynamic_colors(&anim.desc.start_colors, &anim.end_colors);
    }

    fn run_movie(
        &mut self,
        renderer: &mut EglRenderer,
        surface_handle: *mut BootAnimSurfaceHandle,
    ) {
        let Some(mut anim) = self.animation.take() else {
            return;
        };

        self.audio.init_for_animation(&anim);

        let any_clock = anim.parts.iter().any(|p| p.desc.valid_clock());
        if !any_clock || !sys::get_prop_bool(CLOCK_ENABLED_PROP_NAME, false) {
            self.clock_enabled = false;
        }

        self.decode_opaque_565 = sys::get_prop_bool(DECODE_RGB565_PROP_NAME, false);

        unsafe {
            egl_gl::glBlendFunc(egl_gl::GL_SRC_ALPHA, egl_gl::GL_ONE_MINUS_SRC_ALPHA);
            egl_gl::glDisable(egl_gl::GL_DITHER);
            egl_gl::glDisable(egl_gl::GL_SCISSOR_TEST);
            egl_gl::glDisable(egl_gl::GL_BLEND);
            egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, 0);
        }

        let fw_zip = ZipArchive::open(FRAMEWORK_RES_APK);
        let clock_font = if self.clock_enabled {
            let bytes = anim
                .clock_font_bytes
                .as_deref()
                .map(|b| b.to_vec())
                .or_else(|| fw_zip.as_ref().and_then(|z| z.read_entry("assets/images/clock_font.png")));
            match bytes.and_then(|b| renderer.create_font_from_bytes(&b)) {
                Some(f) => f,
                None => {
                    self.clock_enabled = false;
                    Font::default()
                }
            }
        } else {
            Font::default()
        };

        let progress_font = anim
            .progress_font_bytes
            .as_deref()
            .map(|b| b.to_vec())
            .or_else(|| fw_zip.as_ref().and_then(|z| z.read_entry("assets/images/progress_font.png")))
            .and_then(|b| renderer.create_font_from_bytes(&b))
            .unwrap_or_default();

        let mut time_thread = None;
        if self.clock_enabled && !update_is_time_accurate(&self.clock_state, self.shutting_down) {
            time_thread = Some(spawn_time_check_thread(
                Arc::clone(&self.clock_state),
                self.shutting_down,
            ));
        }

        if anim.desc.dynamic_coloring_enabled {
            self.init_dynamic_colors(&mut anim, renderer);
        }

        let workers: Vec<DecodeWorker> = if self.multithreaded_decode {
            let n = sys::get_prop_int("ro.bootanim.texture_load_threads", 4).clamp(1, 8) as usize;
            alogd!("Multi-threaded image decode enabled: {n} worker threads");
            let ws: Vec<DecodeWorker> = (0..n).map(|_| DecodeWorker::spawn()).collect();
            let mut tidx = 0usize;
            enqueue_animation_frames(&ws, &mut anim, self.decode_opaque_565, &mut tidx);
            ws
        } else {
            Vec::new()
        };

        self.play_animation(
            &mut anim,
            renderer,
            surface_handle,
            &workers,
            &clock_font,
            &progress_font,
        );

        drop(workers);

        if let Some(h) = time_thread {
            self.clock_state.stop.store(true, Ordering::Relaxed);
            let _ = h.join();
        }
        unsafe {
            if clock_font.initialized {
                egl_gl::glDeleteTextures(1, &clock_font.texture.name);
            }
            if progress_font.initialized {
                egl_gl::glDeleteTextures(1, &progress_font.texture.name);
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn play_animation(
        &mut self,
        anim: &mut LoadedAnimation,
        renderer: &mut EglRenderer,
        surface_handle: *mut BootAnimSurfaceHandle,
        workers: &[DecodeWorker],
        clock_font: &Font,
        progress_font: &Font,
    ) {
        let fps = anim.desc.fps.max(1);
        let frame_duration_ns: i64 = 1_000_000_000 / (fps as i64);

        alogd!(
            "{}AnimationShownTiming start time: {}ms",
            if self.shutting_down { "Shutdown" } else { "Boot" },
            sys::elapsed_realtime_ms()
        );

        let mut faded_frames_count: i32 = 0;
        let mut last_displayed_progress: i32 = 0;
        let mut color_trans_start = anim.desc.color_transition_start;
        let mut color_trans_end = anim.desc.color_transition_end;
        let mut live_alert = LiveAlertOverlay::new();
        let num_parts = anim.parts.len();

        for part_idx in 0..num_parts {
            unsafe { egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, 0) };

            if anim.parts[part_idx].nested_animation.is_some() {
                let mut nested = anim.parts[part_idx].nested_animation.take().unwrap();
                self.play_animation(
                    &mut nested,
                    renderer,
                    surface_handle,
                    workers,
                    clock_font,
                    progress_font,
                );
                anim.parts[part_idx].nested_animation = Some(nested);
                if self.exit_pending {
                    break;
                }
                continue;
            }

            let part_desc = anim.parts[part_idx].desc.clone();
            let num_frames = anim.parts[part_idx].frames.len();
            let mut play_num: i32 = 0;

            while part_desc.count == 0 || play_num < part_desc.count || faded_frames_count > 0 {
                if self.should_stop_part(&part_desc, faded_frames_count, last_displayed_progress) {
                    break;
                }

                if anim.desc.dynamic_coloring_enabled
                    && !self.dynamic_colors_applied
                    && (part_desc.use_dynamic_coloring || part_desc.post_dynamic_coloring)
                {
                    self.init_dynamic_colors(anim, renderer);
                    if self.dynamic_colors_applied && part_desc.post_dynamic_coloring {
                        let len = color_trans_end - color_trans_start;
                        color_trans_start = 0;
                        color_trans_end = len.min((num_frames as i32).saturating_sub(1));
                    }
                }

                self.audio.play_part(
                    part_idx,
                    anim.parts[part_idx].audio_data.as_deref(),
                    play_num,
                );

                unsafe {
                    egl_gl::glClearColor(
                        part_desc.background_color[0],
                        part_desc.background_color[1],
                        part_desc.background_color[2],
                        1.0,
                    );
                }

                let display_progress = anim.desc.progress_enabled
                    && part_idx == num_parts - 1
                    && sys::get_prop_int(PROGRESS_PROP_NAME, 0) != 0;

                for frame_idx in 0..num_frames {
                    if self.should_stop_part(&part_desc, faded_frames_count, last_displayed_progress)
                    {
                        break;
                    }

                    let color_progress = if part_desc.use_dynamic_coloring {
                        let denom = ((color_trans_end - color_trans_start) as f32).max(1.0);
                        (((frame_idx as f32) - (color_trans_start as f32)) / denom).clamp(0.0, 1.0)
                    } else if part_desc.post_dynamic_coloring {
                        1.0
                    } else {
                        0.0
                    };

                    if anim.desc.dynamic_coloring_enabled {
                        let from = anim.desc.start_colors[0];
                        let to = anim.end_colors[0];
                        unsafe {
                            egl_gl::glClearColor(
                                from[0] + (to[0] - from[0]) * color_progress,
                                from[1] + (to[1] - from[1]) * color_progress,
                                from[2] + (to[2] - from[2]) * color_progress,
                                1.0,
                            );
                        }
                    }

                    self.poll_hotplug(renderer, surface_handle);
                    let last_frame_ns = sys::monotonic_ns();

                    // Upload or bind frame texture.
                    let (trim_x, trim_y, trim_w, trim_h) = {
                        let frame = &mut anim.parts[part_idx].frames[frame_idx];
                        if play_num > 0 {
                            unsafe { egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, frame.tid) };
                        } else {
                            if part_desc.count != 1 {
                                unsafe {
                                    egl_gl::glGenTextures(1, &mut frame.tid);
                                    egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, frame.tid);
                                }
                            }
                            let decoded = if !workers.is_empty() {
                                workers[frame.thread_idx].take_decoded(frame.frame_id)
                            } else {
                                anim.zip.entry_stored_slice(&frame.entry).and_then(|s| {
                                    sys::decode_image(s, false, self.decode_opaque_565)
                                })
                            };
                            if let Some(img) = decoded {
                                renderer.upload_decoded_to_bound_texture(&img, false);
                            }
                        }
                        (frame.trim_x, frame.trim_y, frame.trim_w, frame.trim_h)
                    };

                    let mut fade: f32 = 0.0;
                    if self.exit_pending && part_desc.has_fading_phase() {
                        faded_frames_count = faded_frames_count.saturating_add(1);
                        fade = (faded_frames_count as f32) / (part_desc.frames_to_fade_count as f32);
                        if faded_frames_count >= part_desc.frames_to_fade_count {
                            faded_frames_count = MAX_FADED_FRAMES_COUNT;
                        }
                    }

                    let num_displays = renderer.displays.len();
                    for d_idx in 0..num_displays {
                        renderer.make_current(d_idx);
                        renderer.project_scene(d_idx);
                        let (dw, dh) = (renderer.displays[d_idx].width, renderer.displays[d_idx].height);
                        self.handle_viewport(frame_duration_ns, d_idx, dw, dh, surface_handle);

                        unsafe { egl_gl::glClear(egl_gl::GL_COLOR_BUFFER_BIT) };

                        renderer.draw_bounded_frame(
                            fade,
                            color_progress,
                            anim.desc.dynamic_coloring_enabled,
                            anim.desc.width,
                            anim.desc.height,
                            trim_x,
                            trim_y,
                            trim_w,
                            trim_h,
                        );

                        if self.clock_enabled
                            && self.clock_state.accurate.load(Ordering::Relaxed)
                            && part_desc.valid_clock()
                        {
                            renderer.draw_clock(
                                clock_font,
                                part_desc.clock_pos_x,
                                part_desc.clock_pos_y,
                                self.clock_state.format_12h.load(Ordering::Relaxed),
                                dw,
                                dh,
                            );
                        }

                        if display_progress {
                            let new_prog = sys::get_prop_int(PROGRESS_PROP_NAME, 0);
                            if last_displayed_progress != 100 {
                                sys::sleep_us(100_000);
                                if last_displayed_progress < new_prog {
                                    last_displayed_progress += 1;
                                }
                            }
                            renderer.draw_progress(
                                last_displayed_progress,
                                progress_font,
                                TEXT_CENTER_VALUE,
                                anim.desc.height / 3,
                                dw,
                                dh,
                            );
                        }

                        if d_idx == 0 && !self.shutting_down {
                            live_alert.maybe_refresh();
                            live_alert.draw(renderer, dw, dh);
                        }

                        renderer.swap_buffers(d_idx);
                    }

                    let now_ns = sys::monotonic_ns();
                    let delay_ns = frame_duration_ns - (now_ns - last_frame_ns);
                    if delay_ns > 0 {
                        sys::sleep_until_monotonic_ns(now_ns + delay_ns);
                    }
                    self.check_exit();
                }

                // Pause frames after part completes, polling exit every <= 50ms.
                let mut pause_us = (part_desc.pause as i64) * (frame_duration_ns / 1_000);
                while pause_us > 0 && !self.exit_pending {
                    if pause_us > MAX_CHECK_EXIT_INTERVAL_US {
                        sys::sleep_us(MAX_CHECK_EXIT_INTERVAL_US as u32);
                        pause_us -= MAX_CHECK_EXIT_INTERVAL_US;
                    } else {
                        sys::sleep_us(pause_us as u32);
                        break;
                    }
                    self.check_exit();
                }

                if self.exit_pending
                    && part_desc.count == 0
                    && self.current_inset >= self.target_inset
                    && !part_desc.has_fading_phase()
                {
                    if last_displayed_progress != 0 && last_displayed_progress != 100 {
                        sys::set_prop(PROGRESS_PROP_NAME, "100");
                        play_num += 1;
                        continue;
                    }
                    break;
                }
                play_num += 1;
            }
        }

        live_alert.destroy();

        // Release cached textures for looping parts.
        for part in &anim.parts {
            if part.desc.count != 1 {
                for frame in &part.frames {
                    if frame.tid != 0 {
                        unsafe { egl_gl::glDeleteTextures(1, &frame.tid) };
                    }
                }
            }
        }

        alogd!(
            "{}AnimationShownTiming End time: {}ms",
            if self.shutting_down { "Shutdown" } else { "Boot" },
            sys::elapsed_realtime_ms()
        );
    }

    fn should_stop_part(
        &self,
        part: &PartDesc,
        faded_frames_count: i32,
        last_displayed_progress: i32,
    ) -> bool {
        self.exit_pending
            && !part.play_until_complete
            && faded_frames_count >= part.frames_to_fade_count
            && (last_displayed_progress == 0 || last_displayed_progress == 100)
    }

    // -----------------------------------------------------------------------
    // Yasvara LiveBoot (`1:dmesg:logcat:color:minLevel:fontScale`)
    // -----------------------------------------------------------------------

    fn run_liveboot(&mut self, renderer: &mut EglRenderer, spec: &str) {
        let bytes = spec.as_bytes();
        let read_dmesg = bytes.get(2).copied().unwrap_or(b'1') != b'0';
        let read_logcat = bytes.get(4).copied().unwrap_or(b'1') != b'0';
        let color_coded = bytes.get(6).copied().unwrap_or(b'1') != b'0';
        let min_prio = match bytes.get(8).copied().unwrap_or(b'V') {
            b'D' | b'd' => sys::ANDROID_LOG_DEBUG,
            b'I' | b'i' => sys::ANDROID_LOG_INFO,
            b'W' | b'w' => sys::ANDROID_LOG_WARN,
            b'E' | b'e' => sys::ANDROID_LOG_ERROR,
            b'F' | b'f' => sys::ANDROID_LOG_FATAL,
            _ => sys::ANDROID_LOG_VERBOSE,
        };
        let font_mode = match bytes.get(10).copied() {
            Some(c @ b'0'..=b'2') => (c - b'0') as u32,
            _ => 1,
        };

        let dw = renderer.displays[0].width as u32;
        let dh = renderer.displays[0].height as u32;
        let (tex_w, tex_h, glyph_scale) = match font_mode {
            0 => ((dw * 3 / 5).clamp(480, 760), (dh * 3 / 5).clamp(960, 1640), 1),
            2 => ((dw / 2).clamp(480, 720), (dh / 2).clamp(960, 1440), 2),
            _ => ((dw * 7 / 16).clamp(440, 560), (dh * 7 / 16).clamp(900, 1220), 1),
        };

        let state_sz = unsafe { sys::yas_liveboot_state_size() };
        let mut state_buf = vec![0u8; state_sz];
        unsafe { sys::yas_liveboot_init(state_buf.as_mut_ptr(), state_buf.len(), color_coded) };

        let mut rgba = vec![0u8; (tex_w as usize) * (tex_h as usize) * 4];
        let mut tex_name: GLuint = 0;
        unsafe {
            egl_gl::glGenTextures(1, &mut tex_name);
            egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, tex_name);
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_MIN_FILTER,
                egl_gl::GL_LINEAR,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_MAG_FILTER,
                egl_gl::GL_NEAREST,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_WRAP_S,
                egl_gl::GL_CLAMP_TO_EDGE,
            );
            egl_gl::glTexParameteri(
                egl_gl::GL_TEXTURE_2D,
                egl_gl::GL_TEXTURE_WRAP_T,
                egl_gl::GL_CLAMP_TO_EDGE,
            );
            egl_gl::glTexImage2D(
                egl_gl::GL_TEXTURE_2D,
                0,
                egl_gl::GL_RGBA as i32,
                tex_w as i32,
                tex_h as i32,
                0,
                egl_gl::GL_RGBA,
                egl_gl::GL_UNSIGNED_BYTE,
                rgba.as_ptr() as *const c_void,
            );
            egl_gl::glDisable(egl_gl::GL_DITHER);
            egl_gl::glDisable(egl_gl::GL_SCISSOR_TEST);
            egl_gl::glDisable(egl_gl::GL_BLEND);
        }

        let kmsg_fd: c_int = if read_dmesg {
            let p = CString::new("/dev/kmsg").unwrap();
            let fd = unsafe {
                sys::open(p.as_ptr(), sys::O_RDONLY | sys::O_NONBLOCK | sys::O_CLOEXEC)
            };
            if fd >= 0 {
                unsafe { sys::lseek(fd, 0, sys::SEEK_SET) };
            }
            fd
        } else {
            -1
        };

        let mut log_list: *mut sys::LoggerList = ptr::null_mut();
        let try_open_logcat = |list_slot: &mut *mut sys::LoggerList| {
            if !read_logcat || !list_slot.is_null() {
                return;
            }
            unsafe {
                let list = sys::android_logger_list_alloc(sys::ANDROID_LOG_NONBLOCK, 0, 0);
                if list.is_null() {
                    return;
                }
                let mut any = false;
                if !sys::android_logger_open(list, sys::LOG_ID_MAIN).is_null() {
                    any = true;
                }
                if !sys::android_logger_open(list, sys::LOG_ID_SYSTEM).is_null() {
                    any = true;
                }
                if !sys::android_logger_open(list, sys::LOG_ID_CRASH).is_null() {
                    any = true;
                }
                if any {
                    *list_slot = list;
                } else {
                    sys::android_logger_list_free(list);
                }
            }
        };
        try_open_logcat(&mut log_list);

        let prio_char = |p: c_int| match p {
            sys::ANDROID_LOG_VERBOSE => 'V',
            sys::ANDROID_LOG_DEBUG => 'D',
            sys::ANDROID_LOG_INFO => 'I',
            sys::ANDROID_LOG_WARN => 'W',
            sys::ANDROID_LOG_ERROR => 'E',
            sys::ANDROID_LOG_FATAL => 'F',
            _ => 'I',
        };

        let banner = format!(
            "<6>[yasvara] liveboot t=0 · dmesg={} logcat={} min={}",
            if kmsg_fd >= 0 {
                "ok"
            } else if read_dmesg {
                "err"
            } else {
                "off"
            },
            if read_logcat { "on" } else { "off" },
            prio_char(min_prio)
        );
        unsafe {
            sys::yas_liveboot_push_line(
                state_buf.as_mut_ptr(),
                state_buf.len(),
                banner.as_ptr(),
                banner.len(),
                true,
            );
        }

        let mut line_buf = [0u8; 1024];
        let mut log_msg = LogMsg::zeroed();
        let mut tick: u32 = 0;
        let mut logcat_announced = false;
        let mut dirty = true;

        loop {
            if kmsg_fd >= 0 {
                for _ in 0..48 {
                    let n = unsafe {
                        sys::read(
                            kmsg_fd,
                            line_buf.as_mut_ptr() as *mut c_void,
                            line_buf.len() - 1,
                        )
                    };
                    if n <= 0 {
                        if n < 0 && sys::errno() == sys::EPIPE {
                            continue;
                        }
                        break;
                    }
                    let slice = &line_buf[..n as usize];
                    let raw = String::from_utf8_lossy(slice);
                    if let Some((hdr, msg_part)) = raw.split_once(';') {
                        let mut parts = hdr.split(',');
                        let prio = parts
                            .next()
                            .and_then(|s| s.parse::<i32>().ok())
                            .unwrap_or(6)
                            & 0x7;
                        let _seq = parts.next();
                        let usec = parts
                            .next()
                            .and_then(|s| s.parse::<u64>().ok())
                            .unwrap_or(0);
                        let msg = msg_part.lines().next().unwrap_or("");
                        let formatted = format!(
                            "<{prio}>[{:3}.{:03}] {msg}",
                            usec / 1_000_000,
                            (usec / 1_000) % 1_000
                        );
                        unsafe {
                            sys::yas_liveboot_push_line(
                                state_buf.as_mut_ptr(),
                                state_buf.len(),
                                formatted.as_ptr(),
                                formatted.len(),
                                true,
                            );
                        }
                        dirty = true;
                    } else {
                        unsafe {
                            sys::yas_liveboot_push_line(
                                state_buf.as_mut_ptr(),
                                state_buf.len(),
                                slice.as_ptr(),
                                slice.len(),
                                true,
                            );
                        }
                        dirty = true;
                    }
                }
            }

            if read_logcat && log_list.is_null() && (tick % 8) == 0 {
                try_open_logcat(&mut log_list);
            }
            if !log_list.is_null() {
                if !logcat_announced {
                    logcat_announced = true;
                    let note = "<6>[yasvara] logd connected — streaming MAIN/SYSTEM/CRASH";
                    unsafe {
                        sys::yas_liveboot_push_line(
                            state_buf.as_mut_ptr(),
                            state_buf.len(),
                            note.as_ptr(),
                            note.len(),
                            true,
                        );
                    }
                    dirty = true;
                }
                for _ in 0..64 {
                    let ret = unsafe { sys::android_logger_list_read(log_list, &mut log_msg) };
                    if ret <= 0 {
                        if ret < 0 && ret != -sys::EAGAIN && ret != -sys::EINTR {
                            unsafe { sys::android_logger_list_free(log_list) };
                            log_list = ptr::null_mut();
                            logcat_announced = false;
                        }
                        break;
                    }
                    if let Some((pid, payload)) = log_msg.payload() {
                        let prio = payload[0] as c_int;
                        if prio < min_prio {
                            continue;
                        }
                        let rest = &payload[1..];
                        let nul_pos = rest.iter().position(|&b| b == 0).unwrap_or(rest.len());
                        let tag = String::from_utf8_lossy(&rest[..nul_pos]);
                        let msg = if nul_pos + 1 < rest.len() {
                            String::from_utf8_lossy(&rest[nul_pos + 1..])
                                .trim_end_matches(&['\0', '\n', '\r'][..])
                                .to_string()
                        } else {
                            String::new()
                        };
                        let formatted = format!("{}/{tag}({pid}): {msg}", prio_char(prio));
                        unsafe {
                            sys::yas_liveboot_push_line(
                                state_buf.as_mut_ptr(),
                                state_buf.len(),
                                formatted.as_ptr(),
                                formatted.len(),
                                false,
                            );
                        }
                        dirty = true;
                    }
                }
            }
            tick = tick.wrapping_add(1);

            self.check_exit();
            if self.exit_pending {
                break;
            }

            if dirty {
                unsafe {
                    sys::yas_liveboot_render_rgba(
                        state_buf.as_ptr(),
                        state_buf.len(),
                        rgba.as_mut_ptr(),
                        tex_w,
                        tex_h,
                        glyph_scale,
                    );
                    if let Some(s) = &renderer.shaders {
                        egl_gl::glUseProgram(s.image_program);
                        egl_gl::glActiveTexture(egl_gl::GL_TEXTURE0);
                        egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, tex_name);
                        egl_gl::glTexSubImage2D(
                            egl_gl::GL_TEXTURE_2D,
                            0,
                            0,
                            0,
                            tex_w as i32,
                            tex_h as i32,
                            egl_gl::GL_RGBA,
                            egl_gl::GL_UNSIGNED_BYTE,
                            rgba.as_ptr() as *const c_void,
                        );
                        if s.image_tex >= 0 {
                            egl_gl::glUniform1i(s.image_tex, 0);
                        }
                        if s.image_fade >= 0 {
                            egl_gl::glUniform1f(s.image_fade, 0.0);
                        }
                    }
                    egl_gl::glClearColor(0.02, 0.03, 0.04, 1.0);
                    egl_gl::glClear(egl_gl::GL_COLOR_BUFFER_BIT);
                }
                let (w, h) = (renderer.displays[0].width, renderer.displays[0].height);
                renderer.draw_textured_quad(0.0, 0.0, w as f32, h as f32, w, h);
                if !renderer.swap_buffers(0) {
                    break;
                }
                dirty = false;
            }

            sys::sleep_us(33_000);
            self.check_exit();
            if self.exit_pending {
                break;
            }
        }

        unsafe {
            if !log_list.is_null() {
                sys::android_logger_list_free(log_list);
            }
            if kmsg_fd >= 0 {
                sys::close(kmsg_fd);
            }
            egl_gl::glDeleteTextures(1, &tex_name);
        }
    }

    // -----------------------------------------------------------------------
    // Fallback Android logo shine animation (reads assets from framework-res.apk)
    // -----------------------------------------------------------------------

    fn run_fallback_android(
        &mut self,
        renderer: &mut EglRenderer,
        surface_handle: *mut BootAnimSurfaceHandle,
    ) {
        let Some(fw) = ZipArchive::open(FRAMEWORK_RES_APK) else {
            return;
        };
        let load_tex = |name: &str| -> Option<Texture> {
            let bytes = fw.read_entry(name)?;
            let img = sys::decode_image(&bytes, true, false)?;
            let mut tid: GLuint = 0;
            unsafe {
                egl_gl::glGenTextures(1, &mut tid);
                egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, tid);
            }
            renderer.upload_decoded_to_bound_texture(&img, true);
            Some(Texture {
                w: img.width,
                h: img.height,
                name: tid,
            })
        };
        let (Some(mask), Some(shine)) = (
            load_tex("assets/images/android-logo-mask.png"),
            load_tex("assets/images/android-logo-shine.png"),
        ) else {
            return;
        };

        unsafe {
            egl_gl::glActiveTexture(egl_gl::GL_TEXTURE0);
            egl_gl::glDisable(egl_gl::GL_DITHER);
            egl_gl::glDisable(egl_gl::GL_SCISSOR_TEST);
            if let Some(s) = &renderer.shaders {
                egl_gl::glUseProgram(s.image_program);
            }
            egl_gl::glClearColor(0.0, 0.0, 0.0, 1.0);
            egl_gl::glClear(egl_gl::GL_COLOR_BUFFER_BIT);
            egl_gl::glBlendFunc(egl_gl::GL_SRC_ALPHA, egl_gl::GL_ONE_MINUS_SRC_ALPHA);
        }
        renderer.swap_buffers(0);

        let start_ns = sys::monotonic_ns();
        loop {
            self.poll_hotplug(renderer, surface_handle);
            let (dw, dh) = (renderer.displays[0].width, renderer.displays[0].height);
            let xc = (dw - mask.w) / 2;
            let yc = (dh - mask.h) / 2;
            let now_ns = sys::monotonic_ns();
            let elapsed = (now_ns - start_ns) as f64;
            let t = 4.0f32 * ((elapsed / 16_667_000.0) as f32) / (shine.w.max(1) as f32);
            let offset = ((1.0 - (t - t.floor())) * (shine.w as f32)) as i32;
            let x = xc - offset;

            unsafe {
                egl_gl::glScissor(xc, dh - (yc + mask.h), mask.w, mask.h);
                egl_gl::glDisable(egl_gl::GL_SCISSOR_TEST);
                egl_gl::glClear(egl_gl::GL_COLOR_BUFFER_BIT);
                egl_gl::glEnable(egl_gl::GL_SCISSOR_TEST);
                egl_gl::glDisable(egl_gl::GL_BLEND);
                egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, shine.name);
            }
            renderer.draw_textured_quad(x as f32, yc as f32, shine.w as f32, shine.h as f32, dw, dh);
            renderer.draw_textured_quad(
                (x + shine.w) as f32,
                yc as f32,
                shine.w as f32,
                shine.h as f32,
                dw,
                dh,
            );
            unsafe {
                egl_gl::glEnable(egl_gl::GL_BLEND);
                egl_gl::glBindTexture(egl_gl::GL_TEXTURE_2D, mask.name);
            }
            renderer.draw_textured_quad(xc as f32, yc as f32, mask.w as f32, mask.h as f32, dw, dh);

            if !renderer.swap_buffers(0) {
                break;
            }
            let elapsed_us = (sys::monotonic_ns() - now_ns) / 1_000;
            if elapsed_us < 83_333 {
                sys::sleep_us((83_333 - elapsed_us) as u32);
            }
            self.check_exit();
            if self.exit_pending {
                break;
            }
        }

        unsafe {
            egl_gl::glDeleteTextures(1, &mask.name);
            egl_gl::glDeleteTextures(1, &shine.name);
        }
    }
}
