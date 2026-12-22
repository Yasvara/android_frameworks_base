// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Safe, leak-free RAII Rust wrappers around `libidmap2_ffi` (bridging to
//! `libidmap2` / `libandroidfw` for APK ARSC, AXML, FRRO, and `AssetManager2`).

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::ptr;

use crate::idmap_format::IdmapConstraint;

#[repr(C)]
struct Idmap2FfiTarget {
    _opaque: [u8; 0],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct Idmap2FfiConstraint {
    constraint_type: u32,
    constraint_value: u32,
}

#[repr(C)]
struct Idmap2FfiBytes {
    data: *mut u8,
    len: usize,
    error: *mut c_char,
}

#[repr(C)]
struct Idmap2FfiString {
    value: *mut c_char,
    error: *mut c_char,
}

#[repr(C)]
struct Idmap2FfiU32Result {
    value: u32,
    ok: bool,
    error: *mut c_char,
}

#[repr(C)]
struct Idmap2FfiFrroEntry {
    resource_name: *const c_char,
    data_type: u8,
    data_value: u32,
    string_data: *const c_char,
    binary_fd: i32,
    binary_offset: i64,
    binary_size: i64,
    configuration: *const c_char,
    is_nine_patch: bool,
}

#[repr(C)]
struct Idmap2FfiFrroInfo {
    package_name: *mut c_char,
    overlay_name: *mut c_char,
    target_package_name: *mut c_char,
    target_overlayable: *mut c_char,
    error: *mut c_char,
}

extern "C" {
    fn idmap2_ffi_bytes_free(buf: Idmap2FfiBytes);
    fn idmap2_ffi_string_free(s: Idmap2FfiString);
    fn idmap2_ffi_cstr_free(s: *mut c_char);
    fn idmap2_ffi_frro_info_free(info: Idmap2FfiFrroInfo);

    fn idmap2_ffi_target_load(
        target_path: *const c_char,
        out_error: *mut *mut c_char,
    ) -> *mut Idmap2FfiTarget;
    fn idmap2_ffi_target_destroy(target: *mut Idmap2FfiTarget);
    fn idmap2_ffi_target_get_crc(target: *const Idmap2FfiTarget) -> Idmap2FfiU32Result;

    fn idmap2_ffi_overlay_get_crc(overlay_path: *const c_char) -> Idmap2FfiU32Result;

    fn idmap2_ffi_create_idmap(
        target: *const Idmap2FfiTarget,
        overlay_path: *const c_char,
        overlay_name: *const c_char,
        fulfilled_policies: u32,
        enforce_overlayable: bool,
        constraints: *const Idmap2FfiConstraint,
        constraints_len: usize,
    ) -> Idmap2FfiBytes;

    fn idmap2_ffi_dump_idmap(
        idmap_data: *const u8,
        idmap_len: usize,
        verbose: bool,
    ) -> Idmap2FfiString;

    fn idmap2_ffi_lookup(
        idmap_paths: *const *const c_char,
        idmap_paths_len: usize,
        config_str: *const c_char,
        resid_str: *const c_char,
    ) -> Idmap2FfiString;

    fn idmap2_ffi_create_frro(
        package_name: *const c_char,
        overlay_name: *const c_char,
        target_package_name: *const c_char,
        target_overlayable: *const c_char,
        frro_path: *const c_char,
        entries: *const Idmap2FfiFrroEntry,
        entries_len: usize,
    ) -> Idmap2FfiBytes;

    fn idmap2_ffi_read_frro_info(frro_path: *const c_char) -> Idmap2FfiFrroInfo;
}

unsafe fn take_cstr(ptr: *const c_char) -> String {
    if ptr.is_null() {
        String::new()
    } else {
        CStr::from_ptr(ptr).to_string_lossy().into_owned()
    }
}

/// RAII handle owning a loaded `TargetResourceContainer` (thread-safe read-only after load).
pub struct TargetContainer {
    raw: *mut Idmap2FfiTarget,
}

// SAFETY: `TargetResourceContainer` methods (`GetCrc`, `GetOverlayableInfo`, `GetResourceId`,
// `GetResourceName`) are `const` and shared across Binder threads via `std::shared_ptr` in AOSP.
unsafe impl Send for TargetContainer {}
unsafe impl Sync for TargetContainer {}

impl Drop for TargetContainer {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { idmap2_ffi_target_destroy(self.raw) };
            self.raw = ptr::null_mut();
        }
    }
}

