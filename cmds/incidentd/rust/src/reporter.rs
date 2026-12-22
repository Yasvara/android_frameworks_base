// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Report batching, section execution, streaming/persisted output, status listener
//! notifications, and background scheduler thread, matching `Reporter.cpp` + `ReportHandler`.

use std::collections::BTreeMap;
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::os::fd::OwnedFd;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use binder::binder_impl::{IBinderInternal, TransactionCode, FIRST_CALL_TRANSACTION, FLAG_ONEWAY};
use binder::SpIBinder;

use crate::args::IncidentReportArgs;
use crate::broadcaster::{BroadcastStatus, Broadcaster};
use crate::privacy::{
    filter_section_payload, privacy_policy_to_metadata_dest, PrivacySpec, PRIVACY_POLICY_AUTOMATIC,
    PRIVACY_POLICY_EXPLICIT,
};
use crate::proto::{
    make_tag, write_bytes_field, write_varint, IncidentMetadata, SectionStats, FIELD_ID_HEADER,
    FIELD_ID_METADATA, WIRE_TYPE_LEN_DELIMITED,
};
use crate::sections::{
    execute_builtin_section, execute_registered_section, get_privacy_of_section,
    is_debuggable_build, section_requires_specific_mention, RegisteredSections, SECTION_CATALOG,
};
use crate::throttler::Throttler;
use crate::work_dir::WorkDirectory;

// android.os.IIncidentReportStatusListener constants & transaction codes
const STATUS_STARTING: i32 = 1;
const STATUS_FINISHED: i32 = 2;

const TX_LISTENER_ON_REPORT_STARTED: TransactionCode = FIRST_CALL_TRANSACTION;
const TX_LISTENER_ON_REPORT_SECTION_STATUS: TransactionCode = FIRST_CALL_TRANSACTION + 1;
const TX_LISTENER_ON_REPORT_FINISHED: TransactionCode = FIRST_CALL_TRANSACTION + 2;
const TX_LISTENER_ON_REPORT_FAILED: TransactionCode = FIRST_CALL_TRANSACTION + 3;

const DEFAULT_BACKLOG_DELAY: Duration = Duration::from_secs(1);
const MAX_BACKLOG_DELAY: Duration = Duration::from_secs(3600);

fn notify_started(listener: Option<&SpIBinder>) {
    if let Some(l) = listener {
        let _ = l.transact(TX_LISTENER_ON_REPORT_STARTED, FLAG_ONEWAY, |_| Ok(()));
    }
}

fn notify_section_status(listener: Option<&SpIBinder>, section_id: i32, status: i32) {
    if let Some(l) = listener {
        let _ = l.transact(TX_LISTENER_ON_REPORT_SECTION_STATUS, FLAG_ONEWAY, |mut d| {
            d.write(&section_id)?;
            d.write(&status)
        });
    }
}

fn notify_finished(listener: Option<&SpIBinder>) {
    if let Some(l) = listener {
        let _ = l.transact(TX_LISTENER_ON_REPORT_FINISHED, FLAG_ONEWAY, |_| Ok(()));
    }
}

fn notify_failed(listener: Option<&SpIBinder>) {
    if let Some(l) = listener {
        let _ = l.transact(TX_LISTENER_ON_REPORT_FAILED, FLAG_ONEWAY, |_| Ok(()));
    }
}

/// Active output sink for a streaming report (either raw FD or piped through `/system/bin/gzip`).
struct StreamSink {
    writer: Option<Box<dyn Write + Send>>,
    gzip_child: Option<Child>,
    failed: bool,
}

impl StreamSink {
    fn open(fd: OwnedFd, gzip: bool) -> Self {
        let file = File::from(fd);
        if gzip {
            match Command::new("/system/bin/gzip")
                .stdin(Stdio::piped())
                .stdout(Stdio::from(file))
                .stderr(Stdio::null())
                .spawn()
            {
                Ok(mut child) => {
                    let stdin = child.stdin.take();
                    return Self {
                        writer: stdin.map(|s| Box::new(s) as Box<dyn Write + Send>),
                        gzip_child: Some(child),
                        failed: false,
                    };
                }
                Err(_) => {
                    return Self {
                        writer: None,
                        gzip_child: None,
                        failed: true,
                    };
                }
            }
        }
        Self {
            writer: Some(Box::new(file)),
            gzip_child: None,
            failed: false,
        }
    }

