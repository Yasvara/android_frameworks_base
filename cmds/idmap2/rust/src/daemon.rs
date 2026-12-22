// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `idmap2d` Binder daemon implementing `android.os.IIdmap2` on service `"idmap"`.

#[cfg(target_os = "android")]
use std::collections::HashMap;
#[cfg(target_os = "android")]
use std::fs;
#[cfg(target_os = "android")]
use std::os::fd::AsRawFd;
#[cfg(target_os = "android")]
use std::path::{Path, PathBuf};
#[cfg(target_os = "android")]
use std::sync::{Arc, Mutex};

#[cfg(target_os = "android")]
use binder::{BinderFeatures, Interface, Status, ThreadState};
#[cfg(target_os = "android")]
use idmap2_aidl_interface::aidl::android::os::{
    FabricatedOverlayInfo::FabricatedOverlayInfo,
    FabricatedOverlayInternal::FabricatedOverlayInternal,
    IIdmap2::{BnIdmap2, IIdmap2},
    IdmapParams::IdmapParams,
    OverlayConstraint::OverlayConstraint,
};

#[cfg(target_os = "android")]
use crate::ffi::{self, FrroEntryInput, TargetContainer};
#[cfg(target_os = "android")]
use crate::fs_util::{
    canonical_idmap_path_for, is_fabricated_overlay, random_string_for_path, read_file_raii,
    uid_has_write_access_to_path, write_file_raii, FileFingerprint, IDMAP_CACHE_DIR,
};
#[cfg(target_os = "android")]
use crate::idmap_format::{IdmapConstraint, IdmapConstraints, IdmapHeader, ParsedIdmapMeta};
#[cfg(target_os = "android")]
use crate::simd::{neon_is_safe_filename_component, neon_memeq, Crc32cBuildHasher};

#[cfg(target_os = "android")]
const SERVICE_NAME: &str = "idmap";
#[cfg(target_os = "android")]
const FRAMEWORK_PATH: &str = "/system/framework/framework-res.apk";
#[cfg(target_os = "android")]
const MAX_FRRO_FILENAME_LEN: usize = 255;
#[cfg(target_os = "android")]
const MAX_FRRO_ITER_BATCH: usize = 100;
#[cfg(target_os = "android")]
const MAX_FRRO_NAME_ATTEMPTS: usize = 128;
#[cfg(target_os = "android")]
const MAX_CACHED_TARGETS: usize = 32;

#[cfg(target_os = "android")]
struct CachedTarget {
    fingerprint: Option<FileFingerprint>,
    container: Arc<TargetContainer>,
    last_used: u64,
}

#[cfg(target_os = "android")]
struct TargetCache {
    entries: HashMap<String, CachedTarget, Crc32cBuildHasher>,
    tick: u64,
}

#[cfg(target_os = "android")]
impl TargetCache {
    fn new() -> Self {
        Self {
            entries: HashMap::with_capacity_and_hasher(MAX_CACHED_TARGETS, Crc32cBuildHasher),
            tick: 0,
        }
    }

    #[inline]
    fn next_tick(&mut self) -> u64 {
        self.tick = self.tick.wrapping_add(1);
        self.tick
    }

    /// Evicts stale or least-recently-used non-framework entries when cache reaches
    /// `MAX_CACHED_TARGETS`, preventing unbounded C++ `ApkAssets` mmap/FD accumulation.
    fn evict_if_needed(&mut self, incoming_path: &str) {
        if self.entries.contains_key(incoming_path) || self.entries.len() < MAX_CACHED_TARGETS {
            return;
        }
        // First pass: drop any non-framework entries whose APK disappeared or changed on disk.
        self.entries.retain(|path, entry| {
            if neon_memeq(path.as_bytes(), FRAMEWORK_PATH.as_bytes()) {
                return true;
            }
            FileFingerprint::from_path(path) == entry.fingerprint
        });
        // Second pass: LRU eviction among non-framework entries until below cap.
        while self.entries.len() >= MAX_CACHED_TARGETS {
            let victim = self
                .entries
                .iter()
                .filter(|(path, _)| !neon_memeq(path.as_bytes(), FRAMEWORK_PATH.as_bytes()))
                .min_by_key(|(_, entry)| entry.last_used)
                .map(|(path, _)| path.clone());
            match victim {
                Some(k) => {
                    self.entries.remove(&k);
                }
                None => break,
            }
        }
    }
}

