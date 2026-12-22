// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `idmap2` CLI implementation (`create`, `create-multiple`, `dump`,
//! `lookup`, `verify`, `scan`).

use std::fs;
use std::path::Path;
use std::process::ExitCode;

use crate::ffi::{self, TargetContainer};
use crate::fs_util::{
    canonical_idmap_path_for, is_fabricated_overlay, read_file_raii, uid_has_write_access_to_path,
    write_file_raii, IDMAP_CACHE_DIR,
};
use crate::idmap_format::{policy, IdmapHeader, ParsedIdmapMeta};
use crate::simd::hw_crc32;

const USAGE: &str = "usage: idmap2 [create|create-multiple|dump|lookup|verify|scan]";

pub fn run_cli() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    if args.len() <= 1 {
        eprintln!("{}", USAGE);
        return ExitCode::FAILURE;
    }

    let cmd = args[1].as_str();
    let rest = &args[2..];

    let result = match cmd {
        "create" => cmd_create(rest),
        "create-multiple" => cmd_create_multiple(rest),
        "dump" => cmd_dump(rest),
        "lookup" => cmd_lookup(rest),
        "verify" => cmd_verify(rest),
        "scan" => cmd_scan(rest),
        "-h" | "--help" => {
            println!("{}", USAGE);
            return ExitCode::SUCCESS;
        }
        other => {
            eprintln!("{}: command not found", other);
            eprintln!("{}", USAGE);
            return ExitCode::FAILURE;
        }
    };

    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(msg) => {
            eprintln!("error: {}", msg);
            ExitCode::FAILURE
        }
    }
}

fn next_opt_value<'a>(args: &'a [String], i: &mut usize, flag: &str) -> Result<&'a str, String> {
    if *i + 1 >= args.len() {
        return Err(format!("missing argument for option {}", flag));
    }
    *i += 1;
    Ok(args[*i].as_str())
}

fn resolve_policies(policies: &[String]) -> Result<u32, String> {
    let mut bitmask = policy::policies_to_bitmask(policies)?;
    if bitmask == 0 {
        bitmask |= policy::PUBLIC;
    }
    Ok(bitmask)
}

fn cmd_create(args: &[String]) -> Result<(), String> {
    let mut target_apk_path = None::<String>;
    let mut overlay_apk_path = None::<String>;
    let mut idmap_path = None::<String>;
    let mut overlay_name = String::new();
    let mut policies = Vec::<String>::new();
    let mut ignore_overlayable = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--target-apk-path" => {
                target_apk_path = Some(next_opt_value(args, &mut i, "--target-apk-path")?.into());
            }
            "--overlay-apk-path" => {
                overlay_apk_path =
                    Some(next_opt_value(args, &mut i, "--overlay-apk-path")?.into());
            }
            "--idmap-path" => {
                idmap_path = Some(next_opt_value(args, &mut i, "--idmap-path")?.into());
            }
            "--overlay-name" => {
                overlay_name = next_opt_value(args, &mut i, "--overlay-name")?.into();
            }
            "--policy" => {
                policies.push(next_opt_value(args, &mut i, "--policy")?.into());
            }
            "--ignore-overlayable" => {
                ignore_overlayable = true;
            }
            "-h" | "--help" => {
                println!(
                    "usage: idmap2 create --target-apk-path PATH --overlay-apk-path PATH \
                     --idmap-path PATH [--overlay-name NAME] [--policy POLICY] [--ignore-overlayable]"
                );
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    let target_apk_path = target_apk_path.ok_or("missing mandatory option --target-apk-path")?;
    let overlay_apk_path = overlay_apk_path.ok_or("missing mandatory option --overlay-apk-path")?;
    let idmap_path = idmap_path.ok_or("missing mandatory option --idmap-path")?;

    let uid = unsafe { libc::getuid() };
    if !uid_has_write_access_to_path(uid, &idmap_path) {
        return Err(format!(
            "uid {} does not have write access to {}",
            uid, idmap_path
        ));
    }

    let fulfilled_policies = resolve_policies(&policies)?;
    let target = TargetContainer::load(&target_apk_path)
        .map_err(|_| format!("failed to load target '{}'", target_apk_path))?;

    let bytes = target
        .create_idmap_bytes(
            &overlay_apk_path,
            &overlay_name,
            fulfilled_policies,
            !ignore_overlayable,
            &[],
        )
        .map_err(|e| format!("failed to create idmap: {}", e))?;

    write_file_raii(&idmap_path, &bytes)
}

fn verify_existing_idmap(
    idmap_path: &str,
    target: &TargetContainer,
    target_path: &str,
    overlay_path: &str,
    overlay_name: &str,
    fulfilled_policies: u32,
    enforce_overlayable: bool,
) -> Result<(), String> {
    let buf = read_file_raii(idmap_path)?;
    let (header, _, _) = IdmapHeader::parse_header_and_constraints(&buf)?;
    let target_crc = target.get_crc()?;
    let overlay_crc = ffi::get_overlay_crc(overlay_path)?;
    header.is_up_to_date(
        target_path,
        overlay_path,
        overlay_name,
        target_crc,
        overlay_crc,
        fulfilled_policies,
        enforce_overlayable,
    )
}

