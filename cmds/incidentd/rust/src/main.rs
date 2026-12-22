// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `incidentd` binary entrypoint (SM8735 NEON + HW CRC32C optimized).

fn main() {
    incidentd_rs::run_daemon();
}