#[cfg(target_os = "android")]
struct FrroIteratorState {
    id: i32,
    entries: Option<std::vec::IntoIter<PathBuf>>,
}

#[cfg(target_os = "android")]
pub struct Idmap2Service {
    container_cache: Mutex<TargetCache>,
    frro_iter: Mutex<FrroIteratorState>,
}

#[cfg(target_os = "android")]
impl Idmap2Service {
    pub fn new() -> Self {
        Self {
            container_cache: Mutex::new(TargetCache::new()),
            frro_iter: Mutex::new(FrroIteratorState {
                id: 0,
                entries: None,
            }),
        }
    }

    fn binder_error(msg: impl Into<String>) -> Status {
        let s = msg.into();
        log::error!("{}", s);
        Status::new_service_specific_error_str(-1, Some(s))
    }

    fn convert_constraints(constraints: &[OverlayConstraint]) -> Vec<IdmapConstraint> {
        constraints
            .iter()
            .map(|c| IdmapConstraint {
                constraint_type: c.r#type as u32,
                constraint_value: c.value as u32,
            })
            .collect()
    }

    fn get_target_container(&self, target_path: &str) -> Result<Arc<TargetContainer>, String> {
        let is_framework = neon_memeq(target_path.as_bytes(), FRAMEWORK_PATH.as_bytes());
        let current_fp = if is_framework {
            None
        } else {
            FileFingerprint::from_path(target_path)
        };
        let use_cache = is_framework || current_fp.is_some();

        if use_cache {
            let mut cache = self.container_cache.lock().unwrap_or_else(|e| e.into_inner());
            let hit = match cache.entries.get(target_path) {
                Some(cached) if is_framework || cached.fingerprint == current_fp => {
                    Some(Arc::clone(&cached.container))
                }
                Some(_) => {
                    cache.entries.remove(target_path);
                    None
                }
                None => None,
            };
            if let Some(container) = hit {
                let tick = cache.next_tick();
                if let Some(cached) = cache.entries.get_mut(target_path) {
                    cached.last_used = tick;
                }
                return Ok(container);
            }
        }

        let loaded = Arc::new(TargetContainer::load(target_path)?);
        if use_cache {
            let mut cache = self.container_cache.lock().unwrap_or_else(|e| e.into_inner());
            cache.evict_if_needed(target_path);
            let tick = cache.next_tick();
            cache.entries.insert(
                target_path.to_string(),
                CachedTarget {
                    fingerprint: current_fp,
                    container: Arc::clone(&loaded),
                    last_used: tick,
                },
            );
        }
        Ok(loaded)
    }

    fn verify_idmap_inner(
        &self,
        target_path: &str,
        overlay_path: &str,
        overlay_name: &str,
        fulfilled_policies: i32,
        enforce_overlayable: bool,
        constraints: &[OverlayConstraint],
    ) -> bool {
        let idmap_path = canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_path);
        let buf = match read_file_raii(&idmap_path) {
            Ok(b) => b,
            Err(_) => return false,
        };
        let (header, old_constraints, _) = match IdmapHeader::parse_header_and_constraints(&buf) {
            Ok(parsed) => parsed,
            Err(e) => {
                log::warn!("failed to parse idmap header of '{}': {}", idmap_path, e);
                return false;
            }
        };

        let target = match self.get_target_container(target_path) {
            Ok(t) => t,
            Err(e) => {
                log::warn!("failed to load target '{}': {}", target_path, e);
                return false;
            }
        };
        let target_crc = match target.get_crc() {
            Ok(c) => c,
            Err(e) => {
                log::warn!("failed to get target crc '{}': {}", target_path, e);
                return false;
            }
        };
        let overlay_crc = match ffi::get_overlay_crc(overlay_path) {
            Ok(c) => c,
            Err(e) => {
                log::warn!("failed to load overlay '{}': {}", overlay_path, e);
                return false;
            }
        };

