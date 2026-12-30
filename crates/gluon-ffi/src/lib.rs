//! Safe C-ABI entrypoint library (`cdylib`) for Gluon.
//!
//! Every exported function:
//! - Uses generational `u64` handles instead of raw pointers.
//! - Wraps its body in `std::panic::catch_unwind` via `ffi_guard` / `ffi_guard_u64`.
//! - Validates all incoming pointers, lengths, and output capacities.

pub mod status;

use std::path::Path;
use std::slice;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Instant;

use gluon_core::anvil::AnvilRegionReader;
use gluon_core::error::GluonError;
use gluon_core::nbt::{extract_glfs_v2, extract_vanilla_sections_flat};
#[cfg(feature = "net")]
use gluon_core::net::{
    DEFAULT_MAX_UNCOMPRESSED_SIZE, MinecraftCipher, zlib_compress, zlib_compress_into,
    zlib_decompress, zlib_decompress_into,
};
use gluon_core::section_store::StorageCodec;
use gluon_core::simd_math::{DensityOp, eval_density_batch};
use gluon_core::{GluonPools, Handle, HandleTable, SectionStore};
pub use status::{GLUON_ABI_VERSION, GluonStatus, ffi_guard, ffi_guard_u64};

#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

struct RuntimeState {
    pools: GluonPools,
    sections: SectionStore,
    #[cfg(feature = "net")]
    ciphers: HandleTable<MinecraftCipher>,
}

static STATE: RwLock<Option<Arc<RuntimeState>>> = RwLock::new(None);
static PROMOTE_IN_FLIGHT: AtomicBool = AtomicBool::new(false);

/// C-ABI snapshot of runtime telemetry consumed by `/gluonstats`.
#[repr(C)]
#[derive(Debug, Clone, Copy, Default)]
pub struct GluonStatsSnapshot {
    pub off_heap_compressed_bytes: u64,
    pub off_heap_raw_bytes: u64,
    pub stored_sections: u64,
    pub io_read_ops: u64,
    pub io_read_nanos: u64,
    pub cpu_threads: u32,
    pub io_threads: u32,
    pub active_ciphers: u32,
    pub cold_sections: u32,
}

fn with_state<R>(f: impl FnOnce(&RuntimeState) -> R) -> Result<R, GluonStatus> {
    let guard = STATE
        .read()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    match guard.as_ref() {
        Some(state) => Ok(f(state)),
        None => Err(GluonStatus::InvalidArg),
    }
}

fn write_output_bytes(data: &[u8], out_buf: *mut u8, out_cap: u32, out_len: *mut u32) -> i32 {
    if out_len.is_null() {
        return GluonStatus::NullPtr as i32;
    }
    let needed = match u32::try_from(data.len()) {
        Ok(n) => n,
        Err(_) => return GluonStatus::CorruptData as i32,
    };
    // SAFETY: caller guarantees `out_len` is a valid writable pointer.
    unsafe {
        *out_len = needed;
    }
    if out_buf.is_null() || out_cap < needed {
        return GluonStatus::BufferTooSmall as i32;
    }
    if !data.is_empty() {
        // SAFETY: `out_buf` is non-null with capacity >= data.len().
        unsafe {
            std::ptr::copy_nonoverlapping(data.as_ptr(), out_buf, data.len());
        }
    }
    GluonStatus::Ok as i32
}

fn map_error(err: &GluonError) -> GluonStatus {
    match err {
        GluonError::Io(_) => GluonStatus::IoError,
        GluonError::InvalidHandle(_) => GluonStatus::InvalidHandle,
        GluonError::UnexpectedEof { .. }
        | GluonError::VarIntTooLong
        | GluonError::InvalidPacketLength { .. }
        | GluonError::Compression(_)
        | GluonError::Nbt(_)
        | GluonError::Anvil(_)
        | GluonError::Crypto(_) => GluonStatus::CorruptData,
        GluonError::Pool(_) => GluonStatus::InvalidArg,
    }
}

/// Returns the C-ABI version (`GLUON_ABI_VERSION`).
#[unsafe(no_mangle)]
pub extern "C" fn gluon_abi_version() -> u32 {
    GLUON_ABI_VERSION
}