    fn write_all(&mut self, bytes: &[u8]) {
        if self.failed {
            return;
        }
        if let Some(w) = self.writer.as_mut() {
            if w.write_all(bytes).is_err() {
                self.failed = true;
            }
        } else {
            self.failed = true;
        }
    }

    fn finish(mut self) -> bool {
        if let Some(mut w) = self.writer.take() {
            if w.flush().is_err() {
                self.failed = true;
            }
        }
        if let Some(mut child) = self.gzip_child.take() {
            if self.failed {
                let _ = child.kill();
            }
            let _ = child.wait();
        }
        !self.failed
    }
}

impl Drop for StreamSink {
    fn drop(&mut self) {
        self.writer.take();
        if let Some(mut child) = self.gzip_child.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}

pub struct StreamingRequest {
    pub args: IncidentReportArgs,
    pub listener: Option<SpIBinder>,
    pub stream_fd: OwnedFd,
}

/// Upper bounds on queued report batches to prevent unbounded memory/FD accumulation.
pub const MAX_PENDING_PERSISTED_REQUESTS: usize = 64;
pub const MAX_PENDING_STREAMING_REQUESTS: usize = 32;

#[derive(Default)]
pub struct ReportBatch {
    pub persisted: BTreeMap<(String, String), IncidentReportArgs>,
    pub streaming: Vec<StreamingRequest>,
}

impl ReportBatch {
    pub fn add_persisted(&mut self, args: IncidentReportArgs) {
        let key = (args.receiver_pkg.clone(), args.receiver_cls.clone());
        if !self.persisted.contains_key(&key)
            && self.persisted.len() >= MAX_PENDING_PERSISTED_REQUESTS
        {
            return;
        }
        self.persisted
            .entry(key)
            .and_modify(|existing| existing.merge(&args))
            .or_insert(args);
    }

    pub fn add_streaming(
        &mut self,
        args: IncidentReportArgs,
        listener: Option<SpIBinder>,
        stream_fd: OwnedFd,
    ) {
        if self.streaming.len() >= MAX_PENDING_STREAMING_REQUESTS {
            notify_failed(listener.as_ref());
            drop(stream_fd);
            return;
        }
        self.streaming.push(StreamingRequest {
            args,
            listener,
            stream_fd,
        });
    }

    pub fn is_empty(&self) -> bool {
        self.persisted.is_empty() && self.streaming.is_empty()
    }

    pub fn contains_section(&self, section_id: i32) -> bool {
        let specific = section_requires_specific_mention(section_id);
        self.persisted
            .values()
            .any(|a| a.contains_section(section_id, specific))
            || self
                .streaming
                .iter()
                .any(|s| s.args.contains_section(section_id, specific))
    }

    /// Returns the most permissive (numerically smallest) privacy policy among persisted requests.
    pub fn min_persisted_privacy_policy(&self) -> u8 {
        self.persisted
            .values()
            .map(|a| a.effective_privacy_policy())
            .min()
            .unwrap_or(PRIVACY_POLICY_AUTOMATIC)
    }
}

pub struct Telemetry {
    pub reports_taken: AtomicU64,
    pub sections_executed: AtomicU64,
    pub bytes_written: AtomicU64,
    pub last_crc32c: AtomicU32,
}

impl Telemetry {
    pub fn new() -> Self {
        Self {
            reports_taken: AtomicU64::new(0),
            sections_executed: AtomicU64::new(0),
            bytes_written: AtomicU64::new(0),
            last_crc32c: AtomicU32::new(0),
        }
    }
}

struct SchedulerState {
    batch: ReportBatch,
    take_report_pending: bool,
    next_broadcast_at: Option<Instant>,
    backlog_delay: Duration,
}

pub struct ReportHandler {
    work_dir: Arc<WorkDirectory>,
    broadcaster: Arc<Broadcaster>,
    throttler: Arc<Throttler>,
    registered_sections: Arc<RegisteredSections>,
    telemetry: Arc<Telemetry>,
    state: Mutex<SchedulerState>,
    cv: Condvar,
}

impl ReportHandler {
    pub fn start(
        work_dir: Arc<WorkDirectory>,
        broadcaster: Arc<Broadcaster>,
        throttler: Arc<Throttler>,
        registered_sections: Arc<RegisteredSections>,
        telemetry: Arc<Telemetry>,
    ) -> Arc<Self> {
        let handler = Arc::new(Self {
            work_dir,
            broadcaster: Arc::clone(&broadcaster),
            throttler,
            registered_sections,
            telemetry,
            state: Mutex::new(SchedulerState {
                batch: ReportBatch::default(),
                take_report_pending: false,
                next_broadcast_at: None,
                backlog_delay: DEFAULT_BACKLOG_DELAY,
            }),
            cv: Condvar::new(),
        });

        let weak = Arc::downgrade(&handler);
        broadcaster.set_schedule_backlog(Arc::new(move || {
            if let Some(h) = weak.upgrade() {
                h.schedule_send_backlog();
            }
        }));

        let worker_ref = Arc::clone(&handler);
        let _ = std::thread::Builder::new()
            .name("incidentd-worker".to_string())
            .spawn(move || worker_ref.worker_loop());

        handler
    }

