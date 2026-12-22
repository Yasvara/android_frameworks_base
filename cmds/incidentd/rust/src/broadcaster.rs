// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Approval workflow, `IIncidentCompanion` / `IIncidentAuthListener` Binder IPC,
//! and `IDropBoxManagerService` delivery, matching `Broadcaster.cpp`.

use std::collections::{BTreeSet, HashMap, HashSet};
use std::ffi::CStr;
use std::io::{Read, Write};
use std::sync::{Arc, Mutex, OnceLock, Weak};

use binder::binder_impl::{
    Binder, BorrowedParcel, IBinderInternal, InterfaceClass, Remotable, TransactionCode,
    FIRST_CALL_TRANSACTION, FLAG_ONEWAY,
};
use binder::{Interface, ParcelFileDescriptor, SpIBinder, Status, StatusCode};

use crate::args::IncidentReportArgs;
use crate::privacy::PRIVACY_POLICY_AUTOMATIC;
use crate::simd::Crc32cBuildHasher;
use crate::work_dir::{
    create_cloexec_pipe, ReportFile, WorkDirectory, DROPBOX_SENTINEL_CLS, DROPBOX_SENTINEL_PKG,
};

const INCIDENT_COMPANION_SERVICE: &str = "incidentcompanion";
const DROPBOX_SERVICE: &str = "dropbox";

const IINCIDENT_AUTH_LISTENER_DESC: &str = "android.os.IIncidentAuthListener";
const TX_AUTH_ON_REPORT_APPROVED: TransactionCode = FIRST_CALL_TRANSACTION;
const TX_AUTH_ON_REPORT_DENIED: TransactionCode = FIRST_CALL_TRANSACTION + 1;

// android.os.IIncidentCompanion transaction codes
const TX_COMPANION_AUTHORIZE_REPORT: TransactionCode = FIRST_CALL_TRANSACTION;
const TX_COMPANION_CANCEL_AUTHORIZATION: TransactionCode = FIRST_CALL_TRANSACTION + 1;
const TX_COMPANION_SEND_REPORT_READY: TransactionCode = FIRST_CALL_TRANSACTION + 2;

// com.android.internal.os.IDropBoxManagerService transaction codes
// 1 = addData, 2 = addFile
const TX_DROPBOX_ADD_FILE: TransactionCode = FIRST_CALL_TRANSACTION + 1;