fn cmd_create_multiple(args: &[String]) -> Result<(), String> {
    let mut target_apk_path = None::<String>;
    let mut idmap_dir = IDMAP_CACHE_DIR.to_string();
    let mut overlay_apk_paths = Vec::<String>::new();
    let mut policies = Vec::<String>::new();
    let mut ignore_overlayable = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--target-apk-path" => {
                target_apk_path = Some(next_opt_value(args, &mut i, "--target-apk-path")?.into());
            }
            "--overlay-apk-path" => {
                overlay_apk_paths
                    .push(next_opt_value(args, &mut i, "--overlay-apk-path")?.into());
            }
            "--idmap-dir" => {
                idmap_dir = next_opt_value(args, &mut i, "--idmap-dir")?.into();
            }
            "--policy" => {
                policies.push(next_opt_value(args, &mut i, "--policy")?.into());
            }
            "--ignore-overlayable" => {
                ignore_overlayable = true;
            }
            "-h" | "--help" => {
                println!(
                    "usage: idmap2 create-multiple --target-apk-path PATH \
                     --overlay-apk-path PATH [--idmap-dir DIR] [--policy POLICY] [--ignore-overlayable]"
                );
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    let target_apk_path = target_apk_path.ok_or("missing mandatory option --target-apk-path")?;
    if overlay_apk_paths.is_empty() {
        return Err("missing mandatory option --overlay-apk-path".to_string());
    }

    let fulfilled_policies = resolve_policies(&policies)?;
    let target = TargetContainer::load(&target_apk_path)
        .map_err(|_| format!("failed to load target '{}'", target_apk_path))?;

    let uid = unsafe { libc::getuid() };
    let mut out_paths = Vec::with_capacity(overlay_apk_paths.len());

    for overlay_apk_path in &overlay_apk_paths {
        let idmap_path = canonical_idmap_path_for(&idmap_dir, overlay_apk_path);
        if !uid_has_write_access_to_path(uid, &idmap_path) {
            eprintln!("warning: uid {} does not have write access to {}", uid, idmap_path);
            continue;
        }

        let up_to_date = verify_existing_idmap(
            &idmap_path,
            &target,
            &target_apk_path,
            overlay_apk_path,
            "",
            fulfilled_policies,
            !ignore_overlayable,
        )
        .is_ok();

        if !up_to_date {
            match target.create_idmap_bytes(
                overlay_apk_path,
                "",
                fulfilled_policies,
                !ignore_overlayable,
                &[],
            ) {
                Ok(bytes) => {
                    if let Err(e) = write_file_raii(&idmap_path, &bytes) {
                        eprintln!("warning: {}", e);
                        continue;
                    }
                }
                Err(e) => {
                    eprintln!("warning: failed to create idmap for '{}': {}", overlay_apk_path, e);
                    continue;
                }
            }
        }
        out_paths.push(idmap_path);
    }

    for p in out_paths {
        println!("{}", p);
    }
    Ok(())
}

fn cmd_dump(args: &[String]) -> Result<(), String> {
    let mut idmap_path = None::<String>;
    let mut verbose = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--idmap-path" => {
                idmap_path = Some(next_opt_value(args, &mut i, "--idmap-path")?.into());
            }
            "--verbose" => {
                verbose = true;
            }
            "-h" | "--help" => {
                println!("usage: idmap2 dump --idmap-path PATH [--verbose]");
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    let idmap_path = idmap_path.ok_or("missing mandatory option --idmap-path")?;
    let buf = read_file_raii(&idmap_path).map_err(|e| format!("failed to load idmap: {}", e))?;

    // Pure-Rust bounds-checked header/padding validation first.
    let parsed =
        ParsedIdmapMeta::parse(&buf).map_err(|e| format!("failed to load idmap: {}", e))?;

    // Full APK-resolved dump via FFI, falling back to pure-Rust pretty dump if needed.
    match ffi::dump_idmap_formatted(&buf, verbose) {
        Ok(text) => print!("{}", text),
        Err(_) if !verbose => print!("{}", parsed.format_pretty_fallback()),
        Err(e) => return Err(format!("failed to load idmap: {}", e)),
    }
    Ok(())
}