    pub fn schedule_persisted_report(&self, args: IncidentReportArgs) {
        let mut s = self.state.lock().unwrap();
        s.batch.add_persisted(args);
        s.take_report_pending = true;
        self.cv.notify_one();
    }

    pub fn schedule_streaming_report(
        &self,
        args: IncidentReportArgs,
        listener: Option<SpIBinder>,
        stream_fd: OwnedFd,
    ) {
        let mut s = self.state.lock().unwrap();
        s.batch.add_streaming(args, listener, stream_fd);
        s.take_report_pending = true;
        self.cv.notify_one();
    }

    pub fn schedule_send_backlog(&self) {
        let mut s = self.state.lock().unwrap();
        s.backlog_delay = DEFAULT_BACKLOG_DELAY;
        s.next_broadcast_at = Some(Instant::now() + DEFAULT_BACKLOG_DELAY);
        self.cv.notify_one();
    }

    fn worker_loop(self: Arc<Self>) {
        loop {
            let (run_report, run_broadcast) = {
                let mut s = self.state.lock().unwrap();
                loop {
                    if s.take_report_pending {
                        s.take_report_pending = false;
                        break (true, false);
                    }
                    if let Some(deadline) = s.next_broadcast_at {
                        let now = Instant::now();
                        if now >= deadline {
                            s.next_broadcast_at = None;
                            break (false, true);
                        }
                        let wait = deadline - now;
                        let (guard, _) = self.cv.wait_timeout(s, wait).unwrap();
                        s = guard;
                    } else {
                        s = self.cv.wait(s).unwrap();
                    }
                }
            };

            if run_report {
                self.take_report();
            }
            if run_broadcast {
                self.send_broadcasts();
            }
        }
    }

    fn take_report(&self) {
        // Transfer streaming requests unconditionally; gate persisted requests via Throttler.
        let batch = {
            let mut s = self.state.lock().unwrap();
            let mut out = ReportBatch::default();
            std::mem::swap(&mut out.streaming, &mut s.batch.streaming);
            if !self.throttler.should_throttle() {
                std::mem::swap(&mut out.persisted, &mut s.batch.persisted);
            } else {
                s.batch.persisted.clear();
            }
            out
        };

        if batch.is_empty() {
            return;
        }

        let has_persisted = !batch.persisted.is_empty();
        let report_bytes = self.run_report_batch(batch);

        if has_persisted {
            self.throttler.add_report_size(report_bytes);
        }

        let mut s = self.state.lock().unwrap();
        s.next_broadcast_at = Some(Instant::now() + s.backlog_delay);
        self.cv.notify_one();
    }

    fn send_broadcasts(&self) {
        match self.broadcaster.send_broadcasts() {
            BroadcastStatus::Finished => {
                let mut s = self.state.lock().unwrap();
                s.backlog_delay = DEFAULT_BACKLOG_DELAY;
            }
            BroadcastStatus::Repeat => {
                let mut s = self.state.lock().unwrap();
                s.backlog_delay = DEFAULT_BACKLOG_DELAY;
                s.next_broadcast_at = Some(Instant::now() + DEFAULT_BACKLOG_DELAY);
            }
            BroadcastStatus::Backoff => {
                let mut s = self.state.lock().unwrap();
                s.backlog_delay = (s.backlog_delay * 2).min(MAX_BACKLOG_DELAY);
                s.next_broadcast_at = Some(Instant::now() + s.backlog_delay);
            }
        }
    }

