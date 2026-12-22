// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#include "idmap2_ffi.h"

#include <cstdlib>
#include <cstring>
#include <fstream>
#include <memory>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#include "android-base/stringprintf.h"
#include "android-base/unique_fd.h"
#include "androidfw/ApkAssets.h"
#include "androidfw/AssetManager2.h"
#include "androidfw/ConfigDescription.h"
#include "androidfw/ResourceTypes.h"
#include "idmap2/BinaryStreamVisitor.h"
#include "idmap2/FabricatedOverlay.h"
#include "idmap2/Idmap.h"
#include "idmap2/PrettyPrintVisitor.h"
#include "idmap2/RawPrintVisitor.h"
#include "idmap2/ResourceContainer.h"
#include "idmap2/Result.h"

using android::ApkAssets;
using android::AssetManager2;
using android::ConfigDescription;
using android::Res_value;
using android::ResStringPool;
using android::base::StringPrintf;
using android::idmap2::BinaryStreamVisitor;
using android::idmap2::Error;
using android::idmap2::FabricatedOverlay;
using android::idmap2::FabricatedOverlayContainer;
using android::idmap2::Idmap;
using android::idmap2::IdmapConstraint;
using android::idmap2::IdmapConstraints;
using android::idmap2::IdmapHeader;
using android::idmap2::OverlayResourceContainer;
using android::idmap2::PrettyPrintVisitor;
using android::idmap2::RawPrintVisitor;
using android::idmap2::ResourceId;
using android::idmap2::Result;
using android::idmap2::TargetResourceContainer;

struct Idmap2FfiTarget {
  std::unique_ptr<TargetResourceContainer> container;
};

namespace {

char* DupStr(const std::string& s) {
  char* out = static_cast<char*>(std::malloc(s.size() + 1));
  if (out != nullptr) {
    std::memcpy(out, s.data(), s.size());
    out[s.size()] = '\0';
  }
  return out;
}

Result<ResourceId> ParseResReference(const AssetManager2& am, const std::string& res,
                                     const std::string& fallback_package) {
  static constexpr int kBaseHex = 16;
  char* endptr = nullptr;
  const ResourceId parsed_resid = static_cast<ResourceId>(std::strtoul(res.c_str(), &endptr, kBaseHex));
  if (endptr != res.c_str() && *endptr == '\0') {
    return parsed_resid;
  }
  if (auto resid = am.GetResourceId(res, "", fallback_package); resid.has_value()) {
    return *resid;
  }
  return Error("failed to obtain resource id for %s", res.c_str());
}

void PrintLookupValue(AssetManager2* const am, const AssetManager2::SelectedValue& value,
                      std::string* const out) {
  switch (value.type) {
    case Res_value::TYPE_INT_DEC:
      out->append(StringPrintf("%d", value.data));
      break;
    case Res_value::TYPE_INT_HEX:
      out->append(StringPrintf("0x%08x", value.data));
      break;
    case Res_value::TYPE_INT_BOOLEAN:
      out->append(value.data != 0 ? "true" : "false");
      break;
    case Res_value::TYPE_STRING: {
      const ResStringPool* pool = am->GetStringPoolForCookie(value.cookie);
      out->append("\"");
      if (pool != nullptr) {
        if (auto str = pool->string8ObjectAt(value.data); str.has_value()) {
          out->append(str->c_str());
        }
      }
      out->append("\"");
    } break;
    default:
      out->append(StringPrintf("dataType=0x%02x data=0x%08x", value.type, value.data));
      break;
  }
}

Result<std::string> GetLookupValue(AssetManager2* const am, ResourceId resid) {
  auto value = am->GetResource(resid);
  if (!value.has_value()) {
    return Error("no resource 0x%08x in asset manager", resid);
  }

  std::string out;
  out.append(StringPrintf("cookie=%d ", value->cookie));
  out.append("config='");
  out.append(value->config.toString().c_str());
  out.append("' value=");

  if (value->type == Res_value::TYPE_REFERENCE) {
    auto bag_result = am->GetBag(static_cast<uint32_t>(value->data));
    if (!bag_result.has_value()) {
      out.append(StringPrintf("dataType=0x%02x data=0x%08x", value->type, value->data));
      return out;
    }

    out.append("[");
    const android::ResolvedBag* bag = bag_result.value();
    for (size_t i = 0; i < bag->entry_count; ++i) {
      AssetManager2::SelectedValue entry(bag, bag->entries[i]);
      if (am->ResolveReference(entry).has_value()) {
        out.append(StringPrintf("Error: dataType=0x%02x data=0x%08x", entry.type, entry.data));
        continue;
      }
      PrintLookupValue(am, entry, &out);
      if (i != bag->entry_count - 1) {
        out.append(", ");
      }
    }
    out.append("]");
  } else {
    PrintLookupValue(am, *value, &out);
  }

  return out;
}

}  // namespace