        if let Err(e) = header.is_up_to_date(
            target_path,
            overlay_path,
            overlay_name,
            target_crc,
            overlay_crc,
            fulfilled_policies as u32,
            enforce_overlayable,
        ) {
            log::warn!("idmap '{}' not up to date: {}", idmap_path, e);
            return false;
        }

        let new_constraints = IdmapConstraints::from_slice(&Self::convert_constraints(constraints));
        old_constraints == new_constraints
    }

    fn create_idmap_inner(
        &self,
        target_path: &str,
        overlay_path: &str,
        overlay_name: &str,
        fulfilled_policies: i32,
        enforce_overlayable: bool,
        constraints: &[OverlayConstraint],
    ) -> binder::Result<Option<String>> {
        let idmap_path = canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_path);
        let uid = ThreadState::get_calling_uid();
        if !uid_has_write_access_to_path(uid, &idmap_path) {
            return Err(Self::binder_error(format!(
                "will not write to {}: calling uid {} lacks write access",
                idmap_path, uid
            )));
        }

        // Unlink existing idmap before recreating so existing mmaps in libandroidfw remain valid
        // and a failed creation leaves no stale overlay mapping behind.
        let _ = fs::remove_file(&idmap_path);

        let target = self
            .get_target_container(target_path)
            .map_err(|_| Self::binder_error(format!("failed to load target '{}'", target_path)))?;

        let ffi_constraints = Self::convert_constraints(constraints);
        let bytes = target
            .create_idmap_bytes(
                overlay_path,
                overlay_name,
                fulfilled_policies as u32,
                enforce_overlayable,
                &ffi_constraints,
            )
            .map_err(Self::binder_error)?;

        write_file_raii(&idmap_path, &bytes).map_err(Self::binder_error)?;
        Ok(Some(idmap_path))
    }
}

#[cfg(target_os = "android")]
impl Interface for Idmap2Service {}