    fn run_report_batch(&self, batch: ReportBatch) -> usize {
        let debuggable = is_debuggable_build();

        // Prepare persisted report file if any persisted requests exist.
        let mut persisted_file = if !batch.persisted.is_empty() {
            match self.work_dir.create_report_file() {
                Ok(mut rf) => {
                    let min_policy = batch.min_persisted_privacy_policy();
                    rf.envelope.privacy_policy = min_policy as u32;
                    for args in batch.persisted.values() {
                        rf.add_report(args);
                    }
                    let _ = rf.save_envelope();
                    Some(rf)
                }
                Err(_) => None,
            }
        } else {
            None
        };

        let mut persisted_data_writer = persisted_file.as_ref().and_then(|rf| {
            OpenOptions::new()
                .create(true)
                .truncate(true)
                .write(true)
                .open(&rf.data_path)
                .ok()
        });
        let persisted_policy = persisted_file
            .as_ref()
            .map(|rf| rf.envelope.privacy_policy as u8)
            .unwrap_or(PRIVACY_POLICY_EXPLICIT);

        // Open streaming sinks and notify listeners that the report has started.
        let mut stream_sinks: Vec<(IncidentReportArgs, Option<SpIBinder>, StreamSink)> = batch
            .streaming
            .into_iter()
            .map(|req| {
                notify_started(req.listener.as_ref());
                let mut sink = StreamSink::open(req.stream_fd, req.args.gzip);
                // Write caller headers immediately (field 1).
                for hdr in &req.args.headers {
                    let mut field = Vec::with_capacity(hdr.len() + 12);
                    write_bytes_field(&mut field, FIELD_ID_HEADER, hdr);
                    sink.write_all(&field);
                }
                (req.args, req.listener, sink)
            })
            .collect();

        let mut full_metadata = IncidentMetadata {
            report_id: persisted_file
                .as_ref()
                .map(|rf| rf.timestamp_ns)
                .unwrap_or(0),
            dest: privacy_policy_to_metadata_dest(persisted_policy),
            sections: Vec::new(),
        };

        let mut total_persisted_bytes = 0usize;

        // 1. Execute matching built-in sections.
        for def in SECTION_CATALOG {
            if def.userdebug_only && !debuggable {
                continue;
            }
            let specific = section_requires_specific_mention(def.id);
            let wanted_persisted = batch
                .persisted
                .values()
                .any(|a| a.contains_section(def.id, specific));
            let wanted_streaming = stream_sinks
                .iter()
                .any(|(a, _, _)| a.contains_section(def.id, specific));
            if !wanted_persisted && !wanted_streaming {
                continue;
            }

            for (args, listener, _) in &stream_sinks {
                if args.contains_section(def.id, specific) {
                    notify_section_status(listener.as_ref(), def.id, STATUS_STARTING);
                }
            }
            let exec_start = Instant::now();
            let res = execute_builtin_section(def);
            self.emit_section(
                def.id,
                exec_start,
                res,
                &batch.persisted,
                &mut persisted_data_writer,
                persisted_policy,
                &mut stream_sinks,
                &mut full_metadata,
                &mut total_persisted_bytes,
            );
        }

        // 2. Execute matching dynamically registered BringYourOwnSections.
        for reg in self.registered_sections.snapshot() {
            let specific = section_requires_specific_mention(reg.id);
            let wanted_persisted = batch
                .persisted
                .values()
                .any(|a| a.contains_section(reg.id, specific));
            let wanted_streaming = stream_sinks
                .iter()
                .any(|(a, _, _)| a.contains_section(reg.id, specific));
            if !wanted_persisted && !wanted_streaming {
                continue;
            }

            for (args, listener, _) in &stream_sinks {
                if args.contains_section(reg.id, specific) {
                    notify_section_status(listener.as_ref(), reg.id, STATUS_STARTING);
                }
            }
            let exec_start = Instant::now();
            let res = execute_registered_section(&reg);
            self.emit_section(
                reg.id,
                exec_start,
                res,
                &batch.persisted,
                &mut persisted_data_writer,
                persisted_policy,
                &mut stream_sinks,
                &mut full_metadata,
                &mut total_persisted_bytes,
            );
        }

        // 3. Finalize streaming sinks (append IncidentMetadata field 2, flush, notify).
        for (args, listener, mut sink) in stream_sinks {
            let stream_meta = IncidentMetadata {
                report_id: 0,
                dest: privacy_policy_to_metadata_dest(args.effective_privacy_policy()),
                sections: full_metadata
                    .sections
                    .iter()
                    .filter(|s| {
                        args.contains_section(s.id, section_requires_specific_mention(s.id))
                    })
                    .cloned()
                    .collect(),
            };
            let meta_bytes = stream_meta.encode();
            let mut meta_field = Vec::with_capacity(meta_bytes.len() + 12);
            write_bytes_field(&mut meta_field, FIELD_ID_METADATA, &meta_bytes);
            sink.write_all(&meta_field);

            if sink.finish() {
                notify_finished(listener.as_ref());
            } else {
                notify_failed(listener.as_ref());
            }
        }

        // 4. Finalize persisted report envelope.
        drop(persisted_data_writer);
        if let Some(mut rf) = persisted_file.take() {
            rf.envelope.metadata = full_metadata;
            rf.envelope.data_file_size = total_persisted_bytes as i64;
            rf.envelope.completed = true;
            if rf.save_envelope().is_err() {
                self.work_dir.remove_files(&rf);
            }
        }

        self.telemetry.reports_taken.fetch_add(1, Ordering::Relaxed);
        self.telemetry
            .bytes_written
            .fetch_add(total_persisted_bytes as u64, Ordering::Relaxed);
        total_persisted_bytes
    }

