// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure Rust rewrite of Android 17 `bootanimation` (`/system/bin/bootanimation`).
//!
//! Zero external Rust crates (`std` + raw C FFI to Bionic, EGL, GLESv2, libz,
//! libjnigraphics_preapex, liblog, libOpenSLES, libyasvara_liveboot_rs, and
//! the minimal `surface_shim.cpp` bridge for C++ `SurfaceComposerClient`).

extern crate yasvara_liveboot as _;

mod animation;
mod desc_parser;
mod egl_gl;
mod sys;
mod zip_reader;

use animation::{boot_animation_disabled, BootAnimation};

fn main() {
    unsafe {
        sys::setpriority(sys::PRIO_PROCESS, 0, sys::ANDROID_PRIORITY_DISPLAY);
    }

    if boot_animation_disabled() {
        alogi!("boot animation disabled");
        return;
    }

    let mut boot = BootAnimation::new();

    // Preload bootanimation.zip (or detect early Yasvara LiveBoot) before
    // waiting for SurfaceFlinger so ZIP I/O overlaps with SF initialization.
    boot.preload();

    unsafe {
        sys::bootanim_binder_init_and_wait_sf();
    }

    alogd!("Boot animation starting.");
    boot.run();
    alogd!("Boot animation finished.");
}
