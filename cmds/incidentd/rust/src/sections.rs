// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Built-in section catalog (from `incident.proto`), dynamic `BringYourOwnSection`
//! registry, and RAII-FD timeout-bounded section execution.

use std::ffi::CString;
use std::fs::File;
use std::io::Read;
use std::os::fd::{AsRawFd, OwnedFd};
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use binder::binder_impl::{IBinderInternal, FIRST_CALL_TRANSACTION, FLAG_ONEWAY};
use binder::{ParcelFileDescriptor, SpIBinder};

use crate::privacy::{
    sanitize_text_dump_in_place, PrivacyNode, PRIVACY_POLICY_AUTOMATIC, PRIVACY_POLICY_EXPLICIT,
    PRIVACY_POLICY_LOCAL,
};
use crate::proto::write_bytes_field;
use crate::work_dir::create_cloexec_pipe;

pub const DEFAULT_SECTION_TIMEOUT_MS: u64 = 30_000;
pub const FILE_SECTION_TIMEOUT_MS: u64 = 5_000;
/// Matches `FdBuffer.cpp` 96 MiB cap so no runaway section OOMs `incidentd`.
pub const MAX_SECTION_BUFFER_BYTES: usize = 96 * 1024 * 1024;

/// Sections skipped by `reportIncidentToDumpstate` (already captured in bugreport).
pub const SKIPPED_DUMPSTATE_SECTIONS: &[i32] = &[
    1100, 1101, 1102, 1103, 1104, 1105, 1106, 1107, 1108, // Logs
    1200, 1201, 1202, // Native, hal, java traces
    3000, 3001, 3002, 3003, 3004, 3005, 3006, 3007, 3008, 3009, 3010, 3011, 3012, 3013, 3014,
    3015, 3016, 3017, 3018, 3019, 3020, 3021, 3022, 3023, 3024, 3027, 3028, 3029, 3030, 3031,
    3032, 3033, 3034, 3035, 3036, 3037, 3038, 3039, 3040, 3041, 3042, 3043, 3044, 3045, 3046,
    3047, 3048, 3049, 3050, 3051, 3052, 3053, 4000, 4001,
];