impl TargetContainer {
    pub fn load(target_path: &str) -> Result<Self, String> {
        let c_path = CString::new(target_path).map_err(|_| "target path contains NUL")?;
        let mut err_ptr: *mut c_char = ptr::null_mut();
        let raw = unsafe { idmap2_ffi_target_load(c_path.as_ptr(), &mut err_ptr) };
        if raw.is_null() {
            let msg = unsafe { take_cstr(err_ptr) };
            if !err_ptr.is_null() {
                unsafe { idmap2_ffi_cstr_free(err_ptr) };
            }
            return Err(if msg.is_empty() {
                format!("failed to load target '{}'", target_path)
            } else {
                msg
            });
        }
        if !err_ptr.is_null() {
            unsafe { idmap2_ffi_cstr_free(err_ptr) };
        }
        Ok(Self { raw })
    }

    pub fn get_crc(&self) -> Result<u32, String> {
        let res = unsafe { idmap2_ffi_target_get_crc(self.raw) };
        if res.ok {
            if !res.error.is_null() {
                unsafe { idmap2_ffi_cstr_free(res.error) };
            }
            Ok(res.value)
        } else {
            let msg = unsafe { take_cstr(res.error) };
            if !res.error.is_null() {
                unsafe { idmap2_ffi_cstr_free(res.error) };
            }
            Err(if msg.is_empty() {
                "failed to get target crc".to_string()
            } else {
                msg
            })
        }
    }

    pub fn create_idmap_bytes(
        &self,
        overlay_path: &str,
        overlay_name: &str,
        fulfilled_policies: u32,
        enforce_overlayable: bool,
        constraints: &[IdmapConstraint],
    ) -> Result<Vec<u8>, String> {
        let c_overlay = CString::new(overlay_path).map_err(|_| "overlay path contains NUL")?;
        let c_name = CString::new(overlay_name).map_err(|_| "overlay name contains NUL")?;
        let ffi_constraints: Vec<Idmap2FfiConstraint> = constraints
            .iter()
            .map(|c| Idmap2FfiConstraint {
                constraint_type: c.constraint_type,
                constraint_value: c.constraint_value,
            })
            .collect();

        let res = unsafe {
            idmap2_ffi_create_idmap(
                self.raw,
                c_overlay.as_ptr(),
                c_name.as_ptr(),
                fulfilled_policies,
                enforce_overlayable,
                if ffi_constraints.is_empty() {
                    ptr::null()
                } else {
                    ffi_constraints.as_ptr()
                },
                ffi_constraints.len(),
            )
        };

        let result = if !res.error.is_null() {
            Err(unsafe { take_cstr(res.error) })
        } else if res.len == 0 || res.data.is_null() {
            Ok(Vec::new())
        } else {
            let slice = unsafe { std::slice::from_raw_parts(res.data, res.len) };
            Ok(slice.to_vec())
        };
        unsafe { idmap2_ffi_bytes_free(res) };
        result
    }
}

pub fn get_overlay_crc(overlay_path: &str) -> Result<u32, String> {
    let c_path = CString::new(overlay_path).map_err(|_| "overlay path contains NUL")?;
    let res = unsafe { idmap2_ffi_overlay_get_crc(c_path.as_ptr()) };
    if res.ok {
        if !res.error.is_null() {
            unsafe { idmap2_ffi_cstr_free(res.error) };
        }
        Ok(res.value)
    } else {
        let msg = unsafe { take_cstr(res.error) };
        if !res.error.is_null() {
            unsafe { idmap2_ffi_cstr_free(res.error) };
        }
        Err(if msg.is_empty() {
            format!("failed to get overlay crc for '{}'", overlay_path)
        } else {
            msg
        })
    }
}

pub fn dump_idmap_formatted(idmap_data: &[u8], verbose: bool) -> Result<String, String> {
    let res = unsafe { idmap2_ffi_dump_idmap(idmap_data.as_ptr(), idmap_data.len(), verbose) };
    let out = if !res.error.is_null() {
        Err(unsafe { take_cstr(res.error) })
    } else {
        Ok(unsafe { take_cstr(res.value) })
    };
    unsafe { idmap2_ffi_string_free(res) };
    out
}

pub fn lookup_resource(
    idmap_paths: &[String],
    config_str: &str,
    resid_str: &str,
) -> Result<String, String> {
    let c_paths: Vec<CString> = idmap_paths
        .iter()
        .map(|s| CString::new(s.as_str()).map_err(|_| "idmap path contains NUL".to_string()))
        .collect::<Result<_, _>>()?;
    let ptrs: Vec<*const c_char> = c_paths.iter().map(|s| s.as_ptr()).collect();
    let c_config = CString::new(config_str).map_err(|_| "config contains NUL")?;
    let c_resid = CString::new(resid_str).map_err(|_| "resid contains NUL")?;

    let res = unsafe {
        idmap2_ffi_lookup(
            if ptrs.is_empty() {
                ptr::null()
            } else {
                ptrs.as_ptr()
            },
            ptrs.len(),
            c_config.as_ptr(),
            c_resid.as_ptr(),
        )
    };
    let out = if !res.error.is_null() {
        Err(unsafe { take_cstr(res.error) })
    } else {
        Ok(unsafe { take_cstr(res.value) })
    };
    unsafe { idmap2_ffi_string_free(res) };
    out
}

