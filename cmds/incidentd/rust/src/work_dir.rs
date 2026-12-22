// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! RAII-FD persistent report storage under `/data/misc/incidents`, matching `WorkDirectory.cpp`.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::args::IncidentReportArgs;
use crate::privacy::filter_persisted_incident_proto;
use crate::proto::ReportFileProto;

pub const DEFAULT_WORK_DIR: &str = "/data/misc/incidents";
pub const DEFAULT_MAX_FILE_COUNT: usize = 100;
pub const DEFAULT_MAX_DISK_USAGE_BYTES: u64 = 400 * 1024 * 1024; // 400 MiB

pub const DROPBOX_SENTINEL_PKG: &str = "android";
pub const DROPBOX_SENTINEL_CLS: &str = "DROPBOX";

const EXT_ENVELOPE: &str = ".envelope";
const EXT_DATA: &str = ".data";
const MAX_ENVELOPE_BYTES: u64 = 16 * 1024 * 1024;

/// RAII pipe pair (`read_fd`, `write_fd`) created with `O_CLOEXEC`.
pub fn create_cloexec_pipe() -> io::Result<(OwnedFd, OwnedFd)> {
    let mut fds = [-1i32; 2];
    let rc = unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // Safety: pipe2 succeeded and returned two freshly opened unique FDs.
    let r = unsafe { OwnedFd::from_raw_fd(fds[0]) };
    let w = unsafe { OwnedFd::from_raw_fd(fds[1]) };
    Ok((r, w))
}

#[inline]
fn now_timestamp_ns() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as i64)
        .unwrap_or(0)
}

#[derive(Debug, Clone)]
pub struct ReportFile {
    pub timestamp_ns: i64,
    pub envelope_path: PathBuf,
    pub data_path: PathBuf,
    pub envelope: ReportFileProto,
}

impl ReportFile {
    #[inline]
    pub fn id(&self) -> String {
        self.timestamp_ns.to_string()
    }

    pub fn load_envelope(&mut self) -> io::Result<()> {
        let f = File::open(&self.envelope_path)?;
        let mut bytes = Vec::new();
        f.take(MAX_ENVELOPE_BYTES + 1).read_to_end(&mut bytes)?;
        if bytes.len() as u64 > MAX_ENVELOPE_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "envelope exceeds maximum size",
            ));
        }
        self.envelope = ReportFileProto::decode(&bytes)
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "corrupt ReportFileProto"))?;
        Ok(())
    }

    pub fn save_envelope(&self) -> io::Result<()> {
        let encoded = self.envelope.encode();
        let tmp_path = self.envelope_path.with_extension("envelope.tmp");
        let write_res = (|| -> io::Result<()> {
            let mut f = OpenOptions::new()
                .create(true)
                .truncate(true)
                .write(true)
                .open(&tmp_path)?;
            f.write_all(&encoded)?;
            f.sync_all()?;
            Ok(())
        })();
        if let Err(e) = write_res {
            let _ = fs::remove_file(&tmp_path);
            return Err(e);
        }
        if let Err(e) = fs::rename(&tmp_path, &self.envelope_path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(e);
        }
        Ok(())
    }

    pub fn add_report(&mut self, args: &IncidentReportArgs) {
        self.envelope.reports.push(args.to_report_entry());
    }

    pub fn mark_approved(&mut self, pkg: &str, cls: &str) -> bool {
        let mut found = false;
        for rep in &mut self.envelope.reports {
            if rep.pkg == pkg && rep.cls == cls {
                rep.share_approved = true;
                found = true;
            }
        }
        found
    }

    pub fn remove_report(&mut self, pkg: &str, cls: &str) {
        self.envelope
            .reports
            .retain(|r| !(r.pkg == pkg && r.cls == cls));
    }

    pub fn remove_reports_for_pkg(&mut self, pkg: &str) {
        self.envelope.reports.retain(|r| r.pkg != pkg);
    }

    /// Filters this persisted report according to `args` and streams the result
    /// into `write_fd` (automatically closing `write_fd` on drop, optionally piping
    /// through `/system/bin/gzip` when `args.gzip` is true).
    pub fn stream_filtered_to_fd(&self, write_fd: OwnedFd, args: &IncidentReportArgs) -> io::Result<()> {
        let data_bytes = fs::read(&self.data_path).unwrap_or_default();

        if args.gzip {
            let stdout_file = File::from(write_fd);
            let mut child = Command::new("/system/bin/gzip")
                .stdin(Stdio::piped())
                .stdout(Stdio::from(stdout_file))
                .stderr(Stdio::null())
                .spawn()?;
            let write_ok = if let Some(mut stdin) = child.stdin.take() {
                filter_persisted_incident_proto(
                    &data_bytes,
                    &self.envelope.metadata,
                    self.timestamp_ns,
                    args,
                    &mut stdin,
                )
                .is_ok()
            } else {
                false
            };
            if !write_ok {
                let _ = child.kill();
            }
            let _ = child.wait();
            return Ok(());
        }

        let mut writer = File::from(write_fd);
        let _ = filter_persisted_incident_proto(
            &data_bytes,
            &self.envelope.metadata,
            self.timestamp_ns,
            args,
            &mut writer,
        );
        Ok(())
    }
}