#[inline]
pub const fn section_requires_specific_mention(section_id: i32) -> bool {
    matches!(section_id, 3025 | 3026)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SectionKind {
    File,
    GZip,
    Command,
    Dumpsys,
    TextDumpsys,
    Log,
    Tombstone,
}

#[derive(Debug, Clone, Copy)]
pub struct SectionDef {
    pub id: i32,
    pub name: &'static str,
    pub kind: SectionKind,
    pub args: &'static str,
    pub default_policy: u8,
    pub userdebug_only: bool,
    pub timeout_ms: u64,
}

/// Complete built-in section table mirroring `frameworks/base/core/proto/android/os/incident.proto`.
pub const SECTION_CATALOG: &[SectionDef] = &[
    SectionDef { id: 1000, name: "system_properties", kind: SectionKind::Command, args: "getprop", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1002, name: "kernel_version", kind: SectionKind::File, args: "/proc/version", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 1100, name: "event_log_tag_map", kind: SectionKind::File, args: "/system/etc/event-log-tags", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 1101, name: "main_logs", kind: SectionKind::Log, args: "main", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1102, name: "radio_logs", kind: SectionKind::Log, args: "radio", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1103, name: "events_logs", kind: SectionKind::Log, args: "events", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1104, name: "system_logs", kind: SectionKind::Log, args: "system", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1105, name: "crash_logs", kind: SectionKind::Log, args: "crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1106, name: "stats_logs", kind: SectionKind::Log, args: "stats", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1107, name: "security_logs", kind: SectionKind::Log, args: "security", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1108, name: "kernel_logs", kind: SectionKind::Log, args: "kernel", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1109, name: "last_main_logs", kind: SectionKind::Log, args: "main -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1110, name: "last_radio_logs", kind: SectionKind::Log, args: "radio -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1111, name: "last_events_logs", kind: SectionKind::Log, args: "events -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1112, name: "last_system_logs", kind: SectionKind::Log, args: "system -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1113, name: "last_crash_logs", kind: SectionKind::Log, args: "crash -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1114, name: "last_stats_logs", kind: SectionKind::Log, args: "stats -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1115, name: "last_security_logs", kind: SectionKind::Log, args: "security -L", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1116, name: "persisted_logs", kind: SectionKind::Command, args: "/system/bin/sh /system/bin/incident-helper-cmd -l run persisted_logs --limit 10MB", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 1200, name: "native_traces", kind: SectionKind::Tombstone, args: "native", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: 120_000 },
    SectionDef { id: 1201, name: "hal_traces", kind: SectionKind::Tombstone, args: "hal", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: 120_000 },
    SectionDef { id: 1202, name: "java_traces", kind: SectionKind::Tombstone, args: "java", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: 120_000 },
    SectionDef { id: 2001, name: "page_type_info", kind: SectionKind::File, args: "/proc/pagetypeinfo", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 2002, name: "kernel_wake_sources", kind: SectionKind::File, args: "/d/wakeup_sources", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 2003, name: "cpu_info", kind: SectionKind::Command, args: "top -b -n 1 -H -s 6 -o pid,tid,user,pr,ni,%cpu,s,virt,res,pcy,cmd,name", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 2004, name: "cpu_freq", kind: SectionKind::File, args: "/sys/devices/system/cpu/cpufreq/all_time_in_state", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 2005, name: "processes_and_threads", kind: SectionKind::Command, args: "ps -A -T -Z -O pri,nice,rtprio,sched,pcy,time", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 2006, name: "battery_type", kind: SectionKind::File, args: "/sys/class/power_supply/bms/battery_type", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 2007, name: "last_kmsg", kind: SectionKind::GZip, args: "/sys/fs/pstore/console-ramoops /sys/fs/pstore/console-ramoops-0 /proc/last_kmsg", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 3000, name: "fingerprint", kind: SectionKind::Dumpsys, args: "fingerprint --proto --incident", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3002, name: "settings", kind: SectionKind::Dumpsys, args: "settings --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3004, name: "notification", kind: SectionKind::Dumpsys, args: "notification --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3005, name: "batterystats", kind: SectionKind::Dumpsys, args: "batterystats --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3006, name: "battery", kind: SectionKind::Dumpsys, args: "battery --proto", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3007, name: "diskstats", kind: SectionKind::Dumpsys, args: "diskstats --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3008, name: "package", kind: SectionKind::Dumpsys, args: "package --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3009, name: "power", kind: SectionKind::Dumpsys, args: "power --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3010, name: "print", kind: SectionKind::Dumpsys, args: "print --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3011, name: "procstats", kind: SectionKind::Dumpsys, args: "procstats --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3012, name: "activities", kind: SectionKind::Dumpsys, args: "activity --proto activities", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3013, name: "broadcasts", kind: SectionKind::Dumpsys, args: "activity --proto broadcasts", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3014, name: "amservices", kind: SectionKind::Dumpsys, args: "activity --proto service", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3015, name: "amprocesses", kind: SectionKind::Dumpsys, args: "activity --proto processes", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3016, name: "alarm", kind: SectionKind::Dumpsys, args: "alarm --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3017, name: "window", kind: SectionKind::Dumpsys, args: "window --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3018, name: "meminfo", kind: SectionKind::Dumpsys, args: "meminfo -a --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3019, name: "graphicsstats", kind: SectionKind::Dumpsys, args: "graphicsstats --proto", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3020, name: "jobscheduler", kind: SectionKind::Dumpsys, args: "jobscheduler --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3021, name: "usb", kind: SectionKind::Dumpsys, args: "usb --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3022, name: "battery_history", kind: SectionKind::Dumpsys, args: "batterystats --proto --history", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: true, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3023, name: "stats_data", kind: SectionKind::Dumpsys, args: "stats --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: true, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3025, name: "restricted_images", kind: SectionKind::Dumpsys, args: "incidentcompanion --restricted_image", default_policy: PRIVACY_POLICY_LOCAL, userdebug_only: true, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3026, name: "system_trace", kind: SectionKind::File, args: "/data/misc/perfetto-traces/incident-trace", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: FILE_SECTION_TIMEOUT_MS },
    SectionDef { id: 3027, name: "dropbox_data_app_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto data_app_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3028, name: "dropbox_data_app_anr", kind: SectionKind::Dumpsys, args: "dropbox --proto data_app_anr", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3029, name: "dropbox_data_app_native_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto data_app_native_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3030, name: "dropbox_data_app_strictmode", kind: SectionKind::Dumpsys, args: "dropbox --proto data_app_strictmode", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3031, name: "dropbox_data_app_wtf", kind: SectionKind::Dumpsys, args: "dropbox --proto data_app_wtf", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3032, name: "dropbox_system_app_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto system_app_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3033, name: "dropbox_system_app_anr", kind: SectionKind::Dumpsys, args: "dropbox --proto system_app_anr", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3034, name: "dropbox_system_app_native_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto system_app_native_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3035, name: "dropbox_system_app_strictmode", kind: SectionKind::Dumpsys, args: "dropbox --proto system_app_strictmode", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3036, name: "dropbox_system_app_wtf", kind: SectionKind::Dumpsys, args: "dropbox --proto system_app_wtf", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3037, name: "dropbox_system_server_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3038, name: "dropbox_system_server_anr", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_anr", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3039, name: "dropbox_system_server_native_crash", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_native_crash", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3040, name: "dropbox_system_server_lowmem", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_lowmem", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3041, name: "dropbox_system_server_strictmode", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_strictmode", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3042, name: "dropbox_system_server_watchdog", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_watchdog", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3043, name: "dropbox_system_server_wtf", kind: SectionKind::Dumpsys, args: "dropbox --proto system_server_wtf", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3044, name: "dropbox_system_recovery_log", kind: SectionKind::Dumpsys, args: "dropbox --proto SYSTEM_RECOVERY_LOG", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3045, name: "dropbox_system_tombstone", kind: SectionKind::Dumpsys, args: "dropbox --proto SYSTEM_TOMBSTONE", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3046, name: "dropbox_subsystem_restart", kind: SectionKind::Dumpsys, args: "dropbox --proto SubsystemRestart", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3047, name: "process_cpu_usage", kind: SectionKind::Dumpsys, args: "cpuinfo --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3049, name: "ip_connectivity_metrics", kind: SectionKind::Dumpsys, args: "connmetrics --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3051, name: "context_hub", kind: SectionKind::Dumpsys, args: "contexthub --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3052, name: "nfc_service", kind: SectionKind::Dumpsys, args: "nfc --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3053, name: "sensor_service", kind: SectionKind::Dumpsys, args: "sensorservice --proto", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3054, name: "powerstats_meter", kind: SectionKind::Dumpsys, args: "powerstats --proto meter", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3055, name: "powerstats_model", kind: SectionKind::Dumpsys, args: "powerstats --proto model", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 3056, name: "powerstats_residency", kind: SectionKind::Dumpsys, args: "powerstats --proto residency", default_policy: PRIVACY_POLICY_AUTOMATIC, userdebug_only: false, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 4000, name: "textdump_wifi", kind: SectionKind::TextDumpsys, args: "wifi", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: true, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
    SectionDef { id: 4001, name: "textdump_bluetooth", kind: SectionKind::TextDumpsys, args: "bluetooth_manager", default_policy: PRIVACY_POLICY_EXPLICIT, userdebug_only: true, timeout_ms: DEFAULT_SECTION_TIMEOUT_MS },
];

pub fn lookup_section(id: i32) -> Option<&'static SectionDef> {
    SECTION_CATALOG
        .binary_search_by_key(&id, |s| s.id)
        .ok()
        .map(|idx| &SECTION_CATALOG[idx])
}

pub fn get_privacy_of_section(id: i32) -> PrivacyNode {
    let policy = lookup_section(id)
        .map(|s| s.default_policy)
        .unwrap_or(PRIVACY_POLICY_EXPLICIT);
    PrivacyNode {
        field_id: id.max(0) as u32,
        field_type: 11, // TYPE_MESSAGE
        policy,
        children: &[],
    }
}

/// Upper bound on dynamically registered sections to prevent unbounded Binder/memory growth.
pub const MAX_REGISTERED_SECTIONS: usize = 256;

/// Dynamically registered section via `IIncidentManager::registerSection`.
#[derive(Clone)]
pub struct RegisteredSection {
    pub id: i32,
    pub name: String,
    pub uid: u32,
    pub callback: SpIBinder,
}

pub struct RegisteredSections {
    entries: Mutex<Vec<RegisteredSection>>,
}

impl RegisteredSections {
    pub fn new() -> Self {
        Self {
            entries: Mutex::new(Vec::new()),
        }
    }

    pub fn register(&self, id: i32, name: String, uid: u32, callback: SpIBinder) -> Result<(), &'static str> {
        let mut g = self.entries.lock().unwrap();
        if let Some(existing) = g.iter_mut().find(|s| s.id == id) {
            if existing.uid != uid {
                return Err("calling uid does not match existing section owner");
            }
            existing.name = name;
            existing.callback = callback;
            return Ok(());
        }
        if g.len() >= MAX_REGISTERED_SECTIONS {
            return Err("maximum registered section limit reached");
        }
        g.push(RegisteredSection {
            id,
            name,
            uid,
            callback,
        });
        Ok(())
    }

    pub fn unregister(&self, id: i32, uid: u32) -> Result<(), &'static str> {
        let mut g = self.entries.lock().unwrap();
        if let Some(pos) = g.iter().position(|s| s.id == id) {
            if g[pos].uid != uid {
                return Err("calling uid does not match section owner");
            }
            g.remove(pos);
            return Ok(());
        }
        Err("section not found")
    }

    pub fn snapshot(&self) -> Vec<RegisteredSection> {
        self.entries.lock().unwrap().clone()
    }
}

