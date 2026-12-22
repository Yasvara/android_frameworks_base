// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `incidentd` (`android.os.IIncidentManager`, service name `"incident"`)
//! for Yasvara OS on SM8735 (ARMv9.2 Cortex-A720 NEON + ARMv8.1 HW CRC32C, zero SVE/SVE2).

pub mod args;
pub mod broadcaster;
pub mod privacy;
pub mod proto;
pub mod reporter;
pub mod sections;
pub mod simd;
pub mod throttler;
pub mod work_dir;

use std::ffi::CStr;
use std::io::{Read, Write};
use std::os::fd::OwnedFd;
use std::sync::atomic::Ordering;
use std::sync::{Arc, OnceLock};

use android_os_permissions_aidl::aidl::android::os::IPermissionController::IPermissionController;
use binder::binder_impl::{
    Binder, BorrowedParcel, InterfaceClass, Parcel, Remotable, TransactionCode,
    FIRST_CALL_TRANSACTION,
};
use binder::{
    ExceptionCode, Interface, ParcelFileDescriptor, SpIBinder, Status, StatusCode, ThreadState,
};

use crate::args::IncidentReportArgs;
use crate::broadcaster::Broadcaster;
use crate::privacy::{
    cleanup_privacy_policy, filter_section_payload, PrivacySpec, PRIVACY_POLICY_EXPLICIT,
    PRIVACY_POLICY_LOCAL,
};
use crate::reporter::{ReportHandler, Telemetry};
use crate::sections::{
    get_privacy_of_section, lookup_section, section_requires_specific_mention, RegisteredSections,
    MAX_SECTION_BUFFER_BYTES, SECTION_CATALOG, SKIPPED_DUMPSTATE_SECTIONS,
};
use crate::throttler::{Throttler, DEFAULT_BYTES_SIZE_LIMIT, DEFAULT_REFRACTORY_PERIOD_MS};
use crate::work_dir::{
    create_cloexec_pipe, WorkDirectory, DROPBOX_SENTINEL_CLS, DROPBOX_SENTINEL_PKG,
};

pub const SERVICE_NAME: &str = "incident";
const DESCRIPTOR: &str = "android.os.IIncidentManager";

const APPROVE_INCIDENT_REPORTS: &str = "android.permission.APPROVE_INCIDENT_REPORTS";
const DUMP_PERMISSION: &str = "android.permission.DUMP";
const USAGE_STATS_PERMISSION: &str = "android.permission.PACKAGE_USAGE_STATS";

const AID_ROOT: u32 = 0;
const AID_SYSTEM: u32 = 1000;
const AID_STATSD: u32 = 1066;
const AID_SHELL: u32 = 2000;

// Exact android.os.IIncidentManager AIDL transaction codes (1-based from FIRST_CALL_TRANSACTION)
const TX_REPORT_INCIDENT: TransactionCode = FIRST_CALL_TRANSACTION;
const TX_REPORT_INCIDENT_TO_STREAM: TransactionCode = FIRST_CALL_TRANSACTION + 1;
const TX_REPORT_INCIDENT_TO_DUMPSTATE: TransactionCode = FIRST_CALL_TRANSACTION + 2;
const TX_REGISTER_SECTION: TransactionCode = FIRST_CALL_TRANSACTION + 3;
const TX_UNREGISTER_SECTION: TransactionCode = FIRST_CALL_TRANSACTION + 4;
const TX_SYSTEM_RUNNING: TransactionCode = FIRST_CALL_TRANSACTION + 5;
const TX_GET_INCIDENT_REPORT_LIST: TransactionCode = FIRST_CALL_TRANSACTION + 6;
const TX_GET_INCIDENT_REPORT: TransactionCode = FIRST_CALL_TRANSACTION + 7;
const TX_DELETE_INCIDENT_REPORTS: TransactionCode = FIRST_CALL_TRANSACTION + 8;
const TX_DELETE_ALL_INCIDENT_REPORTS: TransactionCode = FIRST_CALL_TRANSACTION + 9;

/// Size of `flat_binder_object` on 64-bit Linux/Android (24 bytes) or 32-bit (16 bytes).
const FLAT_BINDER_OBJECT_SIZE: i32 = (8 + 2 * std::mem::size_of::<usize>()) as i32;

fn check_permission(perm: &str) -> bool {
    let uid = ThreadState::get_calling_uid();
    if uid == AID_ROOT {
        return true;
    }
    let pid = ThreadState::get_calling_pid();
    binder::get_interface::<dyn IPermissionController>("permission")
        .ok()
        .and_then(|pc| pc.checkPermission(perm, pid, uid as i32).ok())
        .unwrap_or(false)
}