struct WorkDirInner {
    dir: PathBuf,
    max_file_count: usize,
    max_disk_usage_bytes: u64,
    last_timestamp_ns: i64,
}

pub struct WorkDirectory {
    inner: Mutex<WorkDirInner>,
}

impl WorkDirectory {
    pub fn new_default() -> Self {
        Self::new(
            DEFAULT_WORK_DIR,
            DEFAULT_MAX_FILE_COUNT,
            DEFAULT_MAX_DISK_USAGE_BYTES,
        )
    }

    pub fn new(dir: impl AsRef<Path>, max_file_count: usize, max_disk_usage_bytes: u64) -> Self {
        let path = dir.as_ref().to_path_buf();
        let _ = fs::create_dir_all(&path);
        Self {
            inner: Mutex::new(WorkDirInner {
                dir: path,
                max_file_count,
                max_disk_usage_bytes,
                last_timestamp_ns: 0,
            }),
        }
    }

    pub fn dir_path(&self) -> PathBuf {
        self.inner.lock().unwrap().dir.clone()
    }

    pub fn create_report_file(&self) -> io::Result<ReportFile> {
        let mut g = self.inner.lock().unwrap();
        Self::cleanup_locked(&g);

        let mut ts = now_timestamp_ns();
        if ts <= g.last_timestamp_ns {
            ts = g.last_timestamp_ns + 1;
        }
        g.last_timestamp_ns = ts;

        let env_name = format!("{ts}{EXT_ENVELOPE}");
        let data_name = format!("{ts}{EXT_DATA}");
        let env_path = g.dir.join(&env_name);
        let data_path = g.dir.join(&data_name);

        let mut rf = ReportFile {
            timestamp_ns: ts,
            envelope_path: env_path,
            data_path,
            envelope: ReportFileProto::default(),
        };
        rf.envelope.data_file = data_name;
        rf.envelope.metadata.report_id = ts;
        rf.save_envelope()?;
        Ok(rf)
    }

    pub fn get_reports(&self, after_ns: i64) -> io::Result<Vec<ReportFile>> {
        let g = self.inner.lock().unwrap();
        let mut entries = Self::list_sorted_locked(&g);
        entries.retain(|r| r.timestamp_ns > after_ns);
        Ok(entries)
    }

    pub fn has_more(&self, after_ns: i64) -> bool {
        let g = self.inner.lock().unwrap();
        Self::list_sorted_locked(&g)
            .iter()
            .any(|r| r.timestamp_ns > after_ns)
    }

    pub fn get_report(
        &self,
        pkg: &str,
        cls: &str,
        id: &str,
    ) -> Option<(ReportFile, IncidentReportArgs)> {
        let ts: i64 = id.parse().ok()?;
        let g = self.inner.lock().unwrap();
        let env_path = g.dir.join(format!("{ts}{EXT_ENVELOPE}"));
        let data_path = g.dir.join(format!("{ts}{EXT_DATA}"));
        let mut rf = ReportFile {
            timestamp_ns: ts,
            envelope_path: env_path,
            data_path,
            envelope: ReportFileProto::default(),
        };
        if rf.load_envelope().is_err() {
            return None;
        }
        for rep in &rf.envelope.reports {
            if rep.pkg == pkg && rep.cls == cls {
                let args = IncidentReportArgs::from_report_entry(rep);
                return Some((rf, args));
            }
        }
        None
    }

