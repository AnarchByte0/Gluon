//! C-ABI status codes and panic-guard helpers for `gluon-ffi`.

use std::panic::{AssertUnwindSafe, catch_unwind};

/// Current C-ABI contract version checked by `GluonNative` on load.
pub const GLUON_ABI_VERSION: u32 = 1;

/// Unified C-ABI status codes returned by `gluon_ffi` functions.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum GluonStatus {
    Ok = 0,
    NullPtr = -1,
    InvalidArg = -2,
    BufferTooSmall = -3,
    InvalidHandle = -4,
    IoError = -5,
    CorruptData = -6,
    InternalPanic = -99,
}

/// Runs an FFI body inside `catch_unwind` so a Rust panic never crosses into the JVM.
#[inline]
pub fn ffi_guard<F>(f: F) -> i32
where
    F: FnOnce() -> i32,
{
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(GluonStatus::InternalPanic as i32)
}

/// Runs a handle-returning FFI body inside `catch_unwind`, returning `0` on panic.
#[inline]
pub fn ffi_guard_u64<F>(f: F) -> u64
where
    F: FnOnce() -> u64,
{
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(0)
}