/// Initializes the global Gluon runtime (`rayon` CPU pool + small I/O pool + section store).
/// Calling this when already initialized is a safe no-op returning `Ok`.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_init(cpu_threads: u32, io_threads: u32) -> i32 {
    ffi_guard(|| {
        let mut guard = STATE
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if guard.is_some() {
            return GluonStatus::Ok as i32;
        }
        let pools = match GluonPools::new(cpu_threads, io_threads) {
            Ok(p) => p,
            Err(_) => return GluonStatus::InvalidArg as i32,
        };
        *guard = Some(Arc::new(RuntimeState {
            pools,
            sections: SectionStore::new(),
            #[cfg(feature = "net")]
            ciphers: HandleTable::new(),
        }));
        GluonStatus::Ok as i32
    })
}

/// Clears all stored sections/ciphers and shuts down worker pools cleanly.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_shutdown() -> i32 {
    ffi_guard(|| {
        let mut guard = STATE
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(state) = guard.take() {
            state.sections.clear_all();
            AnvilRegionReader::clear_prefetch_cache();
            #[cfg(feature = "net")]
            state.ciphers.clear();
            drop(state);
        }
        GluonStatus::Ok as i32
    })
}

/// Writes a telemetry snapshot into `out_stats`.
///
/// # Safety
/// `out_stats` must be null or point to a valid, writable `GluonStatsSnapshot`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_get_stats(out_stats: *mut GluonStatsSnapshot) -> i32 {
    ffi_guard(|| {
        if out_stats.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        let res = with_state(|state| {
            let s = state.sections.stats();
            #[cfg(feature = "net")]
            let active_ciphers = state.ciphers.len() as u32;
            #[cfg(not(feature = "net"))]
            let active_ciphers = 0u32;

            GluonStatsSnapshot {
                off_heap_compressed_bytes: s.compressed_bytes,
                off_heap_raw_bytes: s.raw_bytes,
                stored_sections: s.stored_sections,
                io_read_ops: state.pools.io_read_ops(),
                io_read_nanos: state.pools.io_read_nanos(),
                cpu_threads: state.pools.cpu_threads(),
                io_threads: state.pools.io_threads(),
                active_ciphers,
                cold_sections: s.cold_sections as u32,
            }
        });
        match res {
            Ok(snap) => {
                // SAFETY: caller guarantees `out_stats` is valid and writable.
                unsafe {
                    *out_stats = snap;
                }
                GluonStatus::Ok as i32
            }
            Err(status) => status as i32,
        }
    })
}

/// Compresses and stores a batch of raw chunk section buffers off-heap.
///
/// Writes `count` generational `u64` handles into `out_handles`.
///
/// # Safety
/// All pointer arguments must be valid for `count` elements when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_section_store_batch(
    world_id: u64,
    count: u32,
    data_ptrs: *const *const u8,
    data_lens: *const u32,
    out_handles: *mut u64,
) -> i32 {
    ffi_guard(|| {
        if count == 0 {
            return GluonStatus::Ok as i32;
        }
        if data_ptrs.is_null() || data_lens.is_null() || out_handles.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        let n = count as usize;
        // SAFETY: pointers are non-null and caller guarantees `count` elements.
        let (ptrs, lens) = unsafe {
            (
                slice::from_raw_parts(data_ptrs, n),
                slice::from_raw_parts(data_lens, n),
            )
        };
        let mut slices: Vec<&[u8]> = Vec::with_capacity(n);
        for i in 0..n {
            let len = lens[i] as usize;
            if len == 0 {
                slices.push(&[]);
            } else {
                if ptrs[i].is_null() {
                    return GluonStatus::NullPtr as i32;
                }
                // SAFETY: non-null pointer valid for `len` bytes for the duration of the call.
                slices.push(unsafe { slice::from_raw_parts(ptrs[i], len) });
            }
        }

        let res = with_state(|state| state.sections.store_batch(&state.pools, world_id, &slices));
        match res {
            Ok(handles) => {
                // SAFETY: `out_handles` is non-null with space for `count` u64 entries.
                let out = unsafe { slice::from_raw_parts_mut(out_handles, n) };
                for (dst, h) in out.iter_mut().zip(handles) {
                    *dst = h.raw();
                }
                GluonStatus::Ok as i32
            }
            Err(status) => status as i32,
        }
    })
}