fn check_incident_permissions(args: &IncidentReportArgs) -> Result<(), Status> {
    let uid = ThreadState::get_calling_uid();
    if uid == AID_ROOT || uid == AID_SHELL {
        return Ok(());
    }
    if check_permission(APPROVE_INCIDENT_REPORTS) {
        return Ok(());
    }
    if !check_permission(DUMP_PERMISSION) {
        return Err(Status::new_exception_str(
            ExceptionCode::SECURITY,
            Some("Calling process does not have permission: android.permission.DUMP"),
        ));
    }
    if !check_permission(USAGE_STATS_PERMISSION) {
        return Err(Status::new_exception_str(
            ExceptionCode::SECURITY,
            Some("Calling process does not have permission: android.permission.USAGE_STATS"),
        ));
    }

    match args.effective_privacy_policy() {
        PRIVACY_POLICY_LOCAL => {
            if uid != AID_SHELL && uid != AID_ROOT {
                return Err(Status::new_exception_str(
                    ExceptionCode::SECURITY,
                    Some("Calling process does not have permission to get local data."),
                ));
            }
        }
        PRIVACY_POLICY_EXPLICIT => {
            if uid != AID_SHELL && uid != AID_ROOT && uid != AID_STATSD && uid != AID_SYSTEM {
                return Err(Status::new_exception_str(
                    ExceptionCode::SECURITY,
                    Some("Calling process does not have permission to get explicit data."),
                ));
            }
        }
        _ => {}
    }
    Ok(())
}

/// Reads a raw AIDL `FileDescriptor` (a 24-byte `flat_binder_object` with no leading
/// `ParcelFileDescriptor` presence/commFd headers) into an RAII `OwnedFd`, with seamless
/// fallback to a full `ParcelFileDescriptor` parcelable.
fn read_raw_file_descriptor(data: &BorrowedParcel<'_>) -> Result<OwnedFd, StatusCode> {
    let pos = data.get_data_position();
    let total = data.get_data_size();
    if pos >= 0 && total - pos >= FLAT_BINDER_OBJECT_SIZE {
        let mut tmp = Parcel::new();
        let mut b = tmp.borrowed();
        if b.write(&1i32).is_ok()
            && b.write(&0i32).is_ok()
            && b.append_from(data, pos, FLAT_BINDER_OBJECT_SIZE).is_ok()
            && unsafe { b.set_data_position(0) }.is_ok()
        {
            if let Ok(pfd) = b.read::<ParcelFileDescriptor>() {
                unsafe {
                    data.set_data_position(pos + FLAT_BINDER_OBJECT_SIZE)?;
                }
                return Ok(OwnedFd::from(pfd));
            }
        }
    }
    let pfd: ParcelFileDescriptor = data.read()?;
    Ok(OwnedFd::from(pfd))
}

#[inline]
fn build_report_uri(pkg: &str, cls: &str, id: &str) -> String {
    format!("content://android.os.IncidentManager/pending?pkg={pkg}&receiver={cls}&r={id}")
}

pub struct IncidentServiceRs {
    work_dir: Arc<WorkDirectory>,
    broadcaster: Arc<Broadcaster>,
    handler: Arc<ReportHandler>,
    throttler: Arc<Throttler>,
    registered_sections: Arc<RegisteredSections>,
    telemetry: Arc<Telemetry>,
}

impl IncidentServiceRs {
    pub fn new() -> Self {
        let work_dir = Arc::new(WorkDirectory::new_default());
        let throttler = Arc::new(Throttler::new(
            DEFAULT_BYTES_SIZE_LIMIT,
            DEFAULT_REFRACTORY_PERIOD_MS,
        ));
        let broadcaster = Broadcaster::new(Arc::clone(&work_dir));
        let registered_sections = Arc::new(RegisteredSections::new());
        let telemetry = Arc::new(Telemetry::new());
        let handler = ReportHandler::start(
            Arc::clone(&work_dir),
            Arc::clone(&broadcaster),
            Arc::clone(&throttler),
            Arc::clone(&registered_sections),
            Arc::clone(&telemetry),
        );
        Self {
            work_dir,
            broadcaster,
            handler,
            throttler,
            registered_sections,
            telemetry,
        }
    }