    #[allow(clippy::too_many_arguments)]
    fn emit_section(
        &self,
        sec_id: i32,
        exec_start: Instant,
        res: crate::sections::SectionExecResult,
        persisted_reqs: &BTreeMap<(String, String), IncidentReportArgs>,
        persisted_data_writer: &mut Option<File>,
        persisted_policy: u8,
        stream_sinks: &mut [(IncidentReportArgs, Option<SpIBinder>, StreamSink)],
        full_metadata: &mut IncidentMetadata,
        total_persisted_bytes: &mut usize,
    ) {
        let policy_node = get_privacy_of_section(sec_id);
        let specific = section_requires_specific_mention(sec_id);
        let mut reported_size = 0usize;

        if let Some(ref mut writer) = persisted_data_writer {
            let wanted = persisted_reqs
                .values()
                .any(|a| a.contains_section(sec_id, specific));
            if wanted && !res.data.is_empty() {
                let filtered = filter_section_payload(
                    sec_id,
                    &res.data,
                    &policy_node,
                    PrivacySpec::new(persisted_policy),
                );
                self.telemetry
                    .last_crc32c
                    .store(filtered.crc32c, Ordering::Relaxed);
                if !filtered.payload.is_empty() {
                    let mut hdr = Vec::with_capacity(16);
                    write_varint(&mut hdr, make_tag(sec_id as u32, WIRE_TYPE_LEN_DELIMITED));
                    write_varint(&mut hdr, filtered.payload.len() as u64);
                    if writer.write_all(&hdr).is_ok()
                        && writer.write_all(&filtered.payload).is_ok()
                    {
                        *total_persisted_bytes += hdr.len() + filtered.payload.len();
                        reported_size = reported_size.max(filtered.payload.len());
                    }
                }
            }
        }

        for (args, listener, sink) in stream_sinks.iter_mut() {
            if !args.contains_section(sec_id, specific) {
                continue;
            }
            if !res.data.is_empty() {
                let filtered = filter_section_payload(
                    sec_id,
                    &res.data,
                    &policy_node,
                    PrivacySpec::new(args.effective_privacy_policy()),
                );
                self.telemetry
                    .last_crc32c
                    .store(filtered.crc32c, Ordering::Relaxed);
                if !filtered.payload.is_empty() {
                    let mut hdr = Vec::with_capacity(16);
                    write_varint(&mut hdr, make_tag(sec_id as u32, WIRE_TYPE_LEN_DELIMITED));
                    write_varint(&mut hdr, filtered.payload.len() as u64);
                    sink.write_all(&hdr);
                    sink.write_all(&filtered.payload);
                    reported_size = reported_size.max(filtered.payload.len());
                }
            }
            notify_section_status(listener.as_ref(), sec_id, STATUS_FINISHED);
        }

        self.telemetry
            .sections_executed
            .fetch_add(1, Ordering::Relaxed);
        full_metadata.sections.push(SectionStats {
            id: sec_id,
            success: res.success,
            report_size_bytes: reported_size.min(i32::MAX as usize) as i32,
            exec_duration_ms: exec_start.elapsed().as_millis() as i64,
            dump_size_bytes: res.data.len().min(i32::MAX as usize) as i32,
            dump_duration_ms: res.dump_duration_ms,
            timed_out: res.timed_out,
            is_truncated: res.is_truncated,
            error_msg: res.error_msg,
        });
    }
}