    pub fn commit(&self, id: &str, pkg: &str, cls: &str) {
        let Ok(ts) = id.parse::<i64>() else { return };
        let g = self.inner.lock().unwrap();
        let env_path = g.dir.join(format!("{ts}{EXT_ENVELOPE}"));
        let data_path = g.dir.join(format!("{ts}{EXT_DATA}"));
        let mut rf = ReportFile {
            timestamp_ns: ts,
            envelope_path: env_path,
            data_path,
            envelope: ReportFileProto::default(),
        };
        if rf.load_envelope().is_err() {
            let _ = fs::remove_file(&rf.envelope_path);
            let _ = fs::remove_file(&rf.data_path);
            return;
        }
        rf.remove_report(pkg, cls);
        if rf.envelope.reports.is_empty() {
            let _ = fs::remove_file(&rf.envelope_path);
            let _ = fs::remove_file(&rf.data_path);
        } else {
            let _ = rf.save_envelope();
        }
    }

    pub fn commit_all(&self, pkg: &str) {
        let g = self.inner.lock().unwrap();
        for mut rf in Self::list_sorted_locked(&g) {
            if rf.load_envelope().is_err() {
                continue;
            }
            let before = rf.envelope.reports.len();
            rf.remove_reports_for_pkg(pkg);
            if rf.envelope.reports.len() != before {
                if rf.envelope.reports.is_empty() {
                    let _ = fs::remove_file(&rf.envelope_path);
                    let _ = fs::remove_file(&rf.data_path);
                } else {
                    let _ = rf.save_envelope();
                }
            }
        }
    }

    pub fn remove_files(&self, rf: &ReportFile) {
        let _g = self.inner.lock().unwrap();
        let _ = fs::remove_file(&rf.envelope_path);
        let _ = fs::remove_file(&rf.data_path);
    }

    pub fn stats(&self) -> (usize, u64) {
        let g = self.inner.lock().unwrap();
        let mut count = 0usize;
        let mut bytes = 0u64;
        if let Ok(rd) = fs::read_dir(&g.dir) {
            for ent in rd.flatten() {
                if let Ok(md) = ent.metadata() {
                    if md.is_file() {
                        count += 1;
                        bytes = bytes.saturating_add(md.len());
                    }
                }
            }
        }
        (count, bytes)
    }

    fn list_sorted_locked(g: &WorkDirInner) -> Vec<ReportFile> {
        let mut out = Vec::new();
        let Ok(rd) = fs::read_dir(&g.dir) else {
            return out;
        };
        for ent in rd.flatten() {
            let name = ent.file_name();
            let Some(name_str) = name.to_str() else { continue };
            if let Some(stem) = name_str.strip_suffix(EXT_ENVELOPE) {
                if let Ok(ts) = stem.parse::<i64>() {
                    out.push(ReportFile {
                        timestamp_ns: ts,
                        envelope_path: g.dir.join(name_str),
                        data_path: g.dir.join(format!("{ts}{EXT_DATA}")),
                        envelope: ReportFileProto::default(),
                    });
                }
            }
        }
        out.sort_by_key(|r| r.timestamp_ns);
        out
    }

    fn cleanup_locked(g: &WorkDirInner) {
        let reports = Self::list_sorted_locked(g);
        let mut total_bytes: u64 = 0;
        let mut sized: Vec<(ReportFile, u64)> = Vec::with_capacity(reports.len());
        for rf in reports {
            let sz = fs::metadata(&rf.envelope_path).map(|m| m.len()).unwrap_or(0)
                + fs::metadata(&rf.data_path).map(|m| m.len()).unwrap_or(0);
            total_bytes = total_bytes.saturating_add(sz);
            sized.push((rf, sz));
        }

        let mut remaining = sized.len();
        for (rf, sz) in sized {
            if remaining <= g.max_file_count && total_bytes <= g.max_disk_usage_bytes {
                break;
            }
            let _ = fs::remove_file(&rf.envelope_path);
            let _ = fs::remove_file(&rf.data_path);
            remaining = remaining.saturating_sub(1);
            total_bytes = total_bytes.saturating_sub(sz);
        }
    }
}

/// Duplicates an `OwnedFd` safely with `F_DUPFD_CLOEXEC`.
pub fn dup_cloexec(fd: &OwnedFd) -> io::Result<OwnedFd> {
    let new_fd = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
    if new_fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { OwnedFd::from_raw_fd(new_fd) })
}