    fn handle_report_incident(&self, data: &BorrowedParcel<'_>) -> Result<(), StatusCode> {
        let mut args = IncidentReportArgs::read_from_parcel(data)?;
        args.privacy_policy = cleanup_privacy_policy(args.privacy_policy) as i32;

        if check_incident_permissions(&args).is_err() {
            return Ok(()); // oneway
        }

        // Persisted reports cannot use PRIVACY_POLICY_LOCAL; demote to EXPLICIT.
        if (args.privacy_policy as u8) < PRIVACY_POLICY_EXPLICIT {
            args.privacy_policy = PRIVACY_POLICY_EXPLICIT as i32;
        }

        if args.receiver_pkg.is_empty() && args.receiver_cls.is_empty() {
            args.receiver_pkg = DROPBOX_SENTINEL_PKG.to_string();
            args.receiver_cls = DROPBOX_SENTINEL_CLS.to_string();
        }

        self.handler.schedule_persisted_report(args);
        Ok(())
    }

    fn handle_report_incident_to_stream(
        &self,
        data: &BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let mut args = IncidentReportArgs::read_from_parcel(data)?;
        let listener: Option<SpIBinder> = data.read()?;
        let stream_fd = read_raw_file_descriptor(data)?;

        // Streaming reports cannot also be broadcast.
        args.receiver_pkg.clear();
        args.receiver_cls.clear();
        args.privacy_policy = cleanup_privacy_policy(args.privacy_policy) as i32;

        if check_incident_permissions(&args).is_err() {
            return Ok(());
        }

        self.handler
            .schedule_streaming_report(args, listener, stream_fd);
        Ok(())
    }

    fn handle_report_incident_to_dumpstate(
        &self,
        data: &BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let stream_fd = read_raw_file_descriptor(data)?;
        let listener: Option<SpIBinder> = data.read()?;

        let caller = ThreadState::get_calling_uid();
        if caller != AID_ROOT && caller != AID_SHELL {
            return Ok(());
        }

        let mut args = IncidentReportArgs {
            privacy_policy: PRIVACY_POLICY_EXPLICIT as i32,
            ..Default::default()
        };
        for def in SECTION_CATALOG {
            if !SKIPPED_DUMPSTATE_SECTIONS.contains(&def.id)
                && !section_requires_specific_mention(def.id)
            {
                args.sections.insert(def.id);
            }
        }
        for reg in self.registered_sections.snapshot() {
            if !section_requires_specific_mention(reg.id) {
                args.sections.insert(reg.id);
            }
        }

        self.handler
            .schedule_streaming_report(args, listener, stream_fd);
        Ok(())
    }

    fn handle_register_section(&self, data: &BorrowedParcel<'_>) -> Result<(), StatusCode> {
        let id: i32 = data.read()?;
        let name: String = data.read::<Option<String>>()?.unwrap_or_default();
        let callback: Option<SpIBinder> = data.read()?;
        let Some(cb) = callback else {
            return Ok(());
        };
        let uid = ThreadState::get_calling_uid();
        let _ = self.registered_sections.register(id, name, uid, cb);
        Ok(())
    }

    fn handle_unregister_section(&self, data: &BorrowedParcel<'_>) -> Result<(), StatusCode> {
        let id: i32 = data.read()?;
        let uid = ThreadState::get_calling_uid();
        let _ = self.registered_sections.unregister(id, uid);
        Ok(())
    }

    fn handle_system_running(&self) -> Result<(), StatusCode> {
        if ThreadState::get_calling_uid() != AID_SYSTEM {
            return Ok(());
        }
        self.broadcaster.reset();
        self.handler.schedule_send_backlog();
        Ok(())
    }

    fn handle_get_incident_report_list(
        &self,
        data: &BorrowedParcel<'_>,
        reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let pkg: String = data.read::<Option<String>>()?.unwrap_or_default();
        let cls: String = data.read::<Option<String>>()?.unwrap_or_default();

        let mut uris = Vec::new();
        if let Ok(files) = self.work_dir.get_reports(0) {
            for mut rf in files {
                if rf.load_envelope().is_err() {
                    continue;
                }
                if rf
                    .envelope
                    .reports
                    .iter()
                    .any(|r| r.pkg == pkg && r.cls == cls)
                {
                    uris.push(build_report_uri(&pkg, &cls, &rf.id()));
                }
            }
        }

        reply.write(&Status::ok())?;
        reply.write(&uris)
    }

