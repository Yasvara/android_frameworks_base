/*
 * Copyright (C) 2019 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include "path.h"

#include <android-base/logging.h>
#include <yasvara_incremental_core.h>

#include <cstring>
#include <limits>
#include <memory>

#include <dirent.h>
#include <stdlib.h>
#include <sys/types.h>
#include <unistd.h>

using namespace std::literals;

namespace android::incremental::path {

bool PathCharsLess::operator()(char l, char r) const {
    int ll = l == '/' ? std::numeric_limits<char>::min() - 1 : l;
    int rr = r == '/' ? std::numeric_limits<char>::min() - 1 : r;
    return ll < rr;
}

bool PathLess::operator()(std::string_view l, std::string_view r) const {
    return yasvara_incfs_path_less(reinterpret_cast<const uint8_t*>(l.data()), l.size(),
                                   reinterpret_cast<const uint8_t*>(r.data()), r.size());
}

static void preparePathComponent(std::string_view& path, bool trimAll) {
    size_t offset = 0;
    size_t len = 0;
    yasvara_incfs_path_prepare_component(reinterpret_cast<const uint8_t*>(path.data()), path.size(),
                                         trimAll, &offset, &len);
    path = path.substr(offset, len);
}

void details::append_next_path(std::string& target, std::string_view path) {
    preparePathComponent(path, !target.empty());
    if (path.empty()) {
        return;
    }
    if (!target.empty() && !target.ends_with('/')) {
        target.push_back('/');
    }
    target += path;
}

std::string_view relativize(std::string_view parent, std::string_view nested) {
    size_t offset = 0;
    size_t len = 0;
    if (!yasvara_incfs_path_relativize(reinterpret_cast<const uint8_t*>(parent.data()),
                                       parent.size(),
                                       reinterpret_cast<const uint8_t*>(nested.data()),
                                       nested.size(), &offset, &len)) {
        return nested;
    }
    return nested.substr(offset, len);
}

bool isAbsolute(std::string_view path) {
    return !path.empty() && path[0] == '/';
}

std::string normalize(std::string_view path) {
    if (path.empty() || path.starts_with("../"sv)) {
        return {};
    }

    char cwdBuf[PATH_MAX];
    const uint8_t* basePtr = nullptr;
    size_t baseLen = 0;
    if (!isAbsolute(path)) {
        if (!::getcwd(cwdBuf, sizeof(cwdBuf))) {
            return {};
        }
        basePtr = reinterpret_cast<const uint8_t*>(cwdBuf);
        baseLen = std::strlen(cwdBuf);
    }

    std::string result(baseLen + path.size() + 2, '\0');
    const ssize_t outLen = yasvara_incfs_path_normalize(
            basePtr, baseLen, reinterpret_cast<const uint8_t*>(path.data()), path.size(),
            reinterpret_cast<uint8_t*>(result.data()), result.size());
    if (outLen <= 0) {
        return {};
    }
    result.resize(static_cast<size_t>(outLen));
    return result;
}

std::string_view basename(std::string_view path) {
    size_t offset = 0;
    size_t len = 0;
    switch (yasvara_incfs_path_basename(reinterpret_cast<const uint8_t*>(path.data()), path.size(),
                                        &offset, &len)) {
        case 1:
            return "/"sv;
        case 2:
            return path.substr(offset, len);
        default:
            return {};
    }
}

std::string_view dirname(std::string_view path) {
    size_t offset = 0;
    size_t len = 0;
    switch (yasvara_incfs_path_dirname(reinterpret_cast<const uint8_t*>(path.data()), path.size(),
                                       &offset, &len)) {
        case 1:
            return "/"sv;
        case 2:
            return "."sv;
        case 3:
            return path.substr(offset, len);
        default:
            return {};
    }
}

details::CStrWrapper::CStrWrapper(std::string_view sv) {
    auto is_string_view_nul_terminated = [](std::string_view sv) {
        // NOTE(ag/38334313): `sv.data()[sv.size()]` is used instead of
        // `sv[sv.size()]` to avoid libcxx hardening checks. It's required that
        // users only pass `string_view`s here that are constructed from
        // underlying, nul-terminated C strings, and it's required that users
        // not pass `string_view`s with nul characters embedded in them.
        // Hence, reaching one past the end is always safe.
        return sv.data()[sv.size()] == '\0';
    };

    if (sv.empty()) {
        mCstr = "";
    } else if (is_string_view_nul_terminated(sv)) {
        mCstr = sv.data();
    } else {
        mCopy.emplace(sv);
        mCstr = mCopy->c_str();
    }
}

std::optional<bool> isEmptyDir(std::string_view dir) {
    const auto d = std::unique_ptr<DIR, decltype(&::closedir)>{::opendir(c_str(dir)), ::closedir};
    if (!d) {
        if (errno == EPERM || errno == EACCES) {
            return std::nullopt;
        }
        return false;
    }
    while (auto entry = ::readdir(d.get())) {
        if (entry->d_type != DT_DIR) {
            return false;
        }
        if (entry->d_name != "."sv && entry->d_name != ".."sv) {
            return false;
        }
    }
    return true;
}

bool startsWith(std::string_view path, std::string_view prefix) {
    return yasvara_incfs_path_starts_with(reinterpret_cast<const uint8_t*>(path.data()),
                                          path.size(),
                                          reinterpret_cast<const uint8_t*>(prefix.data()),
                                          prefix.size());
}

} // namespace android::incremental::path
