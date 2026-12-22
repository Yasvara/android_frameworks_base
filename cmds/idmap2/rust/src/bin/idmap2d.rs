// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `idmap2d` Binder daemon entrypoint (SM8735 NEON + HW CRC32/CRC32C).

fn main() {
    idmap2_rs::run_daemon();
}