/// Compresses and stores a batch of raw chunk section buffers off-heap
/// using the specified tier (`0` = Warm LZ4, `1` = Cold Zstd).
///
/// Writes `count` generational `u64` handles into `out_handles`.
///
/// # Safety
/// All pointer arguments must be valid for `count` elements when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_section_store_batch_tiered(
    world_id: u64,
    tier: u32,
    count: u32,
    data_ptrs: *const *const u8,
    data_lens: *const u32,
    out_handles: *mut u64,
) -> i32 {
    ffi_guard(|| {
        if count == 0 {
            return GluonStatus::Ok as i32;
        }
        if data_ptrs.is_null() || data_lens.is_null() || out_handles.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        let codec = if tier == 1 {
            StorageCodec::Zstd
        } else {
            StorageCodec::Lz4
        };
        let n = count as usize;
        // SAFETY: pointers are non-null and caller guarantees `count` elements.
        let (ptrs, lens) = unsafe {
            (
                slice::from_raw_parts(data_ptrs, n),
                slice::from_raw_parts(data_lens, n),
            )
        };
        let mut slices: Vec<&[u8]> = Vec::with_capacity(n);
        for i in 0..n {
            let len = lens[i] as usize;
            if len == 0 {
                slices.push(&[]);
            } else {
                if ptrs[i].is_null() {
                    return GluonStatus::NullPtr as i32;
                }
                // SAFETY: non-null pointer valid for `len` bytes for the duration of the call.
                slices.push(unsafe { slice::from_raw_parts(ptrs[i], len) });
            }
        }

        let res = with_state(|state| {
            state
                .sections
                .store_batch_with_codec(&state.pools, world_id, &slices, codec)
        });
        match res {
            Ok(handles) => {
                // SAFETY: `out_handles` is non-null with space for `count` u64 entries.
                let out = unsafe { slice::from_raw_parts_mut(out_handles, n) };
                for (dst, h) in out.iter_mut().zip(handles) {
                    *dst = h.raw();
                }
                GluonStatus::Ok as i32
            }
            Err(status) => status as i32,
        }
    })
}

/// Promotes aged Warm (LZ4) sections to Cold (Zstd) in place, preserving handles.
///
/// # Safety
/// `out_promoted` must be non-null and writable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_section_promote_cold(
    world_id: u64,
    min_age_ms: u64,
    max_batch: u32,
    out_promoted: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if out_promoted.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        AnvilRegionReader::evict_stale_prefetch(5_000);
        let res = with_state(|state| {
            state
                .sections
                .promote_cold(&state.pools, world_id, min_age_ms, max_batch as usize)
        });
        match res {
            Ok(count) => {
                // SAFETY: caller guarantees `out_promoted` is writable.
                unsafe {
                    *out_promoted = count as u32;
                }
                GluonStatus::Ok as i32
            }
            Err(status) => status as i32,
        }
    })
}

/// Triggers non-blocking background Warm (LZ4) -> Cold (Zstd + dictionary) promotion
/// on the `rayon` CPU pool. Uses a single-flight atomic guard so concurrent calls
/// never pile up.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_section_promote_cold_async(
    world_id: u64,
    min_age_ms: u64,
    max_batch: u32,
) -> i32 {
    ffi_guard(|| {
        AnvilRegionReader::evict_stale_prefetch(5_000);
        if PROMOTE_IN_FLIGHT
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return GluonStatus::Ok as i32;
        }
        let state = {
            let guard = STATE
                .read()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            guard.as_ref().map(Arc::clone)
        };
        let Some(state) = state else {
            PROMOTE_IN_FLIGHT.store(false, Ordering::Release);
            return GluonStatus::InvalidArg as i32;
        };
        let cpu = state.pools.cpu_arc();
        cpu.spawn(move || {
            let _ =
                state
                    .sections
                    .promote_cold(&state.pools, world_id, min_age_ms, max_batch as usize);
            PROMOTE_IN_FLIGHT.store(false, Ordering::Release);
        });
        GluonStatus::Ok as i32
    })
}