    fn handle_get_incident_report(
        &self,
        data: &BorrowedParcel<'_>,
        reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let pkg: String = data.read::<Option<String>>()?.unwrap_or_default();
        let cls: String = data.read::<Option<String>>()?.unwrap_or_default();
        let id: String = data.read::<Option<String>>()?.unwrap_or_default();

        reply.write(&Status::ok())?;

        if let Some((rf, args)) = self.work_dir.get_report(&pkg, &cls, &id) {
            if let Ok((read_fd, write_fd)) = create_cloexec_pipe() {
                let ts = rf.timestamp_ns;
                let policy = rf.envelope.privacy_policy as i32;
                std::thread::spawn(move || {
                    let _ = rf.stream_filtered_to_fd(write_fd, &args);
                });
                let pfd = ParcelFileDescriptor::new(read_fd);
                // Matches IncidentManager.IncidentReport::writeToParcel:
                // non-null parcelable (1) -> timestampNs (i64) -> privacyPolicy (i32)
                // -> non-null PFD (1) + commFd(0) + fd (via AParcel_writeParcelFileDescriptor).
                reply.write(&1i32)?;
                reply.write(&ts)?;
                reply.write(&policy)?;
                reply.write(&pfd)?;
                return Ok(());
            }
        }

        // Null IncidentReport
        reply.write(&0i32)
    }

    fn handle_delete_incident_reports(
        &self,
        data: &BorrowedParcel<'_>,
        reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let pkg: String = data.read::<Option<String>>()?.unwrap_or_default();
        let cls: String = data.read::<Option<String>>()?.unwrap_or_default();
        let id: String = data.read::<Option<String>>()?.unwrap_or_default();

        self.work_dir.commit(&id, &pkg, &cls);
        self.broadcaster.clear_broadcasts(&pkg, &cls, &id);
        reply.write(&Status::ok())
    }

    fn handle_delete_all_incident_reports(
        &self,
        data: &BorrowedParcel<'_>,
        reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        let pkg: String = data.read::<Option<String>>()?.unwrap_or_default();

        self.work_dir.commit_all(&pkg);
        self.broadcaster.clear_package_broadcasts(&pkg);
        reply.write(&Status::ok())
    }

    fn cmd_help(out: &mut dyn Write) {
        let _ = writeln!(out, "usage: adb shell cmd incident privacy print <section_id>");
        let _ = writeln!(
            out,
            "usage: adb shell cmd incident privacy parse <section_id> [policy] < proto.bin"
        );
        let _ = writeln!(out, "    Prints/parses privacy policy for the section id.\n");
        let _ = writeln!(out, "usage: adb shell cmd incident section <section_id>");
        let _ = writeln!(out, "    Prints section id and its name.\n");
        let _ = writeln!(out, "usage: adb shell cmd incident throttler");
        let _ = writeln!(out, "    Prints the current throttler state");
    }
}

impl Interface for IncidentServiceRs {
    fn dump(&self, writer: &mut dyn Write, _args: &[&CStr]) -> Result<(), StatusCode> {
        let uid = ThreadState::get_calling_uid();
        if uid != AID_ROOT && uid != AID_SHELL && !check_permission(DUMP_PERMISSION) {
            let _ = writeln!(
                writer,
                "Permission Denial: can't dump incident from uid={uid}"
            );
            return Ok(());
        }

        let (file_count, disk_bytes) = self.work_dir.stats();
        let reg = self.registered_sections.snapshot();
        let _ = writeln!(
            writer,
            "incidentd (Yasvara Pure Rust SM8735 NEON + HW CRC32C)"
        );
        let _ = writeln!(
            writer,
            "  work_dir={} files={} bytes={}",
            self.work_dir.dir_path().display(),
            file_count,
            disk_bytes
        );
        let _ = writeln!(
            writer,
            "  reports_taken={} sections_executed={} bytes_written={} last_crc32c=0x{:08x}",
            self.telemetry.reports_taken.load(Ordering::Relaxed),
            self.telemetry.sections_executed.load(Ordering::Relaxed),
            self.telemetry.bytes_written.load(Ordering::Relaxed),
            self.telemetry.last_crc32c.load(Ordering::Relaxed),
        );
        let _ = writeln!(
            writer,
            "  builtin_sections={} registered_sections={}",
            SECTION_CATALOG.len(),
            reg.len()
        );
        for s in &reg {
            let _ = writeln!(writer, "    registered[{}] {} (uid={})", s.id, s.name, s.uid);
        }
        let _ = writeln!(writer, "Throttler:");
        self.throttler.dump(writer);
        Ok(())
    }
}

