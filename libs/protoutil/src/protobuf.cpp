/*
 * Copyright (C) 2016 The Android Open Source Project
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

#include <android/util/protobuf.h>
#include <yasvara_protoutil.h>

namespace android {
namespace util {

uint8_t
read_wire_type(uint32_t varint)
{
    return yasvara_proto_read_wire_type(varint);
}

uint32_t
read_field_id(uint32_t varint)
{
    return yasvara_proto_read_field_id(varint);
}

size_t
get_varint_size(uint64_t varint)
{
    return yasvara_proto_get_varint_size(varint);
}

uint8_t*
write_raw_varint(uint8_t* buf, uint64_t val)
{
    size_t written = yasvara_proto_write_raw_varint(buf, YASVARA_PROTO_MAX_VARINT_LEN, val);
    return buf + written;
}

uint8_t*
write_length_delimited_tag_header(uint8_t* buf, uint32_t fieldId, size_t size)
{
    size_t written = yasvara_proto_write_length_delimited_tag_header(
            buf, YASVARA_PROTO_MAX_LENGTH_DELIMITED_HEADER_LEN, fieldId, size);
    return buf + written;
}

} // util
} // android