/// Decompresses a stored section identified by generational `handle` into `out_buf`.
///
/// Always writes the required byte length into `*out_len`. Returns
/// `BufferTooSmall` if `out_cap < required`.
///
/// # Safety
/// `out_len` must be valid and writable; `out_buf` must be writable for `out_cap` bytes if non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_section_load(
    handle: u64,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        let res = with_state(|state| state.sections.load(Handle(handle)));
        match res {
            Ok(Ok(bytes)) => write_output_bytes(&bytes, out_buf, out_cap, out_len),
            Ok(Err(err)) => map_error(&err) as i32,
            Err(status) => status as i32,
        }
    })
}

/// Frees a stored section handle and invalidates stale copies of it.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_section_free(handle: u64) -> i32 {
    ffi_guard(|| {
        let res = with_state(|state| state.sections.remove(Handle(handle)));
        match res {
            Ok(true) => GluonStatus::Ok as i32,
            Ok(false) => GluonStatus::InvalidHandle as i32,
            Err(status) => status as i32,
        }
    })
}

/// Frees all off-heap sections belonging to `world_id`.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_section_clear_world(world_id: u64) -> i32 {
    ffi_guard(|| {
        AnvilRegionReader::clear_prefetch_cache();
        let res = with_state(|state| state.sections.clear_world(world_id));
        match res {
            Ok(_) => GluonStatus::Ok as i32,
            Err(status) => status as i32,
        }
    })
}

/// Reads and decompresses a single chunk from an `.mca` region file.
///
/// If the chunk slot is empty or the region file does not exist, sets `*out_len = 0`
/// and returns `GluonStatus::Ok`.
///
/// # Safety
/// `path_ptr` must be readable for `path_len` bytes, `out_len` must be writable,
/// and `out_buf` must be writable for `out_cap` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_mca_read_chunk(
    path_ptr: *const u8,
    path_len: u32,
    local_x: i32,
    local_z: i32,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if path_ptr.is_null() || out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        // SAFETY: `path_ptr` is non-null for `path_len` bytes.
        let path_bytes = unsafe { slice::from_raw_parts(path_ptr, path_len as usize) };
        let path_str = match std::str::from_utf8(path_bytes) {
            Ok(s) => s,
            Err(_) => return GluonStatus::InvalidArg as i32,
        };

        let started = Instant::now();
        if !out_buf.is_null() && out_cap > 0 {
            // SAFETY: `out_buf` is non-null and writable for `out_cap` bytes.
            let out_slice = unsafe { slice::from_raw_parts_mut(out_buf, out_cap as usize) };
            let read_res = AnvilRegionReader::read_chunk_raw_into(
                Path::new(path_str),
                local_x,
                local_z,
                out_slice,
            );
            let elapsed = started.elapsed().as_nanos() as u64;
            let _ = with_state(|state| state.pools.record_io_read(elapsed));
            return match read_res {
                Ok(Some(Ok(written))) => {
                    let _ = with_state(|state| {
                        AnvilRegionReader::schedule_prefetch(
                            &state.pools,
                            Path::new(path_str),
                            local_x,
                            local_z,
                        );
                    });
                    // SAFETY: `out_len` is non-null.
                    unsafe {
                        *out_len = written as u32;
                    }
                    GluonStatus::Ok as i32
                }
                Ok(Some(Err(raw))) => {
                    let _ = with_state(|state| {
                        AnvilRegionReader::schedule_prefetch(
                            &state.pools,
                            Path::new(path_str),
                            local_x,
                            local_z,
                        );
                    });
                    write_output_bytes(&raw, out_buf, out_cap, out_len)
                }
                Ok(None) => {
                    // SAFETY: `out_len` is non-null.
                    unsafe {
                        *out_len = 0;
                    }
                    GluonStatus::Ok as i32
                }
                Err(err) => map_error(&err) as i32,
            };
        }

        let read_res = AnvilRegionReader::read_chunk_raw(Path::new(path_str), local_x, local_z);
        let elapsed = started.elapsed().as_nanos() as u64;
        let _ = with_state(|state| state.pools.record_io_read(elapsed));

        match read_res {
            Ok(Some(bytes)) => write_output_bytes(&bytes, out_buf, out_cap, out_len),
            Ok(None) => {
                // SAFETY: `out_len` is non-null.
                unsafe {
                    *out_len = 0;
                }
                GluonStatus::Ok as i32
            }
            Err(err) => map_error(&err) as i32,
        }
    })
}

