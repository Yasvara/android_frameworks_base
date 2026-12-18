// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Status codes returned by yasvara_incident_rs FFI helpers.
enum {
    YASVARA_INCIDENT_OK = 0,
    YASVARA_INCIDENT_ERR_NULL_PTR = -1,
    YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS = -2,
    YASVARA_INCIDENT_ERR_INVALID_COUNT = -3,
    YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT = -4,
    YASVARA_INCIDENT_ERR_VARINT_OVERFLOW = -5,
    YASVARA_INCIDENT_ERR_TRUNCATED = -6,
    YASVARA_INCIDENT_ERR_SIZE_LIMIT = -7,
};

// Defensive upper bounds for parcel/header/string validation.
enum {
    YASVARA_INCIDENT_MAX_SECTIONS = 65536,
    YASVARA_INCIDENT_MAX_HEADERS = 4096,
    YASVARA_INCIDENT_MAX_HEADER_BYTES = 16 * 1024 * 1024,
    YASVARA_INCIDENT_MAX_STRING_BYTES = 4096,
};

// Parsed zero-copy view over a serialized android.os.IncidentHeaderProto buffer.
typedef struct YasvaraIncidentHeaderView {
    bool has_alert_id;
    int64_t alert_id;
    bool has_reason;
    size_t reason_offset;
    size_t reason_len;
    bool has_config_key;
    int32_t config_key_uid;
    int64_t config_key_id;
    bool has_trigger_details;
    size_t trigger_details_offset;
    size_t trigger_details_len;
    uint32_t unknown_field_count;
} YasvaraIncidentHeaderView;

// Validates a header byte buffer pointer and length against null/overflow/size limits.
// An empty buffer (len == 0) is valid even if buf is NULL.
int32_t yasvara_incident_validate_header_buffer(const uint8_t* buf, size_t len);

// Bounds-checked copy of a header byte buffer into dst[0..dst_cap].
int32_t yasvara_incident_copy_header_bytes(
        const uint8_t* src,
        size_t src_len,
        uint8_t* dst,
        size_t dst_cap,
        size_t* out_written);

// Parses and validates a serialized android.os.IncidentHeaderProto wire buffer.
int32_t yasvara_incident_parse_header_proto(
        const uint8_t* buf,
        size_t len,
        YasvaraIncidentHeaderView* out);

// Validates a parcel section count against negative values, max limits, and remaining bytes.
int32_t yasvara_incident_validate_section_count(int32_t count, size_t remaining_bytes);

// Validates a parcel or merged header count against negative values and max limits.
int32_t yasvara_incident_validate_header_count(int32_t count);

// Checked conversion from size_t to int32_t bounded by max_allowed for parcel serialization.
int32_t yasvara_incident_checked_i32_count(size_t count, size_t max_allowed, int32_t* out);

// Evaluates section inclusion for (all, specific, found_in_sections).
bool yasvara_incident_section_match(bool all, bool specific, bool found_in_sections);

// Evaluates section inclusion against a sorted slice of section IDs.
bool yasvara_incident_section_filter_contains(
        bool all,
        bool specific,
        const int32_t* sections,
        size_t sections_len,
        int32_t target_section);

// Batch-filters candidate section IDs against (all, sorted sections) into out_matched.
int32_t yasvara_incident_filter_sections(
        bool all,
        const int32_t* sections,
        size_t sections_len,
        const int32_t* candidates,
        size_t candidates_len,
        int32_t* out_matched,
        size_t out_cap,
        size_t* out_count);

// Bounded NUL-terminated C-string validation; rejects NULL and strings exceeding max_len.
int32_t yasvara_incident_validate_cstr(const char* ptr, size_t max_len, size_t* out_len);

// Normalizes a parcel int32 boolean flag while preserving existing readFromParcel semantics.
bool yasvara_incident_normalize_bool_i32(int32_t raw, bool current);

// Returns true if policy matches one of the defined INCIDENT_REPORT_PRIVACY_POLICY_* values.
bool yasvara_incident_is_known_privacy_policy(int32_t policy);

// Computes the merged `all` state and section-update actions for IncidentReportArgs::merge.
bool yasvara_incident_merge_all_flag(
        bool dst_all,
        bool src_all,
        bool* out_clear_dst_sections,
        bool* out_copy_src_sections);

#ifdef __cplusplus
}  // extern "C"
#endif