pub struct FrroEntryInput<'a> {
    pub resource_name: &'a str,
    pub data_type: u8,
    pub data_value: u32,
    pub string_data: Option<&'a str>,
    pub binary_fd: Option<i32>,
    pub binary_offset: i64,
    pub binary_size: i64,
    pub configuration: Option<&'a str>,
    pub is_nine_patch: bool,
}

pub struct FrroManifestInfo {
    pub package_name: String,
    pub overlay_name: String,
    pub target_package_name: String,
    pub target_overlayable: String,
}

pub fn create_fabricated_overlay_bytes(
    package_name: &str,
    overlay_name: &str,
    target_package_name: &str,
    target_overlayable: &str,
    frro_path: &str,
    entries: &[FrroEntryInput<'_>],
) -> Result<Vec<u8>, String> {
    let c_pkg = CString::new(package_name).map_err(|_| "packageName contains NUL")?;
    let c_name = CString::new(overlay_name).map_err(|_| "overlayName contains NUL")?;
    let c_target_pkg =
        CString::new(target_package_name).map_err(|_| "targetPackageName contains NUL")?;
    let c_target_ov =
        CString::new(target_overlayable).map_err(|_| "targetOverlayable contains NUL")?;
    let c_frro_path = CString::new(frro_path).map_err(|_| "frro path contains NUL")?;

    // Keep owned CStrings alive across the FFI call.
    struct OwnedEntryC {
        res_name: CString,
        str_data: Option<CString>,
        cfg: Option<CString>,
    }

    let mut owned = Vec::with_capacity(entries.len());
    for e in entries {
        owned.push(OwnedEntryC {
            res_name: CString::new(e.resource_name).map_err(|_| "resourceName contains NUL")?,
            str_data: match e.string_data {
                Some(s) => Some(CString::new(s).map_err(|_| "stringData contains NUL")?),
                None => None,
            },
            cfg: match e.configuration {
                Some(s) => Some(CString::new(s).map_err(|_| "configuration contains NUL")?),
                None => None,
            },
        });
    }

    let ffi_entries: Vec<Idmap2FfiFrroEntry> = entries
        .iter()
        .zip(owned.iter())
        .map(|(e, o)| Idmap2FfiFrroEntry {
            resource_name: o.res_name.as_ptr(),
            data_type: e.data_type,
            data_value: e.data_value,
            string_data: o.str_data.as_ref().map_or(ptr::null(), |s| s.as_ptr()),
            binary_fd: e.binary_fd.unwrap_or(-1),
            binary_offset: e.binary_offset,
            binary_size: e.binary_size,
            configuration: o.cfg.as_ref().map_or(ptr::null(), |s| s.as_ptr()),
            is_nine_patch: e.is_nine_patch,
        })
        .collect();

    let res = unsafe {
        idmap2_ffi_create_frro(
            c_pkg.as_ptr(),
            c_name.as_ptr(),
            c_target_pkg.as_ptr(),
            c_target_ov.as_ptr(),
            c_frro_path.as_ptr(),
            if ffi_entries.is_empty() {
                ptr::null()
            } else {
                ffi_entries.as_ptr()
            },
            ffi_entries.len(),
        )
    };

    // Keep `owned` and `ffi_entries` alive strictly across the FFI call above.
    drop(ffi_entries);
    drop(owned);

    let result = if !res.error.is_null() {
        Err(unsafe { take_cstr(res.error) })
    } else if res.len == 0 || res.data.is_null() {
        Ok(Vec::new())
    } else {
        let slice = unsafe { std::slice::from_raw_parts(res.data, res.len) };
        Ok(slice.to_vec())
    };
    unsafe { idmap2_ffi_bytes_free(res) };
    result
}

pub fn read_frro_manifest_info(frro_path: &str) -> Result<FrroManifestInfo, String> {
    let c_path = CString::new(frro_path).map_err(|_| "frro path contains NUL")?;
    let res = unsafe { idmap2_ffi_read_frro_info(c_path.as_ptr()) };
    let out = if !res.error.is_null() {
        Err(unsafe { take_cstr(res.error) })
    } else {
        Ok(FrroManifestInfo {
            package_name: unsafe { take_cstr(res.package_name) },
            overlay_name: unsafe { take_cstr(res.overlay_name) },
            target_package_name: unsafe { take_cstr(res.target_package_name) },
            target_overlayable: unsafe { take_cstr(res.target_overlayable) },
        })
    };
    unsafe { idmap2_ffi_frro_info_free(res) };
    out
}
