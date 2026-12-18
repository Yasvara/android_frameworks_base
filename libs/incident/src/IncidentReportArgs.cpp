/**
 * Copyright (c) 2016, The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#define LOG_TAG "dumpstate"

#include <android/os/IncidentReportArgs.h>

#include <log/log.h>
#include <yasvara_incident_rs.h>

namespace android {
namespace os {

IncidentReportArgs::IncidentReportArgs()
    :mSections(),
     mAll(false),
     mPrivacyPolicy(-1),
     mGzip(false)
{
}

IncidentReportArgs::IncidentReportArgs(const IncidentReportArgs& that)
    :mSections(that.mSections),
     mHeaders(that.mHeaders),
     mAll(that.mAll),
     mPrivacyPolicy(that.mPrivacyPolicy),
     mReceiverPkg(that.mReceiverPkg),
     mReceiverCls(that.mReceiverCls),
     mGzip(that.mGzip)
{
}

IncidentReportArgs::~IncidentReportArgs()
{
}

status_t
IncidentReportArgs::writeToParcel(Parcel* out) const
{
    if (out == nullptr) {
        return BAD_VALUE;
    }

    status_t err;

    err = out->writeInt32(mAll);
    if (err != NO_ERROR) {
        return err;
    }

    int32_t sectionCount = 0;
    if (yasvara_incident_checked_i32_count(
                mSections.size(), YASVARA_INCIDENT_MAX_SECTIONS, &sectionCount) !=
        YASVARA_INCIDENT_OK) {
        ALOGW("Section count %zu exceeds limit", mSections.size());
        return BAD_VALUE;
    }

    err = out->writeInt32(sectionCount);
    if (err != NO_ERROR) {
        return err;
    }

    for (set<int>::const_iterator it=mSections.begin(); it!=mSections.end(); it++) {
        err = out->writeInt32(*it);
        if (err != NO_ERROR) {
            return err;
        }
    }

    int32_t headerCount = 0;
    if (yasvara_incident_checked_i32_count(
                mHeaders.size(), YASVARA_INCIDENT_MAX_HEADERS, &headerCount) !=
        YASVARA_INCIDENT_OK) {
        ALOGW("Header count %zu exceeds limit", mHeaders.size());
        return BAD_VALUE;
    }

    err = out->writeInt32(headerCount);
    if (err != NO_ERROR) {
        return err;
    }

    for (vector<vector<uint8_t>>::const_iterator it = mHeaders.begin(); it != mHeaders.end(); it++) {
        if (yasvara_incident_validate_header_buffer(it->data(), it->size()) !=
            YASVARA_INCIDENT_OK) {
            ALOGW("Invalid header buffer of size %zu", it->size());
            return BAD_VALUE;
        }
        err = out->writeByteVector(*it);
        if (err != NO_ERROR) {
            return err;
        }
    }

    err = out->writeInt32(mPrivacyPolicy);
    if (err != NO_ERROR) {
        return err;
    }

    err = out->writeString16(String16(mReceiverPkg.c_str()));
    if (err != NO_ERROR) {
        return err;
    }

    err = out->writeString16(String16(mReceiverCls.c_str()));
    if (err != NO_ERROR) {
        return err;
    }

    err = out->writeInt32(mGzip);
    if (err != NO_ERROR) {
        return err;
    }

    return NO_ERROR;
}

status_t
IncidentReportArgs::readFromParcel(const Parcel* in)
{
    if (in == nullptr) {
        return BAD_VALUE;
    }

    status_t err;

    int32_t all;
    err = in->readInt32(&all);
    if (err != NO_ERROR) {
        return err;
    }
    mAll = yasvara_incident_normalize_bool_i32(all, mAll);

    mSections.clear();
    int32_t sectionCount;
    err = in->readInt32(&sectionCount);
    if (err != NO_ERROR) {
        return err;
    }
    if (yasvara_incident_validate_section_count(sectionCount, in->dataAvail()) !=
        YASVARA_INCIDENT_OK) {
        ALOGW("Rejected invalid parcel sectionCount=%d (avail=%zu)", sectionCount, in->dataAvail());
        return BAD_VALUE;
    }
    for (int i=0; i<sectionCount; i++) {
        int32_t section;
        err = in->readInt32(&section);
        if (err != NO_ERROR) {
            return err;
        }

        mSections.insert(section);
    }

    err = in->resizeOutVector<vector<uint8_t>>(&mHeaders);
    if (err != NO_ERROR) {
        return err;
    }
    int32_t checkedHeaderCount = 0;
    if (yasvara_incident_checked_i32_count(
                mHeaders.size(), YASVARA_INCIDENT_MAX_HEADERS, &checkedHeaderCount) !=
            YASVARA_INCIDENT_OK ||
        yasvara_incident_validate_header_count(checkedHeaderCount) != YASVARA_INCIDENT_OK) {
        ALOGW("Rejected invalid parcel header count=%zu", mHeaders.size());
        mHeaders.clear();
        return BAD_VALUE;
    }

    for (size_t i = 0; i < mHeaders.size(); i++) {
        err = in->readByteVector(&mHeaders[i]);
        if (err != NO_ERROR) {
            return err;
        }
        if (yasvara_incident_validate_header_buffer(mHeaders[i].data(), mHeaders[i].size()) !=
            YASVARA_INCIDENT_OK) {
            ALOGW("Rejected invalid parcel header[%zu] of size=%zu", i, mHeaders[i].size());
            return BAD_VALUE;
        }
    }

    int32_t privacyPolicy;
    err = in->readInt32(&privacyPolicy);
    if (err != NO_ERROR) {
        return err;
    }
    mPrivacyPolicy = privacyPolicy;

    mReceiverPkg = String8(in->readString16()).c_str();
    mReceiverCls = String8(in->readString16()).c_str();

    int32_t gzip;
    err = in->readInt32(&gzip);
    if (err != NO_ERROR) {
        return err;
    }
    mGzip = yasvara_incident_normalize_bool_i32(gzip, mGzip);

    return OK;
}

void
IncidentReportArgs::setAll(bool all)
{
    mAll = all;
    if (all) {
        mSections.clear();
    }
}

void
IncidentReportArgs::setPrivacyPolicy(int privacyPolicy)
{
    mPrivacyPolicy = privacyPolicy;
}

void
IncidentReportArgs::addSection(int section)
{
    if (!mAll) {
        mSections.insert(section);
    }
}

void
IncidentReportArgs::setReceiverPkg(const string& pkg)
{
    mReceiverPkg = pkg;
}

void
IncidentReportArgs::setReceiverCls(const string& cls)
{
    mReceiverCls = cls;
}

void
IncidentReportArgs::addHeader(const vector<uint8_t>& headerProto)
{
    if (yasvara_incident_validate_header_buffer(headerProto.data(), headerProto.size()) !=
        YASVARA_INCIDENT_OK) {
        ALOGW("Ignoring invalid header buffer of size %zu", headerProto.size());
        return;
    }
    mHeaders.push_back(headerProto);
}

void
IncidentReportArgs::setGzip(bool gzip)
{
    mGzip = gzip;
}

bool
IncidentReportArgs::containsSection(int section, bool specific) const
{
    if (!specific && yasvara_incident_section_match(mAll, false, false)) {
        return true;
    }
    const bool found = mSections.find(section) != mSections.end();
    return yasvara_incident_section_match(mAll, specific, found);
}

void
IncidentReportArgs::merge(const IncidentReportArgs& that)
{
    for (const vector<uint8_t>& header: that.mHeaders) {
        addHeader(header);
    }
    bool clearDstSections = false;
    bool copySrcSections = false;
    mAll = yasvara_incident_merge_all_flag(mAll, that.mAll, &clearDstSections, &copySrcSections);
    if (clearDstSections) {
        mSections.clear();
    } else if (copySrcSections) {
        for (set<int>::const_iterator it=that.mSections.begin();
                it!=that.mSections.end(); it++) {
            mSections.insert(*it);
        }
    }
}

}
}