/// Evicts an `.mca` region path from the cached 8 KiB header table.
///
/// # Safety
/// `path_ptr` must be readable for `path_len` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_mca_invalidate_path(path_ptr: *const u8, path_len: u32) -> i32 {
    ffi_guard(|| {
        if path_ptr.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        // SAFETY: `path_ptr` is non-null for `path_len` bytes.
        let path_bytes = unsafe { slice::from_raw_parts(path_ptr, path_len as usize) };
        let path_str = match std::str::from_utf8(path_bytes) {
            Ok(s) => s,
            Err(_) => return GluonStatus::InvalidArg as i32,
        };
        AnvilRegionReader::invalidate_cache(Path::new(path_str));
        GluonStatus::Ok as i32
    })
}

/// Selectively extracts vanilla `sections` from Named-NBT chunk bytes into a
/// compact `GLFS` flat binary buffer.
///
/// # Safety
/// `nbt_ptr` must be readable for `nbt_len` bytes, `out_len` must be writable,
/// and `out_buf` must be writable for `out_cap` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_nbt_extract_sections_flat(
    nbt_ptr: *const u8,
    nbt_len: u32,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if nbt_ptr.is_null() || out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        // SAFETY: `nbt_ptr` is non-null for `nbt_len` bytes.
        let nbt = unsafe { slice::from_raw_parts(nbt_ptr, nbt_len as usize) };
        match extract_vanilla_sections_flat(nbt) {
            Ok(flat) => write_output_bytes(&flat, out_buf, out_cap, out_len),
            Err(err) => map_error(&err) as i32,
        }
    })
}

/// GLFS v2 extraction: decoded paletted sections + rest-of-chunk compound bytes.
///
/// # Safety
/// Same contract as [`gluon_nbt_extract_sections_flat`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_nbt_extract_glfs_v2(
    nbt_ptr: *const u8,
    nbt_len: u32,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if nbt_ptr.is_null() || out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        // SAFETY: `nbt_ptr` is non-null for `nbt_len` bytes.
        let nbt = unsafe { slice::from_raw_parts(nbt_ptr, nbt_len as usize) };
        match extract_glfs_v2(nbt) {
            Ok(flat) => write_output_bytes(&flat, out_buf, out_cap, out_len),
            Err(err) => map_error(&err) as i32,
        }
    })
}

/// Compresses `src` using `zlib-rs` at `level` (0..=9).
///
/// # Safety
/// `src_ptr` must be readable for `src_len` bytes when non-zero, `out_len` must be writable,
/// and `out_buf` must be writable for `out_cap` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_zlib_compress(
    src_ptr: *const u8,
    src_len: u32,
    level: u32,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        #[cfg(feature = "net")]
        {
            if src_len > 0 && src_ptr.is_null() {
                return GluonStatus::NullPtr as i32;
            }
            let src = if src_len == 0 {
                &[]
            } else {
                // SAFETY: `src_ptr` is non-null for `src_len` bytes.
                unsafe { slice::from_raw_parts(src_ptr, src_len as usize) }
            };
            if !out_buf.is_null() && out_cap > 0 {
                // SAFETY: `out_buf` is non-null and writable for `out_cap` bytes.
                let out_slice = unsafe { slice::from_raw_parts_mut(out_buf, out_cap as usize) };
                match zlib_compress_into(src, level, out_slice) {
                    Ok(Some(written)) => {
                        // SAFETY: `out_len` is non-null.
                        unsafe {
                            *out_len = written as u32;
                        }
                        return GluonStatus::Ok as i32;
                    }
                    Ok(None) => {} // Fall through to allocating path to report exact required size.
                    Err(err) => return map_error(&err) as i32,
                }
            }
            match zlib_compress(src, level) {
                Ok(out) => write_output_bytes(&out, out_buf, out_cap, out_len),
                Err(err) => map_error(&err) as i32,
            }
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = (src_ptr, src_len, level, out_buf, out_cap);
            GluonStatus::InvalidArg as i32
        }
    })
}