/// Upper bound on tracked broadcast history entries to prevent unbounded memory/Binder retention.
const MAX_BROADCAST_HISTORY: usize = 256;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BroadcastStatus {
    Finished,
    Repeat,
    Backoff,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ReportKey {
    pub id: String,
    pub pkg: String,
    pub cls: String,
}

#[derive(Default)]
struct ReportBroadcastStatus {
    approval_sent: bool,
    ready_sent: bool,
    listener: Option<SpIBinder>,
}

struct BroadcasterState {
    last_sent: i64,
    history: HashMap<ReportKey, ReportBroadcastStatus, Crc32cBuildHasher>,
}

/// Callback invoked when `Broadcaster` needs to re-schedule a backlog pass.
pub type ScheduleBacklogFn = Arc<dyn Fn() + Send + Sync>;

pub struct Broadcaster {
    work_dir: Arc<WorkDirectory>,
    state: Mutex<BroadcasterState>,
    schedule_backlog: Mutex<Option<ScheduleBacklogFn>>,
}

impl Broadcaster {
    pub fn new(work_dir: Arc<WorkDirectory>) -> Arc<Self> {
        Arc::new(Self {
            work_dir,
            state: Mutex::new(BroadcasterState {
                last_sent: 0,
                history: HashMap::with_hasher(Crc32cBuildHasher),
            }),
            schedule_backlog: Mutex::new(None),
        })
    }

    pub fn set_schedule_backlog(&self, cb: ScheduleBacklogFn) {
        *self.schedule_backlog.lock().unwrap() = Some(cb);
    }

    pub fn reset(&self) {
        let mut s = self.state.lock().unwrap();
        s.last_sent = 0;
        s.history.clear();
    }

    pub fn clear_broadcasts(&self, pkg: &str, cls: &str, id: &str) {
        let key = ReportKey {
            id: id.to_string(),
            pkg: pkg.to_string(),
            cls: cls.to_string(),
        };
        let listener = {
            let mut s = self.state.lock().unwrap();
            s.history.remove(&key).and_then(|st| st.listener)
        };
        if let Some(cb) = listener {
            Self::cancel_authorization(&cb);
        }
    }

    pub fn clear_package_broadcasts(&self, pkg: &str) {
        let listeners: Vec<SpIBinder> = {
            let mut s = self.state.lock().unwrap();
            let mut removed = Vec::new();
            s.history.retain(|k, v| {
                if k.pkg == pkg {
                    if let Some(l) = v.listener.take() {
                        removed.push(l);
                    }
                    false
                } else {
                    true
                }
            });
            removed
        };
        for cb in listeners {
            Self::cancel_authorization(&cb);
        }
    }

    pub fn send_broadcasts(self: &Arc<Self>) -> BroadcastStatus {
        let files = match self.work_dir.get_reports(0) {
            Ok(f) => f,
            Err(_) => return BroadcastStatus::Finished,
        };

        let mut last_sent = self.state.lock().unwrap().last_sent;
        let mut ready_broadcasts = BTreeSet::new();

        // Prune broadcast history entries whose report files have been deleted or evicted.
        let active_ids: HashSet<String, Crc32cBuildHasher> =
            files.iter().map(|rf| rf.id()).collect();
        let stale_listeners: Vec<SpIBinder> = {
            let mut s = self.state.lock().unwrap();
            let mut removed = Vec::new();
            s.history.retain(|k, v| {
                if active_ids.contains(&k.id) {
                    true
                } else {
                    if let Some(l) = v.listener.take() {
                        removed.push(l);
                    }
                    false
                }
            });
            removed
        };
        for cb in stale_listeners {
            Self::cancel_authorization(&cb);
        }

        for mut rf in files {
            if rf.load_envelope().is_err() {
                continue;
            }
            if !rf.envelope.completed {
                continue;
            }

            let id = rf.id();
            let mut has_approval_pending = false;

            for rep in &rf.envelope.reports {
                let approved = rep.privacy_policy == PRIVACY_POLICY_AUTOMATIC as u32
                    || rep.share_approved;
                let key = ReportKey {
                    id: id.clone(),
                    pkg: rep.pkg.clone(),
                    cls: rep.cls.clone(),
                };

                if approved {
                    let already_sent = self
                        .state
                        .lock()
                        .unwrap()
                        .history
                        .get(&key)
                        .map(|st| st.ready_sent)
                        .unwrap_or(false);
                    if !already_sent {
                        if rep.pkg == DROPBOX_SENTINEL_PKG && rep.cls == DROPBOX_SENTINEL_CLS {
                            let args = IncidentReportArgs::from_report_entry(rep);
                            if !self.send_to_dropbox(&rf, &args) {
                                return BroadcastStatus::Backoff;
                            }
                        } else {
                            ready_broadcasts.insert(key);
                        }
                    }
                } else {
                    let already_sent = self
                        .state
                        .lock()
                        .unwrap()
                        .history
                        .get(&key)
                        .map(|st| st.approval_sent)
                        .unwrap_or(false);
                    if !already_sent {
                        if !self.send_approval_request(&key) {
                            return BroadcastStatus::Backoff;
                        }
                        has_approval_pending = true;
                    }
                }
            }

            last_sent = rf.timestamp_ns;
            if !has_approval_pending {
                self.state.lock().unwrap().last_sent = last_sent;
            }
        }

        for key in ready_broadcasts {
            if !self.send_report_ready_broadcast(&key) {
                return BroadcastStatus::Backoff;
            }
        }

        if self.work_dir.has_more(last_sent) {
            BroadcastStatus::Repeat
        } else {
            BroadcastStatus::Finished
        }
    }

    fn send_approval_request(self: &Arc<Self>, key: &ReportKey) -> bool {
        let Some(companion) = binder::check_service(INCIDENT_COMPANION_SERVICE) else {
            return false;
        };
        let listener = ConsentListener {
            broadcaster: Arc::downgrade(self),
            key: key.clone(),
        };
        let listener_binder = Binder::new(listener).as_binder();

        let res = companion.transact(TX_COMPANION_AUTHORIZE_REPORT, FLAG_ONEWAY, |mut data| {
            data.write(&0i32)?; // callingUid
            data.write(&key.pkg)?;
            data.write(&key.cls)?;
            data.write(&key.id)?;
            data.write(&0i32)?; // flags
            data.write(&listener_binder)
        });
        if res.is_err() {
            return false;
        }

        let mut s = self.state.lock().unwrap();
        if !s.history.contains_key(key) && s.history.len() >= MAX_BROADCAST_HISTORY {
            if let Some(evict_key) = s.history.keys().next().cloned() {
                s.history.remove(&evict_key);
            }
        }
        let st = s.history.entry(key.clone()).or_default();
        st.approval_sent = true;
        st.listener = Some(listener_binder);
        true
    }

    fn cancel_authorization(listener: &SpIBinder) {
        if let Some(companion) = binder::check_service(INCIDENT_COMPANION_SERVICE) {
            let _ = companion.transact(
                TX_COMPANION_CANCEL_AUTHORIZATION,
                FLAG_ONEWAY,
                |mut data| data.write(listener),
            );
        }
    }

    fn send_report_ready_broadcast(&self, key: &ReportKey) -> bool {
        let Some(companion) = binder::check_service(INCIDENT_COMPANION_SERVICE) else {
            return false;
        };
        let res = companion.transact(TX_COMPANION_SEND_REPORT_READY, FLAG_ONEWAY, |mut data| {
            data.write(&key.pkg)?;
            data.write(&key.cls)
        });
        if res.is_err() {
            return false;
        }
        let mut s = self.state.lock().unwrap();
        if !s.history.contains_key(key) && s.history.len() >= MAX_BROADCAST_HISTORY {
            if let Some(evict_key) = s.history.keys().next().cloned() {
                s.history.remove(&evict_key);
            }
        }
        s.history.entry(key.clone()).or_default().ready_sent = true;
        true
    }

    fn send_to_dropbox(&self, rf: &ReportFile, args: &IncidentReportArgs) -> bool {
        let Some(dropbox) = binder::check_service(DROPBOX_SERVICE) else {
            return false;
        };
        let Ok((read_fd, write_fd)) = create_cloexec_pipe() else {
            return true;
        };

        let rf_clone = rf.clone();
        let args_clone = args.clone();
        std::thread::spawn(move || {
            let _ = rf_clone.stream_filtered_to_fd(write_fd, &args_clone);
        });

        let pfd = ParcelFileDescriptor::new(read_fd);
        let reply = dropbox.transact(TX_DROPBOX_ADD_FILE, 0, |mut data| {
            data.write("incident")?;
            data.write(&pfd)?;
            data.write(&0i32) // flags
        });
        drop(pfd);

        match reply {
            Ok(rep) => {
                let status: Result<Status, _> = rep.borrowed_ref().read();
                if status.map(|s| s.is_ok()).unwrap_or(false) {
                    self.work_dir
                        .commit(&rf.id(), DROPBOX_SENTINEL_PKG, DROPBOX_SENTINEL_CLS);
                    true
                } else {
                    false
                }
            }
            Err(_) => false,
        }
    }

    fn on_report_approved(&self, key: &ReportKey) {
        {
            let mut s = self.state.lock().unwrap();
            if let Some(st) = s.history.get_mut(key) {
                st.listener = None;
            }
        }
        if let Some((mut rf, _)) = self.work_dir.get_report(&key.pkg, &key.cls, &key.id) {
            if rf.mark_approved(&key.pkg, &key.cls) {
                let _ = rf.save_envelope();
            }
        }
        if let Some(cb) = self.schedule_backlog.lock().unwrap().as_ref() {
            cb();
        }
    }

    fn on_report_denied(&self, key: &ReportKey) {
        {
            let mut s = self.state.lock().unwrap();
            s.history.remove(key);
        }
        self.work_dir.commit(&key.id, &key.pkg, &key.cls);
    }
}

struct ConsentListener {
    broadcaster: Weak<Broadcaster>,
    key: ReportKey,
}

impl Interface for ConsentListener {}

impl Remotable for ConsentListener {
    fn get_descriptor() -> &'static str {
        IINCIDENT_AUTH_LISTENER_DESC
    }

    fn on_transact(
        &self,
        code: TransactionCode,
        _data: &BorrowedParcel<'_>,
        _reply: &mut BorrowedParcel<'_>,
    ) -> Result<(), StatusCode> {
        match code {
            TX_AUTH_ON_REPORT_APPROVED => {
                if let Some(b) = self.broadcaster.upgrade() {
                    b.on_report_approved(&self.key);
                }
                Ok(())
            }
            TX_AUTH_ON_REPORT_DENIED => {
                if let Some(b) = self.broadcaster.upgrade() {
                    b.on_report_denied(&self.key);
                }
                Ok(())
            }
            _ => Err(StatusCode::UNKNOWN_TRANSACTION),
        }
    }

    fn on_dump(&self, _writer: &mut dyn Write, _args: &[&CStr]) -> Result<(), StatusCode> {
        Ok(())
    }

    fn on_shell_command(
        &self,
        _stdin: &mut dyn Read,
        _stdout: &mut dyn Write,
        _stderr: &mut dyn Write,
        _args: &[&CStr],
    ) -> Result<(), StatusCode> {
        Err(StatusCode::INVALID_OPERATION)
    }

    fn get_class() -> InterfaceClass {
        static CLASS: OnceLock<InterfaceClass> = OnceLock::new();
        *CLASS.get_or_init(|| InterfaceClass::new::<Binder<Self>>())
    }
}
