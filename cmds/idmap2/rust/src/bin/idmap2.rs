// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Full Rust `idmap2` CLI binary entrypoint (SM8735 NEON + HW CRC32/CRC32C).

use std::process::ExitCode;

fn main() -> ExitCode {
    idmap2_rs::run_cli()
}