/// Decompresses `src` using `zlib-rs`, enforcing `max_out` (0 uses default 8 MiB).
///
/// # Safety
/// `src_ptr` must be readable for `src_len` bytes when non-zero, `out_len` must be writable,
/// and `out_buf` must be writable for `out_cap` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_zlib_decompress(
    src_ptr: *const u8,
    src_len: u32,
    max_out: u32,
    out_buf: *mut u8,
    out_cap: u32,
    out_len: *mut u32,
) -> i32 {
    ffi_guard(|| {
        if out_len.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        #[cfg(feature = "net")]
        {
            if src_len > 0 && src_ptr.is_null() {
                return GluonStatus::NullPtr as i32;
            }
            let src = if src_len == 0 {
                &[]
            } else {
                // SAFETY: `src_ptr` is non-null for `src_len` bytes.
                unsafe { slice::from_raw_parts(src_ptr, src_len as usize) }
            };
            let cap = if max_out == 0 {
                DEFAULT_MAX_UNCOMPRESSED_SIZE
            } else {
                max_out as usize
            };
            if !out_buf.is_null() && out_cap > 0 {
                // SAFETY: `out_buf` is non-null and writable for `out_cap` bytes.
                let out_slice = unsafe { slice::from_raw_parts_mut(out_buf, out_cap as usize) };
                match zlib_decompress_into(src, cap, out_slice) {
                    Ok(Some(written)) => {
                        // SAFETY: `out_len` is non-null.
                        unsafe {
                            *out_len = written as u32;
                        }
                        return GluonStatus::Ok as i32;
                    }
                    Ok(None) => {} // Fall through to allocating path to report exact required size.
                    Err(err) => return map_error(&err) as i32,
                }
            }
            match zlib_decompress(src, cap) {
                Ok(out) => write_output_bytes(&out, out_buf, out_cap, out_len),
                Err(err) => map_error(&err) as i32,
            }
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = (src_ptr, src_len, max_out, out_buf, out_cap);
            GluonStatus::InvalidArg as i32
        }
    })
}

/// Creates a stateful `AES-128-CFB8` cipher from a 16-byte shared secret.
/// Returns `0` on failure or invalid key length.
///
/// # Safety
/// `key_ptr` must be readable for `key_len` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_cipher_create(key_ptr: *const u8, key_len: u32) -> u64 {
    // SAFETY: forwarded to `gluon_cipher_create_with_iv` with identical key/iv.
    unsafe { gluon_cipher_create_with_iv(key_ptr, key_len, key_ptr, key_len) }
}

/// Creates a stateful `AES-128-CFB8` cipher with explicit 16-byte `key` and `iv`.
/// Returns `0` on failure or invalid key/IV length.
///
/// # Safety
/// `key_ptr` and `iv_ptr` must be readable for `key_len` / `iv_len` bytes when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_cipher_create_with_iv(
    key_ptr: *const u8,
    key_len: u32,
    iv_ptr: *const u8,
    iv_len: u32,
) -> u64 {
    ffi_guard_u64(|| {
        #[cfg(feature = "net")]
        {
            if key_ptr.is_null() || key_len != 16 || iv_ptr.is_null() || iv_len != 16 {
                return 0;
            }
            // SAFETY: non-null pointers valid for 16 bytes each.
            let (key_slice, iv_slice) = unsafe {
                (
                    slice::from_raw_parts(key_ptr, 16),
                    slice::from_raw_parts(iv_ptr, 16),
                )
            };
            let (Ok(key), Ok(iv)) = (
                <[u8; 16]>::try_from(key_slice),
                <[u8; 16]>::try_from(iv_slice),
            ) else {
                return 0;
            };
            with_state(|state| {
                state
                    .ciphers
                    .insert(MinecraftCipher::with_iv(&key, &iv))
                    .raw()
            })
            .unwrap_or(0)
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = (key_ptr, key_len, iv_ptr, iv_len);
            0
        }
    })
}