fn cmd_lookup(args: &[String]) -> Result<(), String> {
    let mut idmap_paths = Vec::<String>::new();
    let mut config_str = None::<String>;
    let mut resid_str = None::<String>;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--idmap-path" => {
                idmap_paths.push(next_opt_value(args, &mut i, "--idmap-path")?.into());
            }
            "--config" => {
                config_str = Some(next_opt_value(args, &mut i, "--config")?.into());
            }
            "--resid" => {
                resid_str = Some(next_opt_value(args, &mut i, "--resid")?.into());
            }
            "-h" | "--help" => {
                println!(
                    "usage: idmap2 lookup --idmap-path PATH [--idmap-path PATH ...] \
                     --config CONFIG --resid RESID"
                );
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    if idmap_paths.is_empty() {
        return Err("missing mandatory option --idmap-path".to_string());
    }
    let config_str = config_str.ok_or("missing mandatory option --config")?;
    let resid_str = resid_str.ok_or("missing mandatory option --resid")?;

    let val = ffi::lookup_resource(&idmap_paths, &config_str, &resid_str)?;
    println!("{}", val);
    Ok(())
}

fn cmd_verify(args: &[String]) -> Result<(), String> {
    let mut idmap_path = None::<String>;
    let mut target_apk_path = None::<String>;
    let mut overlay_apk_path = None::<String>;
    let mut overlay_name = String::new();
    let mut policies = Vec::<String>::new();
    let mut ignore_overlayable = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--idmap-path" => {
                idmap_path = Some(next_opt_value(args, &mut i, "--idmap-path")?.into());
            }
            "--target-apk-path" => {
                target_apk_path = Some(next_opt_value(args, &mut i, "--target-apk-path")?.into());
            }
            "--overlay-apk-path" => {
                overlay_apk_path =
                    Some(next_opt_value(args, &mut i, "--overlay-apk-path")?.into());
            }
            "--overlay-name" => {
                overlay_name = next_opt_value(args, &mut i, "--overlay-name")?.into();
            }
            "--policy" => {
                policies.push(next_opt_value(args, &mut i, "--policy")?.into());
            }
            "--ignore-overlayable" => {
                ignore_overlayable = true;
            }
            "-h" | "--help" => {
                println!(
                    "usage: idmap2 verify --idmap-path PATH --target-apk-path PATH \
                     --overlay-apk-path PATH [--overlay-name NAME] [--policy POLICY] [--ignore-overlayable]"
                );
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    let idmap_path = idmap_path.ok_or("missing mandatory option --idmap-path")?;
    let target_apk_path = target_apk_path.ok_or("missing mandatory option --target-apk-path")?;
    let overlay_apk_path = overlay_apk_path.ok_or("missing mandatory option --overlay-apk-path")?;
    let fulfilled_policies = resolve_policies(&policies)?;

    let target = TargetContainer::load(&target_apk_path)
        .map_err(|_| format!("failed to load target '{}'", target_apk_path))?;

    verify_existing_idmap(
        &idmap_path,
        &target,
        &target_apk_path,
        &overlay_apk_path,
        &overlay_name,
        fulfilled_policies,
        !ignore_overlayable,
    )
    .map_err(|e| format!("idmap not up to date: {}", e))
}

fn cmd_scan(args: &[String]) -> Result<(), String> {
    let mut scan_dir = IDMAP_CACHE_DIR.to_string();
    let mut recursive = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            flag @ ("--idmap-dir" | "--overlay-directory") => {
                scan_dir = next_opt_value(args, &mut i, flag)?.into();
            }
            "--recursive" => {
                recursive = true;
            }
            "-h" | "--help" => {
                println!("usage: idmap2 scan [--idmap-dir DIR] [--recursive]");
                return Ok(());
            }
            unknown => return Err(format!("unknown option '{}'", unknown)),
        }
        i += 1;
    }

    fn walk(dir: &Path, recursive: bool) -> Result<(), String> {
        let entries = fs::read_dir(dir)
            .map_err(|e| format!("failed to scan '{}': {}", dir.display(), e))?;
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                if recursive {
                    walk(&path, true)?;
                }
                continue;
            }
            let path_str = path.to_string_lossy();
            if path_str.ends_with("@idmap") {
                if let Ok(buf) = read_file_raii(&path_str) {
                    let file_crc = hw_crc32(0, &buf);
                    match IdmapHeader::parse_header_and_constraints(&buf) {
                        Ok((hdr, _, _)) => {
                            println!(
                                "idmap {} target={} overlay={} policies={} crc=0x{:08x}",
                                path_str,
                                hdr.target_path,
                                hdr.overlay_path,
                                policy::bitmask_to_debug_string(hdr.fulfilled_policies),
                                file_crc
                            );
                        }
                        Err(e) => {
                            eprintln!("invalid idmap {}: {}", path_str, e);
                        }
                    }
                }
            } else if is_fabricated_overlay(&path) {
                if let Ok(info) = ffi::read_frro_manifest_info(&path_str) {
                    println!(
                        "frro {} pkg={} name={} target={}",
                        path_str, info.package_name, info.overlay_name, info.target_package_name
                    );
                }
            }
        }
        Ok(())
    }

    walk(Path::new(&scan_dir), recursive)
}
