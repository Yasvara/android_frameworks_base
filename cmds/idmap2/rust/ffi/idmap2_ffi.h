// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#ifndef IDMAP2_RUST_FFI_IDMAP2_FFI_H_
#define IDMAP2_RUST_FFI_IDMAP2_FFI_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct Idmap2FfiTarget Idmap2FfiTarget;

typedef struct Idmap2FfiConstraint {
  uint32_t constraint_type;
  uint32_t constraint_value;
} Idmap2FfiConstraint;

typedef struct Idmap2FfiBytes {
  uint8_t* data;
  size_t len;
  char* error;
} Idmap2FfiBytes;

typedef struct Idmap2FfiString {
  char* value;
  char* error;
} Idmap2FfiString;

typedef struct Idmap2FfiU32Result {
  uint32_t value;
  bool ok;
  char* error;
} Idmap2FfiU32Result;

typedef struct Idmap2FfiFrroEntry {
  const char* resource_name;
  uint8_t data_type;
  uint32_t data_value;
  const char* string_data;   // nullable
  int32_t binary_fd;         // < 0 if absent
  int64_t binary_offset;
  int64_t binary_size;
  const char* configuration; // nullable
  bool is_nine_patch;
} Idmap2FfiFrroEntry;

typedef struct Idmap2FfiFrroInfo {
  char* package_name;
  char* overlay_name;
  char* target_package_name;
  char* target_overlayable;
  char* error;
} Idmap2FfiFrroInfo;

// Memory release helpers
void idmap2_ffi_bytes_free(Idmap2FfiBytes buf);
void idmap2_ffi_string_free(Idmap2FfiString str);
void idmap2_ffi_cstr_free(char* s);
void idmap2_ffi_frro_info_free(Idmap2FfiFrroInfo info);

// Target container lifecycle (for idmap2d caching)
Idmap2FfiTarget* idmap2_ffi_target_load(const char* target_path, char** out_error);
void idmap2_ffi_target_destroy(Idmap2FfiTarget* target);
Idmap2FfiU32Result idmap2_ffi_target_get_crc(const Idmap2FfiTarget* target);

// Overlay container CRC lookup
Idmap2FfiU32Result idmap2_ffi_overlay_get_crc(const char* overlay_path);

// Create .idmap v0x0B binary bytes from a loaded target container + overlay path
Idmap2FfiBytes idmap2_ffi_create_idmap(const Idmap2FfiTarget* target,
                                       const char* overlay_path,
                                       const char* overlay_name,
                                       uint32_t fulfilled_policies,
                                       bool enforce_overlayable,
                                       const Idmap2FfiConstraint* constraints,
                                       size_t constraints_len);

// Pretty-print or raw-print an .idmap buffer with full APK resource name resolution
Idmap2FfiString idmap2_ffi_dump_idmap(const uint8_t* idmap_data,
                                      size_t idmap_len,
                                      bool verbose);

// AssetManager2-backed `idmap2 lookup`
Idmap2FfiString idmap2_ffi_lookup(const char* const* idmap_paths,
                                  size_t idmap_paths_len,
                                  const char* config_str,
                                  const char* resid_str);

// Fabricated overlay (.frro) builder -> binary bytes
Idmap2FfiBytes idmap2_ffi_create_frro(const char* package_name,
                                      const char* overlay_name,
                                      const char* target_package_name,
                                      const char* target_overlayable,
                                      const char* frro_path,
                                      const Idmap2FfiFrroEntry* entries,
                                      size_t entries_len);

// Read FabricatedOverlayInfo from an existing .frro file on disk
Idmap2FfiFrroInfo idmap2_ffi_read_frro_info(const char* frro_path);

#ifdef __cplusplus
}
#endif

#endif  // IDMAP2_RUST_FFI_IDMAP2_FFI_H_