extern "C" {

void idmap2_ffi_bytes_free(Idmap2FfiBytes buf) {
  std::free(buf.data);
  std::free(buf.error);
}

void idmap2_ffi_string_free(Idmap2FfiString str) {
  std::free(str.value);
  std::free(str.error);
}

void idmap2_ffi_cstr_free(char* s) {
  std::free(s);
}

void idmap2_ffi_frro_info_free(Idmap2FfiFrroInfo info) {
  std::free(info.package_name);
  std::free(info.overlay_name);
  std::free(info.target_package_name);
  std::free(info.target_overlayable);
  std::free(info.error);
}

Idmap2FfiTarget* idmap2_ffi_target_load(const char* target_path, char** out_error) {
  if (out_error != nullptr) {
    *out_error = nullptr;
  }
  if (target_path == nullptr) {
    if (out_error != nullptr) {
      *out_error = DupStr("null target path");
    }
    return nullptr;
  }
  auto res = TargetResourceContainer::FromPath(std::string(target_path));
  if (!res) {
    if (out_error != nullptr) {
      *out_error = DupStr(res.GetErrorMessage());
    }
    return nullptr;
  }
  auto* handle = new Idmap2FfiTarget{std::move(*res)};
  return handle;
}

void idmap2_ffi_target_destroy(Idmap2FfiTarget* target) {
  delete target;
}

Idmap2FfiU32Result idmap2_ffi_target_get_crc(const Idmap2FfiTarget* target) {
  Idmap2FfiU32Result out{0, false, nullptr};
  if (target == nullptr || !target->container) {
    out.error = DupStr("null target container");
    return out;
  }
  auto crc = target->container->GetCrc();
  if (!crc) {
    out.error = DupStr(crc.GetErrorMessage());
    return out;
  }
  out.value = *crc;
  out.ok = true;
  return out;
}

Idmap2FfiU32Result idmap2_ffi_overlay_get_crc(const char* overlay_path) {
  Idmap2FfiU32Result out{0, false, nullptr};
  if (overlay_path == nullptr) {
    out.error = DupStr("null overlay path");
    return out;
  }
  auto overlay = OverlayResourceContainer::FromPath(std::string(overlay_path));
  if (!overlay) {
    out.error = DupStr(overlay.GetErrorMessage());
    return out;
  }
  auto crc = (*overlay)->GetCrc();
  if (!crc) {
    out.error = DupStr(crc.GetErrorMessage());
    return out;
  }
  out.value = *crc;
  out.ok = true;
  return out;
}

Idmap2FfiBytes idmap2_ffi_create_idmap(const Idmap2FfiTarget* target,
                                       const char* overlay_path,
                                       const char* overlay_name,
                                       uint32_t fulfilled_policies,
                                       bool enforce_overlayable,
                                       const Idmap2FfiConstraint* constraints,
                                       size_t constraints_len) {
  Idmap2FfiBytes out{nullptr, 0, nullptr};
  if (target == nullptr || !target->container || overlay_path == nullptr) {
    out.error = DupStr("invalid arguments to create_idmap");
    return out;
  }

  auto overlay = OverlayResourceContainer::FromPath(std::string(overlay_path));
  if (!overlay) {
    out.error = DupStr("failed to load overlay '" + std::string(overlay_path) +
                       "': " + overlay.GetErrorMessage());
    return out;
  }

  auto idmap_constraints = std::make_unique<IdmapConstraints>();
  if (constraints != nullptr) {
    for (size_t i = 0; i < constraints_len; ++i) {
      IdmapConstraint c{};
      c.constraint_type = constraints[i].constraint_type;
      c.constraint_value = constraints[i].constraint_value;
      idmap_constraints->constraints.insert(c);
    }
  }

  const std::string name_str = overlay_name != nullptr ? std::string(overlay_name) : std::string();
  const auto idmap = Idmap::FromContainers(
      *target->container, **overlay, name_str,
      static_cast<android::ResTable_overlayable_policy_header::PolicyBitmask>(fulfilled_policies),
      enforce_overlayable, std::move(idmap_constraints));
  if (!idmap) {
    out.error = DupStr(idmap.GetErrorMessage());
    return out;
  }

  std::ostringstream oss(std::ios::binary);
  BinaryStreamVisitor visitor(oss);
  (*idmap)->accept(&visitor);
  const std::string serialized = oss.str();

  if (!serialized.empty()) {
    uint8_t* raw = static_cast<uint8_t*>(std::malloc(serialized.size()));
    if (raw == nullptr) {
      out.error = DupStr("out of memory serializing idmap");
      return out;
    }
    std::memcpy(raw, serialized.data(), serialized.size());
    out.data = raw;
    out.len = serialized.size();
  }
  return out;
}

Idmap2FfiString idmap2_ffi_dump_idmap(const uint8_t* idmap_data,
                                      size_t idmap_len,
                                      bool verbose) {
  Idmap2FfiString out{nullptr, nullptr};
  if (idmap_data == nullptr || idmap_len == 0) {
    out.error = DupStr("empty idmap buffer");
    return out;
  }

  std::string raw(reinterpret_cast<const char*>(idmap_data), idmap_len);
  std::istringstream iss(raw, std::ios::binary);
  const auto idmap = Idmap::FromBinaryStream(iss);
  if (!idmap) {
    out.error = DupStr(idmap.GetErrorMessage());
    return out;
  }

  std::ostringstream oss;
  if (verbose) {
    RawPrintVisitor visitor(oss);
    (*idmap)->accept(&visitor);
  } else {
    PrettyPrintVisitor visitor(oss);
    (*idmap)->accept(&visitor);
  }
  out.value = DupStr(oss.str());
  return out;
}

Idmap2FfiString idmap2_ffi_lookup(const char* const* idmap_paths,
                                  size_t idmap_paths_len,
                                  const char* config_str,
                                  const char* resid_str) {
  Idmap2FfiString out{nullptr, nullptr};
  if (idmap_paths == nullptr || idmap_paths_len == 0 || config_str == nullptr ||
      resid_str == nullptr) {
    out.error = DupStr("invalid lookup arguments");
    return out;
  }

  ConfigDescription config;
  if (!ConfigDescription::Parse(config_str, &config)) {
    out.error = DupStr("failed to parse config");
    return out;
  }

  std::vector<AssetManager2::ApkAssetsPtr> apk_assets;
  std::string target_path;
  std::string target_package_name;

  for (size_t i = 0; i < idmap_paths_len; ++i) {
    if (idmap_paths[i] == nullptr) {
      out.error = DupStr("null idmap path in lookup arguments");
      return out;
    }
    const std::string idmap_path = idmap_paths[i];
    std::ifstream fin(idmap_path, std::ios::binary);
    auto idmap_header = IdmapHeader::FromBinaryStream(fin);
    fin.close();
    if (!idmap_header) {
      out.error = DupStr("failed to read idmap from " + idmap_path);
      return out;
    }

    if (i == 0) {
      target_path = idmap_header->GetTargetPath();
      auto target_apk = ApkAssets::Load(target_path);
      if (!target_apk) {
        out.error = DupStr("failed to read target apk from " + target_path);
        return out;
      }
      apk_assets.push_back(std::move(target_apk));

      auto overlay = OverlayResourceContainer::FromPath(idmap_header->GetOverlayPath());
      if (!overlay) {
        out.error = DupStr(overlay.GetErrorMessage());
        return out;
      }
      auto manifest_info = (*overlay)->FindOverlayInfo(idmap_header->GetOverlayName());
      if (!manifest_info) {
        out.error = DupStr(manifest_info.GetErrorMessage());
        return out;
      }
      target_package_name = manifest_info->target_package;
    } else if (target_path != idmap_header->GetTargetPath()) {
      out.error = DupStr(StringPrintf(
          "different target APKs (expected target APK %s but %s has target APK %s)",
          target_path.c_str(), idmap_path.c_str(), idmap_header->GetTargetPath().c_str()));
      return out;
    }

    auto overlay_apk = ApkAssets::LoadOverlay(idmap_path, nullptr);
    if (!overlay_apk) {
      out.error = DupStr("failed to read overlay apk from " + idmap_header->GetOverlayPath());
      return out;
    }
    apk_assets.push_back(std::move(overlay_apk));
  }

  AssetManager2 am(apk_assets, config);
  const Result<ResourceId> resid = ParseResReference(am, resid_str, target_package_name);
  if (!resid) {
    out.error = DupStr("failed to parse resource ID: " + resid.GetErrorMessage());
    return out;
  }

  const Result<std::string> value = GetLookupValue(&am, *resid);
  if (!value) {
    out.error = DupStr(StringPrintf("resource 0x%08x not found: %s", *resid,
                                    value.GetErrorMessage().c_str()));
    return out;
  }

  out.value = DupStr(*value);
  return out;
}

Idmap2FfiBytes idmap2_ffi_create_frro(const char* package_name,
                                      const char* overlay_name,
                                      const char* target_package_name,
                                      const char* target_overlayable,
                                      const char* frro_path,
                                      const Idmap2FfiFrroEntry* entries,
                                      size_t entries_len) {
  Idmap2FfiBytes out{nullptr, 0, nullptr};
  if (package_name == nullptr || overlay_name == nullptr || target_package_name == nullptr ||
      frro_path == nullptr) {
    out.error = DupStr("invalid arguments to create_frro");
    return out;
  }

  FabricatedOverlay::Builder builder(package_name, overlay_name, target_package_name);
  if (target_overlayable != nullptr && target_overlayable[0] != '\0') {
    builder.SetOverlayable(target_overlayable);
  }
  builder.setFrroPath(frro_path);

  if (entries != nullptr) {
    for (size_t i = 0; i < entries_len; ++i) {
      const auto& e = entries[i];
      const std::string res_name = e.resource_name != nullptr ? e.resource_name : "";
      const std::string cfg = e.configuration != nullptr ? e.configuration : "";
      if (e.data_type == Res_value::TYPE_STRING) {
        const std::string str_val = e.string_data != nullptr ? e.string_data : "";
        builder.SetResourceValue(res_name, e.data_type, str_val, cfg);
      } else if (e.binary_fd >= 0) {
        if (e.binary_offset < 0 || e.binary_size < 0) {
          out.error = DupStr("negative binary offset or size for frro entry");
          return out;
        }
        builder.SetResourceValue(res_name, android::base::borrowed_fd(e.binary_fd),
                                 static_cast<off64_t>(e.binary_offset),
                                 static_cast<size_t>(e.binary_size), cfg, e.is_nine_patch);
      } else {
        builder.SetResourceValue(res_name, e.data_type, e.data_value, cfg);
      }
    }
  }

  const auto frro = builder.Build();
  if (!frro) {
    out.error = DupStr(frro.GetErrorMessage());
    return out;
  }

  std::ostringstream oss(std::ios::binary);
  auto write_res = frro->ToBinaryStream(oss);
  if (!write_res) {
    out.error = DupStr(write_res.GetErrorMessage());
    return out;
  }

  const std::string serialized = oss.str();
  if (!serialized.empty()) {
    uint8_t* raw = static_cast<uint8_t*>(std::malloc(serialized.size()));
    if (raw == nullptr) {
      out.error = DupStr("out of memory serializing frro");
      return out;
    }
    std::memcpy(raw, serialized.data(), serialized.size());
    out.data = raw;
    out.len = serialized.size();
  }
  return out;
}

Idmap2FfiFrroInfo idmap2_ffi_read_frro_info(const char* frro_path) {
  Idmap2FfiFrroInfo out{nullptr, nullptr, nullptr, nullptr, nullptr};
  if (frro_path == nullptr) {
    out.error = DupStr("null frro path");
    return out;
  }
  const auto overlay = FabricatedOverlayContainer::FromPath(std::string(frro_path));
  if (!overlay) {
    out.error = DupStr(overlay.GetErrorMessage());
    return out;
  }
  auto info = (*overlay)->GetManifestInfo();
  out.package_name = DupStr(info.package_name);
  out.overlay_name = DupStr(info.name);
  out.target_package_name = DupStr(info.target_package);
  out.target_overlayable = DupStr(info.target_name);
  return out;
}

}  // extern "C"