#[derive(Debug, Default)]
pub struct SectionExecResult {
    pub data: Vec<u8>,
    pub success: bool,
    pub timed_out: bool,
    pub is_truncated: bool,
    pub dump_duration_ms: i64,
    pub error_msg: String,
}

/// Reads from `read_fd` with `poll()` timeout and hard `MAX_SECTION_BUFFER_BYTES` cap.
fn read_fd_with_timeout(read_fd: OwnedFd, timeout_ms: u64) -> (Vec<u8>, bool, bool) {
    let raw = read_fd.as_raw_fd();
    unsafe {
        let flags = libc::fcntl(raw, libc::F_GETFL);
        if flags >= 0 {
            libc::fcntl(raw, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }

    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let mut buf = Vec::new();
    let mut chunk = [0u8; 16 * 1024];
    let mut timed_out = false;
    let mut truncated = false;

    loop {
        let now = Instant::now();
        if now >= deadline {
            timed_out = true;
            break;
        }
        let rem_ms = (deadline - now).as_millis().min(i32::MAX as u128) as i32;
        let mut pfd = libc::pollfd {
            fd: raw,
            events: libc::POLLIN,
            revents: 0,
        };
        let prc = unsafe { libc::poll(&mut pfd, 1, rem_ms) };
        if prc < 0 {
            let err = std::io::Error::last_os_error();
            if err.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            break;
        }
        if prc == 0 {
            timed_out = true;
            break;
        }

        let n = unsafe {
            libc::read(
                raw,
                chunk.as_mut_ptr() as *mut libc::c_void,
                chunk.len(),
            )
        };
        if n > 0 {
            let n = n as usize;
            let space = MAX_SECTION_BUFFER_BYTES.saturating_sub(buf.len());
            if space == 0 {
                truncated = true;
                break;
            }
            let take = n.min(space);
            buf.extend_from_slice(&chunk[..take]);
            if take < n {
                truncated = true;
                break;
            }
        } else if n == 0 {
            break;
        } else {
            let err = std::io::Error::last_os_error();
            if err.kind() == std::io::ErrorKind::WouldBlock
                || err.kind() == std::io::ErrorKind::Interrupted
            {
                if (pfd.revents & (libc::POLLHUP | libc::POLLERR)) != 0 {
                    break;
                }
                continue;
            }
            break;
        }
    }

    (buf, timed_out, truncated)
}

fn execute_dumpsys(service_and_args: &str, text_wrap: bool, timeout_ms: u64) -> SectionExecResult {
    let start = Instant::now();
    let mut parts = service_and_args.split_whitespace();
    let Some(svc_name) = parts.next() else {
        return SectionExecResult {
            error_msg: "empty dumpsys service".into(),
            ..Default::default()
        };
    };
    let args: Vec<String> = parts.map(|s| s.to_string()).collect();

    let Some(mut binder) = binder::check_service(svc_name) else {
        return SectionExecResult {
            success: false,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            error_msg: format!("service {svc_name} not found"),
            ..Default::default()
        };
    };

    let Ok((read_fd, write_fd)) = create_cloexec_pipe() else {
        return SectionExecResult {
            error_msg: "pipe2 failed".into(),
            ..Default::default()
        };
    };

    std::thread::spawn(move || {
        let f = File::from(write_fd);
        let arg_refs: Vec<&str> = args.iter().map(|s| s.as_str()).collect();
        let _ = binder.dump(&f, &arg_refs);
    });

    let (mut raw, timed_out, is_truncated) = read_fd_with_timeout(read_fd, timeout_ms);
    if text_wrap && !raw.is_empty() {
        sanitize_text_dump_in_place(&mut raw);
        let mut wrapped = Vec::with_capacity(raw.len() + 16);
        // TextDumpProto { optional string command = 1; optional string content = 2; }
        write_bytes_field(&mut wrapped, 1, service_and_args.as_bytes());
        write_bytes_field(&mut wrapped, 2, &raw);
        raw = wrapped;
    }

    SectionExecResult {
        data: raw,
        success: !timed_out,
        timed_out,
        is_truncated,
        dump_duration_ms: start.elapsed().as_millis() as i64,
        error_msg: if timed_out {
            format!("dumpsys {svc_name} timed out")
        } else {
            String::new()
        },
    }
}

fn execute_command(cmdline: &str, timeout_ms: u64) -> SectionExecResult {
    let start = Instant::now();
    let parts: Vec<&str> = cmdline.split_whitespace().collect();
    if parts.is_empty() {
        return SectionExecResult::default();
    }
    let Ok((read_fd, write_fd)) = create_cloexec_pipe() else {
        return SectionExecResult {
            error_msg: "pipe2 failed".into(),
            ..Default::default()
        };
    };
    let stdout_file = File::from(write_fd);
    let child_res = Command::new(parts[0])
        .args(&parts[1..])
        .stdin(Stdio::null())
        .stdout(Stdio::from(stdout_file))
        .stderr(Stdio::null())
        .spawn();

    let Ok(mut child) = child_res else {
        return SectionExecResult {
            success: false,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            error_msg: format!("failed to spawn {}", parts[0]),
            ..Default::default()
        };
    };

    let (data, timed_out, is_truncated) = read_fd_with_timeout(read_fd, timeout_ms);
    if timed_out || is_truncated {
        let _ = child.kill();
    }
    let _ = child.wait();

    SectionExecResult {
        data,
        success: !timed_out,
        timed_out,
        is_truncated,
        dump_duration_ms: start.elapsed().as_millis() as i64,
        error_msg: if timed_out {
            format!("command {} timed out", parts[0])
        } else {
            String::new()
        },
    }
}

fn execute_file(path: &str) -> SectionExecResult {
    let start = Instant::now();
    let Ok(mut f) = File::open(path) else {
        // Missing optional /proc or /sys file is non-fatal in incidentd.
        return SectionExecResult {
            success: true,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            ..Default::default()
        };
    };
    let mut data = Vec::new();
    let mut limited = f.by_ref().take((MAX_SECTION_BUFFER_BYTES + 1) as u64);
    let _ = limited.read_to_end(&mut data);
    let is_truncated = data.len() > MAX_SECTION_BUFFER_BYTES;
    if is_truncated {
        data.truncate(MAX_SECTION_BUFFER_BYTES);
    }
    SectionExecResult {
        data,
        success: true,
        timed_out: false,
        is_truncated,
        dump_duration_ms: start.elapsed().as_millis() as i64,
        error_msg: String::new(),
    }
}

fn execute_gzip_file(paths: &str, timeout_ms: u64) -> SectionExecResult {
    let start = Instant::now();
    let chosen = paths.split_whitespace().find(|p| Path::new(p).exists());
    let Some(path) = chosen else {
        return SectionExecResult {
            success: true,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            ..Default::default()
        };
    };
    let Ok(src_file) = File::open(path) else {
        return SectionExecResult {
            success: true,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            ..Default::default()
        };
    };
    let Ok((read_fd, write_fd)) = create_cloexec_pipe() else {
        return SectionExecResult {
            error_msg: "pipe2 failed".into(),
            ..Default::default()
        };
    };
    let stdout_file = File::from(write_fd);
    let Ok(mut child) = Command::new("/system/bin/gzip")
        .stdin(Stdio::from(src_file))
        .stdout(Stdio::from(stdout_file))
        .stderr(Stdio::null())
        .spawn()
    else {
        return execute_file(path);
    };

    let (gz_bytes, timed_out, is_truncated) = read_fd_with_timeout(read_fd, timeout_ms);
    if timed_out || is_truncated {
        let _ = child.kill();
    }
    let _ = child.wait();

    // GZippedFileProto { optional string filename = 1; optional bytes gzipped_data = 2; }
    let mut wrapped = Vec::with_capacity(path.len() + gz_bytes.len() + 16);
    write_bytes_field(&mut wrapped, 1, path.as_bytes());
    write_bytes_field(&mut wrapped, 2, &gz_bytes);

    SectionExecResult {
        data: wrapped,
        success: !timed_out,
        timed_out,
        is_truncated,
        dump_duration_ms: start.elapsed().as_millis() as i64,
        error_msg: String::new(),
    }
}

fn execute_log(log_args: &str, timeout_ms: u64) -> SectionExecResult {
    let parts: Vec<&str> = log_args.split_whitespace().collect();
    if parts.is_empty() {
        return SectionExecResult::default();
    }
    let mut cmd = format!("/system/bin/logcat -d -b {}", parts[0]);
    for extra in &parts[1..] {
        cmd.push(' ');
        cmd.push_str(extra);
    }
    execute_command(&cmd, timeout_ms)
}

/// Executes a built-in section from `SECTION_CATALOG`.
pub fn execute_builtin_section(def: &SectionDef) -> SectionExecResult {
    match def.kind {
        SectionKind::File => execute_file(def.args),
        SectionKind::GZip => execute_gzip_file(def.args, def.timeout_ms),
        SectionKind::Command => execute_command(def.args, def.timeout_ms),
        SectionKind::Dumpsys => execute_dumpsys(def.args, false, def.timeout_ms),
        SectionKind::TextDumpsys => execute_dumpsys(def.args, true, def.timeout_ms),
        SectionKind::Log => execute_log(def.args, def.timeout_ms),
        SectionKind::Tombstone => SectionExecResult {
            success: true,
            ..Default::default()
        },
    }
}

/// Executes a dynamically registered `IIncidentDumpCallback` section via Binder.
pub fn execute_registered_section(sec: &RegisteredSection) -> SectionExecResult {
    let start = Instant::now();
    let Ok((read_fd, write_fd)) = create_cloexec_pipe() else {
        return SectionExecResult {
            error_msg: "pipe2 failed".into(),
            ..Default::default()
        };
    };

    let pfd = ParcelFileDescriptor::new(write_fd);
    let tx_res = sec
        .callback
        .transact(FIRST_CALL_TRANSACTION, FLAG_ONEWAY, |mut parcel| {
            parcel.write(&pfd)
        });
    // Drop our write end immediately after sending via Binder so EOF arrives when callee closes it.
    drop(pfd);

    if tx_res.is_err() {
        return SectionExecResult {
            success: false,
            dump_duration_ms: start.elapsed().as_millis() as i64,
            error_msg: format!("onDumpSection binder call failed for section {}", sec.id),
            ..Default::default()
        };
    }

    let (data, timed_out, is_truncated) = read_fd_with_timeout(read_fd, DEFAULT_SECTION_TIMEOUT_MS);
    SectionExecResult {
        data,
        success: !timed_out,
        timed_out,
        is_truncated,
        dump_duration_ms: start.elapsed().as_millis() as i64,
        error_msg: if timed_out {
            format!("registered section {} timed out", sec.id)
        } else {
            String::new()
        },
    }
}

/// Checks if the current build is userdebug or eng (`ro.debuggable == "1"`).
pub fn is_debuggable_build() -> bool {
    extern "C" {
        fn __system_property_get(name: *const libc::c_char, value: *mut libc::c_char) -> libc::c_int;
    }
    let Ok(key) = CString::new("ro.debuggable") else {
        return false;
    };
    let mut buf = [0u8; 96];
    let len = unsafe { __system_property_get(key.as_ptr(), buf.as_mut_ptr() as *mut libc::c_char) };
    len == 1 && buf[0] == b'1'
}