/// Encrypts `data_ptr[..data_len]` in place using the cipher identified by `handle`.
///
/// # Safety
/// `data_ptr` must be writable for `data_len` bytes when `data_len > 0`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_cipher_encrypt_inplace(
    handle: u64,
    data_ptr: *mut u8,
    data_len: u32,
) -> i32 {
    ffi_guard(|| {
        #[cfg(feature = "net")]
        {
            if data_len == 0 {
                return GluonStatus::Ok as i32;
            }
            if data_ptr.is_null() {
                return GluonStatus::NullPtr as i32;
            }
            // SAFETY: non-null mutable pointer valid for `data_len` bytes.
            let data = unsafe { slice::from_raw_parts_mut(data_ptr, data_len as usize) };
            let res =
                with_state(|state| state.ciphers.with_mut(Handle(handle), |c| c.encrypt(data)));
            match res {
                Ok(Some(())) => GluonStatus::Ok as i32,
                Ok(None) => GluonStatus::InvalidHandle as i32,
                Err(status) => status as i32,
            }
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = (handle, data_ptr, data_len);
            GluonStatus::InvalidArg as i32
        }
    })
}

/// Decrypts `data_ptr[..data_len]` in place using the cipher identified by `handle`.
///
/// # Safety
/// `data_ptr` must be writable for `data_len` bytes when `data_len > 0`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_cipher_decrypt_inplace(
    handle: u64,
    data_ptr: *mut u8,
    data_len: u32,
) -> i32 {
    ffi_guard(|| {
        #[cfg(feature = "net")]
        {
            if data_len == 0 {
                return GluonStatus::Ok as i32;
            }
            if data_ptr.is_null() {
                return GluonStatus::NullPtr as i32;
            }
            // SAFETY: non-null mutable pointer valid for `data_len` bytes.
            let data = unsafe { slice::from_raw_parts_mut(data_ptr, data_len as usize) };
            let res =
                with_state(|state| state.ciphers.with_mut(Handle(handle), |c| c.decrypt(data)));
            match res {
                Ok(Some(())) => GluonStatus::Ok as i32,
                Ok(None) => GluonStatus::InvalidHandle as i32,
                Err(status) => status as i32,
            }
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = (handle, data_ptr, data_len);
            GluonStatus::InvalidArg as i32
        }
    })
}

/// Destroys a cipher handle, wiping key material via `Drop`.
#[unsafe(no_mangle)]
pub extern "C" fn gluon_cipher_destroy(handle: u64) -> i32 {
    ffi_guard(|| {
        #[cfg(feature = "net")]
        {
            let res = with_state(|state| state.ciphers.remove(Handle(handle)).is_some());
            match res {
                Ok(true) => GluonStatus::Ok as i32,
                Ok(false) => GluonStatus::InvalidHandle as i32,
                Err(status) => status as i32,
            }
        }
        #[cfg(not(feature = "net"))]
        {
            let _ = handle;
            GluonStatus::InvalidArg as i32
        }
    })
}

/// Evaluates an auto-vectorized `f32` batch operation over `dst_ptr[..len]`.
///
/// # Safety
/// `dst_ptr` must be writable for `len` floats when `len > 0`.
/// `rhs_ptr`, if non-null, must be readable for `len` floats.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn gluon_density_batch_op(
    op: u32,
    len: u32,
    dst_ptr: *mut f32,
    rhs_ptr: *const f32,
    p0: f32,
    p1: f32,
) -> i32 {
    ffi_guard(|| {
        if len == 0 {
            return GluonStatus::Ok as i32;
        }
        if dst_ptr.is_null() {
            return GluonStatus::NullPtr as i32;
        }
        let Some(density_op) = DensityOp::from_u32(op) else {
            return GluonStatus::InvalidArg as i32;
        };
        let n = len as usize;
        // SAFETY: caller guarantees `dst_ptr` is valid for `n` floats.
        let dst = unsafe { slice::from_raw_parts_mut(dst_ptr, n) };
        let rhs = if rhs_ptr.is_null() {
            None
        } else {
            // SAFETY: caller guarantees `rhs_ptr` is valid for `n` floats when non-null.
            Some(unsafe { slice::from_raw_parts(rhs_ptr, n) })
        };
        if eval_density_batch(density_op, dst, rhs, p0, p1) {
            GluonStatus::Ok as i32
        } else {
            GluonStatus::InvalidArg as i32
        }
    })
}
