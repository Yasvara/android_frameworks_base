// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Wire-exact Rust `IncidentReportArgs` matching `frameworks/base/libs/incident/src/IncidentReportArgs.cpp`.

use std::collections::BTreeSet;

use binder::binder_impl::BorrowedParcel;
use binder::StatusCode;

use crate::privacy::{cleanup_privacy_policy, PRIVACY_POLICY_UNSET};
use crate::proto::ReportEntryProto;

pub const MAX_SECTIONS: usize = 65_536;
pub const MAX_HEADERS: usize = 4_096;
pub const MAX_HEADER_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncidentReportArgs {
    pub all: bool,
    pub sections: BTreeSet<i32>,
    pub headers: Vec<Vec<u8>>,
    pub privacy_policy: i32,
    pub receiver_pkg: String,
    pub receiver_cls: String,
    pub gzip: bool,
}

impl Default for IncidentReportArgs {
    fn default() -> Self {
        Self {
            all: false,
            sections: BTreeSet::new(),
            headers: Vec::new(),
            privacy_policy: -1,
            receiver_pkg: String::new(),
            receiver_cls: String::new(),
            gzip: false,
        }
    }
}

impl IncidentReportArgs {
    /// Deserializes `IncidentReportArgs` from an AIDL transaction `BorrowedParcel`.
    ///
    /// Wire order matches `IncidentReportArgs::writeToParcel` / `readFromParcel`:
    /// `[i32 non_null_parcelable]` -> `all(i32)` -> `sectionCount(i32)` + `[i32; N]`
    /// -> `headerCount(i32)` + `[byte[]; M]` -> `privacyPolicy(i32)`
    /// -> `receiverPkg(String16)` -> `receiverCls(String16)` -> `gzip(i32)`.
    pub fn read_from_parcel(data: &BorrowedParcel<'_>) -> Result<Self, StatusCode> {
        let present: i32 = data.read()?;
        if present == 0 {
            return Err(StatusCode::UNEXPECTED_NULL);
        }

        let all_raw: i32 = data.read()?;
        let all = all_raw != 0;

        let section_count: i32 = data.read()?;
        if section_count < 0 || (section_count as usize) > MAX_SECTIONS {
            return Err(StatusCode::BAD_VALUE);
        }
        let mut sections = BTreeSet::new();
        for _ in 0..section_count {
            let sec: i32 = data.read()?;
            sections.insert(sec);
        }

        let header_count: i32 = data.read()?;
        if header_count < 0 || (header_count as usize) > MAX_HEADERS {
            return Err(StatusCode::BAD_VALUE);
        }
        let mut headers = Vec::with_capacity(header_count as usize);
        for _ in 0..header_count {
            let hdr: Option<Vec<u8>> = data.read()?;
            let bytes = hdr.unwrap_or_default();
            if bytes.len() > MAX_HEADER_BYTES {
                return Err(StatusCode::BAD_VALUE);
            }
            headers.push(bytes);
        }

        let privacy_policy: i32 = data.read()?;
        let receiver_pkg: String = data.read::<Option<String>>()?.unwrap_or_default();
        let receiver_cls: String = data.read::<Option<String>>()?.unwrap_or_default();
        let gzip_raw: i32 = data.read()?;
        let gzip = gzip_raw != 0;

        Ok(Self {
            all,
            sections,
            headers,
            privacy_policy,
            receiver_pkg,
            receiver_cls,
            gzip,
        })
    }

    pub fn from_report_entry(entry: &ReportEntryProto) -> Self {
        let mut args = Self {
            all: entry.all_sections,
            sections: BTreeSet::new(),
            headers: entry.headers.clone(),
            privacy_policy: entry.privacy_policy as i32,
            receiver_pkg: entry.pkg.clone(),
            receiver_cls: entry.cls.clone(),
            gzip: entry.gzip,
        };
        if !entry.all_sections {
            for &s in &entry.sections {
                args.sections.insert(s);
            }
        }
        args
    }

    pub fn to_report_entry(&self) -> ReportEntryProto {
        ReportEntryProto {
            pkg: self.receiver_pkg.clone(),
            cls: self.receiver_cls.clone(),
            privacy_policy: cleanup_privacy_policy(self.privacy_policy) as u32,
            all_sections: self.all,
            sections: if self.all {
                Vec::new()
            } else {
                self.sections.iter().copied().collect()
            },
            headers: self.headers.clone(),
            share_approved: false,
            gzip: self.gzip,
        }
    }

    #[inline]
    pub fn effective_privacy_policy(&self) -> u8 {
        if self.privacy_policy < 0 {
            cleanup_privacy_policy(PRIVACY_POLICY_UNSET as i32)
        } else {
            cleanup_privacy_policy(self.privacy_policy)
        }
    }

    #[inline]
    pub fn contains_section(&self, section_id: i32, requires_specific_mention: bool) -> bool {
        if self.all && !requires_specific_mention {
            return true;
        }
        self.sections.contains(&section_id)
    }

    pub fn merge(&mut self, other: &Self) {
        for hdr in &other.headers {
            if self.headers.len() < MAX_HEADERS && hdr.len() <= MAX_HEADER_BYTES {
                self.headers.push(hdr.clone());
            }
        }
        if other.all {
            self.all = true;
            self.sections.clear();
        } else if !self.all {
            for &s in &other.sections {
                self.sections.insert(s);
            }
        }
        // Keep the more permissive (lower numeric) privacy policy for the merged capture,
        // then filter down per-receiver at delivery time.
        let p_self = self.effective_privacy_policy();
        let p_other = other.effective_privacy_policy();
        self.privacy_policy = p_self.min(p_other) as i32;
        self.gzip |= other.gzip;
    }
}