impl Remotable for IncidentServiceRs {
    fn get_descriptor() -> &'static str {
        DESCRIPTOR
    }

    fn on_transact(
        &self,
        code: TransactionCode,
        data: &BorrowedParcel<'_>,
        reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        match code {
            TX_REPORT_INCIDENT => self.handle_report_incident(data),
            TX_REPORT_INCIDENT_TO_STREAM => self.handle_report_incident_to_stream(data),
            TX_REPORT_INCIDENT_TO_DUMPSTATE => self.handle_report_incident_to_dumpstate(data),
            TX_REGISTER_SECTION => self.handle_register_section(data),
            TX_UNREGISTER_SECTION => self.handle_unregister_section(data),
            TX_SYSTEM_RUNNING => self.handle_system_running(),
            TX_GET_INCIDENT_REPORT_LIST => self.handle_get_incident_report_list(data, reply),
            TX_GET_INCIDENT_REPORT => self.handle_get_incident_report(data, reply),
            TX_DELETE_INCIDENT_REPORTS => self.handle_delete_incident_reports(data, reply),
            TX_DELETE_ALL_INCIDENT_REPORTS => self.handle_delete_all_incident_reports(data, reply),
            _ => Err(StatusCode::UNKNOWN_TRANSACTION),
        }
    }

    fn on_dump(&self, writer: &mut dyn Write, args: &[&CStr]) -> Result<(), StatusCode> {
        self.dump(writer, args)
    }

    fn on_shell_command(
        &self,
        stdin: &mut dyn Read,
        stdout: &mut dyn Write,
        stderr: &mut dyn Write,
        args: &[&CStr],
    ) -> Result<(), StatusCode> {
        let strs: Vec<&str> = args.iter().map(|a| a.to_str().unwrap_or("")).collect();
        match strs.first().copied() {
            Some("throttler") => {
                self.throttler.dump(stdout);
                Ok(())
            }
            Some("section") => {
                if strs.len() < 2 {
                    let _ = writeln!(stdout, "Not enough arguments for section");
                    return Ok(());
                }
                if let Ok(id) = strs[1].parse::<i32>() {
                    if let Some(sec) = lookup_section(id) {
                        let _ = writeln!(stdout, "Section[{}] {}", sec.id, sec.name);
                    } else if let Some(reg) =
                        self.registered_sections.snapshot().into_iter().find(|s| s.id == id)
                    {
                        let _ = writeln!(stdout, "Section[{}] {}", reg.id, reg.name);
                    }
                }
                Ok(())
            }
            Some("privacy") if strs.len() >= 3 => {
                let opt = strs[1];
                let Ok(sec_id) = strs[2].parse::<i32>() else {
                    let _ = writeln!(stderr, "Invalid section id");
                    return Ok(());
                };
                let policy = get_privacy_of_section(sec_id);
                if opt == "print" {
                    policy.print_tree(stdout, 0);
                    Ok(())
                } else if opt == "parse" {
                    let spec_val = strs
                        .get(3)
                        .and_then(|s| s.parse::<i32>().ok())
                        .unwrap_or(-1);
                    let mut raw = Vec::new();
                    let _ = stdin
                        .take(MAX_SECTION_BUFFER_BYTES as u64)
                        .read_to_end(&mut raw);
                    let filtered = filter_section_payload(
                        sec_id,
                        &raw,
                        &policy,
                        PrivacySpec::new(cleanup_privacy_policy(spec_val)),
                    );
                    let _ = stdout.write_all(&filtered.payload);
                    Ok(())
                } else {
                    Self::cmd_help(stdout);
                    Ok(())
                }
            }
            _ => {
                Self::cmd_help(stdout);
                Ok(())
            }
        }
    }

    fn get_class() -> InterfaceClass {
        static CLASS: OnceLock<InterfaceClass> = OnceLock::new();
        *CLASS.get_or_init(|| InterfaceClass::new::<Binder<Self>>())
    }
}

pub fn publish_service() -> Result<(), StatusCode> {
    let svc = IncidentServiceRs::new();
    let binder = Binder::new(svc);
    binder::add_service(SERVICE_NAME, binder.as_binder())
}

pub fn run_daemon() {
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
    }

    if let Err(e) = publish_service() {
        eprintln!("incidentd: failed to publish service '{SERVICE_NAME}': {e:?}");
        std::process::exit(1);
    }

    // Keep thread pool lean (2 threads: 1 for oneway ingestion, 1 for sync query/delete).
    binder::ProcessState::set_thread_pool_max_thread_count(2);
    binder::ProcessState::start_thread_pool();
    binder::ProcessState::join_thread_pool();
}