#[cfg(target_os = "android")]
impl IIdmap2 for Idmap2Service {
    fn getIdmapPath(&self, overlay_apk_path: &str, _user_id: i32) -> binder::Result<String> {
        Ok(canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_apk_path))
    }

    fn removeIdmap(&self, overlay_apk_path: &str, _user_id: i32) -> binder::Result<bool> {
        let uid = ThreadState::get_calling_uid();
        let idmap_path = canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_apk_path);
        if !uid_has_write_access_to_path(uid, &idmap_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: calling uid {} lacks write access",
                idmap_path, uid
            )));
        }
        if let Err(e) = fs::remove_file(&idmap_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: {}",
                idmap_path, e
            )));
        }
        Ok(true)
    }

    fn verifyIdmap(
        &self,
        target_apk_path: &str,
        overlay_apk_path: &str,
        overlay_name: &str,
        fulfilled_policies: i32,
        enforce_overlayable: bool,
        _user_id: i32,
        constraints: &[OverlayConstraint],
    ) -> binder::Result<bool> {
        Ok(self.verify_idmap_inner(
            target_apk_path,
            overlay_apk_path,
            overlay_name,
            fulfilled_policies,
            enforce_overlayable,
            constraints,
        ))
    }

    fn createIdmap(
        &self,
        target_apk_path: &str,
        overlay_apk_path: &str,
        overlay_name: &str,
        fulfilled_policies: i32,
        enforce_overlayable: bool,
        _user_id: i32,
        constraints: &[OverlayConstraint],
    ) -> binder::Result<Option<String>> {
        self.create_idmap_inner(
            target_apk_path,
            overlay_apk_path,
            overlay_name,
            fulfilled_policies,
            enforce_overlayable,
            constraints,
        )
    }

    fn verifyOrCreateIdmaps(&self, params: &[IdmapParams]) -> binder::Result<Vec<String>> {
        let mut results = Vec::with_capacity(params.len());
        for p in params {
            if self.verify_idmap_inner(
                &p.targetPath,
                &p.overlayPath,
                &p.overlayName,
                p.fulfilledPolicies,
                p.enforceOverlayable,
                &p.constraints,
            ) {
                results.push(String::new());
                continue;
            }
            match self.create_idmap_inner(
                &p.targetPath,
                &p.overlayPath,
                &p.overlayName,
                p.fulfilledPolicies,
                p.enforceOverlayable,
                &p.constraints,
            ) {
                Ok(Some(path)) => results.push(path),
                _ => results.push("INVALID".to_string()),
            }
        }
        Ok(results)
    }

    fn createFabricatedOverlay(
        &self,
        overlay: &FabricatedOverlayInternal,
    ) -> binder::Result<Option<FabricatedOverlayInfo>> {
        if !neon_is_safe_filename_component(overlay.packageName.as_bytes())
            || !neon_is_safe_filename_component(overlay.overlayName.as_bytes())
        {
            return Err(Self::binder_error(format!(
                "invalid fabricated overlay name '{}:{}'",
                overlay.packageName, overlay.overlayName
            )));
        }

        let mut path = None;
        for _ in 0..MAX_FRRO_NAME_ATTEMPTS {
            let suffix = random_string_for_path(4);
            let file_name = format!(
                "{}-{}-{}.frro",
                overlay.packageName, overlay.overlayName, suffix
            );
            if file_name.len() > MAX_FRRO_FILENAME_LEN {
                return Err(Self::binder_error(format!(
                    "fabricated overlay file name '{}' longer than {} characters",
                    file_name, MAX_FRRO_FILENAME_LEN
                )));
            }
            let candidate = format!("{}/{}", IDMAP_CACHE_DIR, file_name);
            if !Path::new(&candidate).exists() {
                path = Some(candidate);
                break;
            }
        }
        let path = path.ok_or_else(|| {
            Self::binder_error("failed to allocate unique fabricated overlay filename")
        })?;

        let uid = ThreadState::get_calling_uid();
        if !uid_has_write_access_to_path(uid, &path) {
            return Err(Self::binder_error(format!(
                "will not write to {}: calling uid {} lacks write access",
                path, uid
            )));
        }

        let entries: Vec<FrroEntryInput<'_>> = overlay
            .entries
            .iter()
            .map(|e| FrroEntryInput {
                resource_name: e.resourceName.as_str(),
                data_type: e.dataType as u8,
                data_value: e.data as u32,
                string_data: e.stringData.as_deref(),
                binary_fd: e.binaryData.as_ref().map(|pfd| pfd.as_raw_fd()),
                binary_offset: e.binaryDataOffset,
                binary_size: e.binaryDataSize,
                configuration: e.configuration.as_deref(),
                is_nine_patch: e.isNinePatch,
            })
            .collect();

        let bytes = ffi::create_fabricated_overlay_bytes(
            &overlay.packageName,
            &overlay.overlayName,
            &overlay.targetPackageName,
            &overlay.targetOverlayable,
            &path,
            &entries,
        )
        .map_err(|e| {
            Self::binder_error(format!(
                "failed to serialize '{}:{}': {}",
                overlay.packageName, overlay.overlayName, e
            ))
        })?;

        write_file_raii(&path, &bytes).map_err(Self::binder_error)?;

        Ok(Some(FabricatedOverlayInfo {
            path,
            packageName: overlay.packageName.clone(),
            overlayName: overlay.overlayName.clone(),
            targetPackageName: overlay.targetPackageName.clone(),
            targetOverlayable: overlay.targetOverlayable.clone(),
        }))
    }

    fn deleteFabricatedOverlay(&self, overlay_path: &str) -> binder::Result<bool> {
        let uid = ThreadState::get_calling_uid();
        if !uid_has_write_access_to_path(uid, overlay_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: calling uid {} lacks write access",
                overlay_path, uid
            )));
        }
        let idmap_path = canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_path);
        if !uid_has_write_access_to_path(uid, &idmap_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: calling uid {} lacks write access",
                idmap_path, uid
            )));
        }
        if let Err(e) = fs::remove_file(overlay_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: {}",
                overlay_path, e
            )));
        }
        if let Err(e) = fs::remove_file(&idmap_path) {
            return Err(Self::binder_error(format!(
                "failed to unlink {}: {}",
                idmap_path, e
            )));
        }
        Ok(true)
    }

    fn acquireFabricatedOverlayIterator(&self) -> binder::Result<i32> {
        let mut state = self.frro_iter.lock().unwrap_or_else(|e| e.into_inner());
        if state.entries.is_some() {
            log::warn!("active frro iterator was not previously released");
        }
        let mut paths = Vec::new();
        if let Ok(rd) = fs::read_dir(IDMAP_CACHE_DIR) {
            for entry in rd.flatten() {
                let p = entry.path();
                if p.is_file() && is_fabricated_overlay(&p) {
                    paths.push(p);
                }
            }
        }
        state.entries = Some(paths.into_iter());
        state.id = if state.id == i32::MAX { 0 } else { state.id + 1 };
        Ok(state.id)
    }

    fn releaseFabricatedOverlayIterator(&self, iterator_id: i32) -> binder::Result<()> {
        let mut state = self.frro_iter.lock().unwrap_or_else(|e| e.into_inner());
        if state.entries.is_none() {
            log::warn!("no active frro iterator to release");
        } else if state.id != iterator_id {
            log::warn!("incorrect iterator id in a call to release");
        } else {
            state.entries = None;
        }
        Ok(())
    }

    fn nextFabricatedOverlayInfos(
        &self,
        iterator_id: i32,
    ) -> binder::Result<Vec<FabricatedOverlayInfo>> {
        let mut state = self.frro_iter.lock().unwrap_or_else(|e| e.into_inner());
        if state.entries.is_none() {
            return Err(Self::binder_error("no active frro iterator"));
        }
        if state.id != iterator_id {
            return Err(Self::binder_error("incorrect iterator id in a call to next"));
        }

        let iter = state.entries.as_mut().unwrap();
        let mut out = Vec::new();
        while out.len() < MAX_FRRO_ITER_BATCH {
            let Some(path) = iter.next() else {
                break;
            };
            let path_str = path.to_string_lossy().into_owned();
            match ffi::read_frro_manifest_info(&path_str) {
                Ok(info) => {
                    out.push(FabricatedOverlayInfo {
                        path: path_str,
                        packageName: info.package_name,
                        overlayName: info.overlay_name,
                        targetPackageName: info.target_package_name,
                        targetOverlayable: info.target_overlayable,
                    });
                }
                Err(e) => {
                    log::warn!("Failed to open '{}': {}", path_str, e);
                }
            }
        }
        Ok(out)
    }

    fn dumpIdmap(&self, overlay_apk_path: &str) -> binder::Result<String> {
        let idmap_path = canonical_idmap_path_for(IDMAP_CACHE_DIR, overlay_apk_path);
        let buf = read_file_raii(&idmap_path).map_err(Self::binder_error)?;
        let parsed = ParsedIdmapMeta::parse(&buf).map_err(Self::binder_error)?;
        match ffi::dump_idmap_formatted(&buf, false) {
            Ok(s) => Ok(s),
            Err(_) => Ok(parsed.format_pretty_fallback()),
        }
    }
}

/// Entrypoint for `idmap2d` daemon binary.
#[cfg(target_os = "android")]
pub fn run_daemon() {
    android_logger::init_once(
        android_logger::Config::default()
            .with_tag("idmap2d")
            .with_max_level(log::LevelFilter::Info),
    );
    log::info!("Starting Rust idmap2d (SM8735 NEON + HW CRC32/CRC32C)");

    let service = BnIdmap2::new_binder(Idmap2Service::new(), BinderFeatures::default());
    if let Err(e) = binder::add_service(SERVICE_NAME, service.as_binder()) {
        log::error!("Failed to register binder service '{}': {:?}", SERVICE_NAME, e);
        std::process::exit(1);
    }

    binder::ProcessState::start_thread_pool();
    binder::ProcessState::join_thread_pool();
    log::info!("Exiting");
}

#[cfg(not(target_os = "android"))]
pub fn run_daemon() {
    eprintln!("idmap2d is only supported on Android targets");
    std::process::exit(1);
}
