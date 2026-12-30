//! Transport-layer Anvil `.mca` / `.mcc` region reader and LZ4 block codec.
//!
//! Adapted from `RadByte/RadVersions/v26_3/src/world_core/anvil/region.rs` with
//! all MC-version-specific registry logic stripped out. Unlike RadServer, this
//! reader returns **raw decompressed bytes directly** (no redundant re-zlib).

use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Instant, SystemTime};

use flate2::read::{GzDecoder, ZlibDecoder};
use parking_lot::{Mutex, RwLock};
use rayon::prelude::*;
use rustc_hash::{FxHashMap, FxHashSet};

use crate::error::{GluonError, Result};
use crate::pools::GluonPools;

/// Anvil region sector size in bytes.
pub const SECTOR_BYTES: usize = 4096;
/// Anvil region header size (locations + timestamps).
pub const HEADER_BYTES: usize = 8192;
/// Compression ID: gzip.
pub const COMPRESSION_GZIP: u8 = 1;
/// Compression ID: zlib/DEFLATE (`zlib-rs`).
pub const COMPRESSION_ZLIB: u8 = 2;
/// Compression ID: uncompressed.
pub const COMPRESSION_NONE: u8 = 3;
/// Compression ID: raw LZ4 block.
pub const COMPRESSION_LZ4: u8 = 4;
/// High bit of the compression byte: payload resides in `c.<x>.<z>.mcc`.
pub const EXTERNAL_CHUNK_FLAG: u8 = 0x80;
/// Zip-bomb cap for decompressed chunk payloads (16 MiB).
pub const MAX_RECORD_DECOMPRESSED_BYTES: usize = 16 * 1024 * 1024;
/// Maximum number of cached 8 KiB region headers.
const HEADER_CACHE_MAX_ENTRIES: usize = 256;
/// Maximum number of cached open `.mca` file handles.
const MAX_OPEN_FILES: usize = 32;
/// Maximum bytes held in the async neighborhood prefetch cache (4 MiB).
const PREFETCH_MAX_BYTES: usize = 4 * 1024 * 1024;
/// Maximum neighboring chunks prefetched per region trigger.
const PREFETCH_MAX_NEIGHBORS: usize = 16;

static LAST_READ_MS: AtomicU64 = AtomicU64::new(0);

#[inline]
fn monotonic_ms() -> u64 {
    static EPOCH: OnceLock<Instant> = OnceLock::new();
    EPOCH.get_or_init(Instant::now).elapsed().as_millis() as u64
}

/// Detected on-disk chunk payload encoding format.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StorageFormat {
    /// Compact `RAD1` snapshot format.
    Rad1,
    /// Vanilla Anvil Named-NBT (`TAG_Compound` = `0x0A`).
    VanillaAnvil,
    /// Unknown or corrupt payload.
    Unknown,
}

/// Inspects raw decompressed chunk payload bytes.
#[must_use]
pub fn detect_storage_format(raw: &[u8]) -> StorageFormat {
    if raw.len() >= 4 && &raw[..4] == b"RAD1" {
        StorageFormat::Rad1
    } else if raw.first() == Some(&0x0A) {
        StorageFormat::VanillaAnvil
    } else {
        StorageFormat::Unknown
    }
}

/// Decodes a raw LZ4 block with strict pre-copy bounds checking against zip-bombs.
#[must_use]
pub fn decode_lz4_block(input: &[u8], max_output: usize) -> Option<Vec<u8>> {
    const MIN_MATCH: usize = 4;
    // Reserve proportionally to the (already in-memory) input so the common
    // case needs no reallocation, without ever allocating beyond what a
    // hostile input could force relative to its own size.
    let reserve = input
        .len()
        .saturating_mul(4)
        .saturating_add(64)
        .min(max_output);
    let mut out: Vec<u8> = Vec::with_capacity(reserve);
    let mut cursor = 0usize;

    while cursor < input.len() {
        let token = *input.get(cursor)?;
        cursor += 1;

        let mut literal_len = usize::from(token >> 4);
        if literal_len == 15 {
            loop {
                let extra = *input.get(cursor)?;
                cursor += 1;
                literal_len = literal_len.checked_add(usize::from(extra))?;
                if extra != 255 {
                    break;
                }
            }
        }

        let literals_end = cursor.checked_add(literal_len)?;
        if out.len().saturating_add(literal_len) > max_output {
            return None;
        }
        out.extend_from_slice(input.get(cursor..literals_end)?);
        cursor = literals_end;

        if cursor == input.len() {
            return Some(out);
        }

        let offset = usize::from(u16::from_le_bytes([
            *input.get(cursor)?,
            *input.get(cursor + 1)?,
        ]));
        cursor += 2;
        if offset == 0 || offset > out.len() {
            return None;
        }

        let mut match_len = usize::from(token & 0x0F) + MIN_MATCH;
        if token & 0x0F == 15 {
            loop {
                let extra = *input.get(cursor)?;
                cursor += 1;
                match_len = match_len.checked_add(usize::from(extra))?;
                if extra != 255 {
                    break;
                }
            }
        }

        if out.len().saturating_add(match_len) > max_output {
            return None;
        }
        let match_start = out.len() - offset;
        if offset == 1 {
            // Single-byte run (air/stone sections): one memset instead of a
            // per-byte push loop.
            let byte = out[match_start];
            out.resize(out.len().saturating_add(match_len), byte);
        } else {
            // Overlapping copy with period `offset`: bytes produced are exact
            // repeats of the last `offset` bytes, so the available source
            // window doubles each `extend_from_within` (memmove-speed) instead
            // of a per-byte push loop. Chunk never exceeds the already
            // produced window, keeping this byte-identical to forward copy.
            let mut remaining = match_len;
            while remaining > 0 {
                let avail = out.len() - match_start;
                let chunk = remaining.min(avail);
                out.extend_from_within(match_start..match_start + chunk);
                remaining -= chunk;
            }
        }
    }

    Some(out)
}

/// Fast hash-table LZ4 block encoder, 100% compatible with [`decode_lz4_block`].
#[must_use]
pub fn encode_lz4_block(input: &[u8]) -> Vec<u8> {
    const MIN_MATCH: usize = 4;
    const HASH_LOG: usize = 12;
    const HASH_SIZE: usize = 1 << HASH_LOG;
    const MAX_DISTANCE: usize = 65_535;
    const LAST_LITERALS: usize = 5;

    if input.is_empty() {
        return Vec::new();
    }

    let mut out = Vec::with_capacity(input.len() / 2 + 16);
    if input.len() < MIN_MATCH + LAST_LITERALS {
        write_lz4_literals(&mut out, input, None);
        return out;
    }

    let mut table = [u32::MAX; HASH_SIZE];
    let limit = input.len() - LAST_LITERALS;
    let mflimit = input.len().saturating_sub(12);
    let mut pos = 0usize;
    let mut anchor = 0usize;

    #[inline]
    fn hash4(data: &[u8], idx: usize) -> usize {
        let v = u32::from_le_bytes([data[idx], data[idx + 1], data[idx + 2], data[idx + 3]]);
        ((v.wrapping_mul(2_654_435_761u32)) >> (32 - HASH_LOG)) as usize
    }

    while pos <= mflimit {
        let h = hash4(input, pos);
        let candidate = table[h];
        table[h] = pos as u32;

        if candidate != u32::MAX {
            let cand_idx = candidate as usize;
            let dist = pos - cand_idx;
            if dist > 0
                && dist <= MAX_DISTANCE
                && input[cand_idx..cand_idx + 4] == input[pos..pos + 4]
            {
                let mut match_len = MIN_MATCH;
                while pos + match_len < limit
                    && input[cand_idx + match_len] == input[pos + match_len]
                {
                    match_len += 1;
                }
                let literals = &input[anchor..pos];
                write_lz4_literals(&mut out, literals, Some((dist as u16, match_len)));
                pos += match_len;
                anchor = pos;
                continue;
            }
        }
        pos += 1;
    }

    // Trailing literals-only sequence.
    write_lz4_literals(&mut out, &input[anchor..], None);
    out
}

fn write_lz4_literals(out: &mut Vec<u8>, literals: &[u8], match_part: Option<(u16, usize)>) {
    let lit_len = literals.len();
    let lit_nibble = lit_len.min(15) as u8;
    let match_nibble = match match_part {
        Some((_, mlen)) => (mlen - 4).min(15) as u8,
        None => 0,
    };
    out.push((lit_nibble << 4) | match_nibble);

    if lit_len >= 15 {
        let mut rem = lit_len - 15;
        while rem >= 255 {
            out.push(255);
            rem -= 255;
        }
        out.push(rem as u8);
    }
    out.extend_from_slice(literals);

    if let Some((offset, mlen)) = match_part {
        out.extend_from_slice(&offset.to_le_bytes());
        if mlen - 4 >= 15 {
            let mut rem = (mlen - 4) - 15;
            while rem >= 255 {
                out.push(255);
                rem -= 255;
            }
            out.push(rem as u8);
        }
    }
}

/// Decompresses an Anvil record payload directly to raw bytes without re-compressing.
pub fn decompress_record(compression: u8, payload: &[u8], max_output: usize) -> Result<Vec<u8>> {
    match compression {
        COMPRESSION_NONE => {
            if payload.len() > max_output {
                return Err(GluonError::Compression(format!(
                    "uncompressed record {} exceeds limit {max_output}",
                    payload.len()
                )));
            }
            Ok(payload.to_vec())
        }
        COMPRESSION_ZLIB => {
            let mut out = Vec::with_capacity(payload.len().saturating_mul(4).min(max_output));
            ZlibDecoder::new(payload)
                .take(max_output as u64 + 1)
                .read_to_end(&mut out)
                .map_err(|e| GluonError::Compression(format!("zlib decode failed: {e}")))?;
            if out.len() > max_output {
                return Err(GluonError::Compression(format!(
                    "zlib record exceeds max output {max_output}"
                )));
            }
            Ok(out)
        }
        COMPRESSION_GZIP => {
            let mut out = Vec::with_capacity(payload.len().saturating_mul(4).min(max_output));
            GzDecoder::new(payload)
                .take(max_output as u64 + 1)
                .read_to_end(&mut out)
                .map_err(|e| GluonError::Compression(format!("gzip decode failed: {e}")))?;
            if out.len() > max_output {
                return Err(GluonError::Compression(format!(
                    "gzip record exceeds max output {max_output}"
                )));
            }
            Ok(out)
        }
        COMPRESSION_LZ4 => decode_lz4_block(payload, max_output)
            .ok_or_else(|| GluonError::Compression("malformed or oversized LZ4 block".into())),
        other => Err(GluonError::Anvil(format!(
            "unsupported Anvil compression id: {other}"
        ))),
    }
}

struct CachedHeader {
    len: u64,
    modified: SystemTime,
    header: Arc<[u8; HEADER_BYTES]>,
}

#[derive(Default)]
struct PrefetchState {
    bytes: usize,
    entries: FxHashMap<(PathBuf, i32, i32), Vec<u8>>,
    scheduled_regions: FxHashSet<PathBuf>,
    last_req: Option<(PathBuf, i32, i32)>,
}

fn prefetch_cache() -> &'static Mutex<PrefetchState> {
    static CACHE: OnceLock<Mutex<PrefetchState>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(PrefetchState::default()))
}

fn header_cache() -> &'static RwLock<FxHashMap<PathBuf, CachedHeader>> {
    static CACHE: OnceLock<RwLock<FxHashMap<PathBuf, CachedHeader>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(FxHashMap::default()))
}

fn file_cache() -> &'static RwLock<FxHashMap<PathBuf, Arc<Mutex<File>>>> {
    static CACHE: OnceLock<RwLock<FxHashMap<PathBuf, Arc<Mutex<File>>>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(FxHashMap::default()))
}

fn get_or_open_file(path: &Path) -> Result<Option<Arc<Mutex<File>>>> {
    {
        let cache = file_cache().read();
        if let Some(handle) = cache.get(path) {
            return Ok(Some(Arc::clone(handle)));
        }
    }
    if !path.exists() {
        return Ok(None);
    }
    let file = File::open(path)?;
    let handle = Arc::new(Mutex::new(file));
    let mut cache = file_cache().write();
    if !cache.contains_key(path) && cache.len() >= MAX_OPEN_FILES {
        let evict: Vec<PathBuf> = cache.keys().take(MAX_OPEN_FILES / 2).cloned().collect();
        for key in evict {
            cache.remove(&key);
        }
    }
    cache.insert(path.to_path_buf(), Arc::clone(&handle));
    Ok(Some(handle))
}

fn region_lock(path: &Path) -> Arc<Mutex<()>> {
    static LOCKS: OnceLock<Mutex<FxHashMap<PathBuf, Arc<Mutex<()>>>>> = OnceLock::new();
    let map = LOCKS.get_or_init(|| Mutex::new(FxHashMap::default()));
    let mut guard = map.lock();
    Arc::clone(
        guard
            .entry(path.to_path_buf())
            .or_insert_with(|| Arc::new(Mutex::new(()))),
    )
}

/// Transport-layer `.mca` / `.mcc` region reader with bounded header caching.
pub struct AnvilRegionReader;

impl AnvilRegionReader {
    /// Evicts `path` from the 8 KiB region header cache, open-file cache, and
    /// prefetch cache so subsequent reads never observe stale offsets or payloads.
    pub fn invalidate_cache(path: &Path) {
        header_cache().write().remove(path);
        file_cache().write().remove(path);
        let mut pf = prefetch_cache().lock();
        pf.scheduled_regions.remove(path);
        let mut freed = 0usize;
        pf.entries.retain(|(p, _, _), buf| {
            if p.as_path() == path {
                freed += buf.len();
                false
            } else {
                true
            }
        });
        pf.bytes = pf.bytes.saturating_sub(freed);
    }

    /// Clears all prefetched chunk payloads and resets per-region prefetch flags.
    pub fn clear_prefetch_cache() {
        let mut pf = prefetch_cache().lock();
        pf.entries.clear();
        pf.scheduled_regions.clear();
        pf.bytes = 0;
    }

    /// Drops prefetched chunk buffers after `idle_ms` without any `.mca` reads
    /// so world-load prefetch memory returns to the allocator quickly.
    pub fn evict_stale_prefetch(idle_ms: u64) {
        let last = LAST_READ_MS.load(Ordering::Relaxed);
        if last == 0 || monotonic_ms().saturating_sub(last) < idle_ms {
            return;
        }
        let mut pf = prefetch_cache().lock();
        if !pf.entries.is_empty() {
            pf.entries.clear();
            pf.bytes = 0;
        }
    }

    fn take_prefetched(path: &Path, local_x: i32, local_z: i32) -> Option<Vec<u8>> {
        let mut pf = prefetch_cache().lock();
        let data = pf.entries.remove(&(path.to_path_buf(), local_x, local_z))?;
        pf.bytes = pf.bytes.saturating_sub(data.len());
        Some(data)
    }

    /// Schedules a one-shot non-blocking neighborhood prefetch around `(center_x, center_z)`
    /// on the dedicated I/O pool (never on `rayon`).
    pub fn schedule_prefetch(pools: &GluonPools, path: &Path, center_x: i32, center_z: i32) {
        let dir = {
            let mut pf = prefetch_cache().lock();
            let prev = pf
                .last_req
                .replace((path.to_path_buf(), center_x, center_z));
            if pf.bytes >= PREFETCH_MAX_BYTES || !pf.scheduled_regions.insert(path.to_path_buf()) {
                return;
            }
            match prev {
                Some((p, px, pz)) if p == path => {
                    ((center_x - px).clamp(-1, 1), (center_z - pz).clamp(-1, 1))
                }
                _ => (0, 0),
            }
        };

        let header = {
            let cache = header_cache().read();
            cache.get(path).map(|h| Arc::clone(&h.header))
        };
        let Some(header) = header else {
            return;
        };

        let mut neighbors = Vec::with_capacity(PREFETCH_MAX_NEIGHBORS);
        let push_if_present = |neighbors: &mut Vec<(i32, i32)>, nx: i32, nz: i32| {
            if neighbors.len() >= PREFETCH_MAX_NEIGHBORS
                || !(0..32).contains(&nx)
                || !(0..32).contains(&nz)
                || (nx == center_x && nz == center_z)
                || neighbors.contains(&(nx, nz))
            {
                return;
            }
            let slot = (nz as usize) * 32 + (nx as usize);
            let off = slot * 4;
            let has_chunk =
                (header[off] | header[off + 1] | header[off + 2]) != 0 && header[off + 3] != 0;
            if has_chunk {
                neighbors.push((nx, nz));
            }
        };

        // Predictive cone along movement direction (vx, vz) for elytra/fast travel.
        let (vx, vz) = dir;
        if vx != 0 || vz != 0 {
            for step in 1..=4 {
                for lat in -1..=1 {
                    let (nx, nz) = if vx != 0 {
                        (center_x + vx * step, center_z + vz * step + lat)
                    } else {
                        (center_x + lat, center_z + vz * step)
                    };
                    push_if_present(&mut neighbors, nx, nz);
                }
            }
        }

        // Fill remaining slots from the standard neighborhood ring.
        for dz in -3..=3 {
            for dx in -3..=3 {
                push_if_present(&mut neighbors, center_x + dx, center_z + dz);
            }
        }
        if neighbors.is_empty() {
            return;
        }

        let region_path = path.to_path_buf();
        let cpu_pool = pools.cpu_arc();
        let _ = pools.spawn_io(move || {
            let mut compressed_batch = Vec::with_capacity(neighbors.len());
            {
                let pf = prefetch_cache().lock();
                if pf.bytes >= PREFETCH_MAX_BYTES {
                    return;
                }
                for (nx, nz) in neighbors {
                    if !pf.entries.contains_key(&(region_path.clone(), nx, nz)) {
                        compressed_batch.push((nx, nz));
                    }
                }
            }
            if compressed_batch.is_empty() {
                return;
            }
            let raw_payloads: Vec<_> = compressed_batch
                .into_iter()
                .filter_map(|(nx, nz)| {
                    Self::read_compressed_payload(&region_path, nx, nz)
                        .ok()
                        .flatten()
                        .map(|(comp, payload)| (nx, nz, comp, payload))
                })
                .collect();
            if raw_payloads.is_empty() {
                return;
            }
            let decompressed: Vec<_> = cpu_pool.install(|| {
                raw_payloads
                    .into_par_iter()
                    .filter_map(|(nx, nz, comp, payload)| {
                        decompress_record(comp, &payload, MAX_RECORD_DECOMPRESSED_BYTES)
                            .ok()
                            .map(|raw| (nx, nz, raw))
                    })
                    .collect()
            });
            let mut pf = prefetch_cache().lock();
            for (nx, nz, raw) in decompressed {
                if pf.bytes.saturating_add(raw.len()) <= PREFETCH_MAX_BYTES {
                    let key = (region_path.clone(), nx, nz);
                    if !pf.entries.contains_key(&key) {
                        pf.bytes += raw.len();
                        pf.entries.insert(key, raw);
                    }
                } else {
                    break;
                }
            }
        });
    }

    fn read_header_slot_fast(path: &Path, slot: usize) -> Option<(u64, u64, u64)> {
        let cache = header_cache().read();
        let hit = cache.get(path)?;
        let entry_offset = slot * 4;
        let sector_offset = ((u32::from(hit.header[entry_offset]) << 16)
            | (u32::from(hit.header[entry_offset + 1]) << 8)
            | u32::from(hit.header[entry_offset + 2])) as u64;
        let sector_count = u64::from(hit.header[entry_offset + 3]);
        Some((hit.len, sector_offset, sector_count))
    }

    fn read_header_cached(file: &mut File, path: &Path) -> Result<(u64, Arc<[u8; HEADER_BYTES]>)> {
        let meta = file.metadata()?;
        let file_len = meta.len();
        let modified = meta.modified().ok();

        if let Some(mod_time) = modified {
            let cache = header_cache().read();
            if let Some(hit) = cache.get(path)
                && hit.len == file_len
                && hit.modified == mod_time
            {
                return Ok((hit.len, Arc::clone(&hit.header)));
            }
        }

        let lock = region_lock(path);
        let _guard = lock.lock();

        if let Some(mod_time) = modified {
            let cache = header_cache().read();
            if let Some(hit) = cache.get(path)
                && hit.len == file_len
                && hit.modified == mod_time
            {
                return Ok((hit.len, Arc::clone(&hit.header)));
            }
        }

        let mut header = [0u8; HEADER_BYTES];
        file.seek(SeekFrom::Start(0))?;
        file.read_exact(&mut header)?;
        let header_arc = Arc::new(header);

        if let Some(mod_time) = modified {
            let after_meta = file.metadata()?;
            if after_meta.len() == file_len && after_meta.modified().ok() == Some(mod_time) {
                let mut cache = header_cache().write();
                if !cache.contains_key(path) && cache.len() >= HEADER_CACHE_MAX_ENTRIES {
                    let evict: Vec<PathBuf> = cache
                        .keys()
                        .take(HEADER_CACHE_MAX_ENTRIES / 2)
                        .cloned()
                        .collect();
                    for key in evict {
                        cache.remove(&key);
                    }
                }
                cache.insert(
                    path.to_path_buf(),
                    CachedHeader {
                        len: file_len,
                        modified: mod_time,
                        header: Arc::clone(&header_arc),
                    },
                );
            }
        }

        Ok((file_len, header_arc))
    }

    fn read_compressed_payload(
        path: &Path,
        local_x: i32,
        local_z: i32,
    ) -> Result<Option<(u8, Vec<u8>)>> {
        if !(0..32).contains(&local_x) || !(0..32).contains(&local_z) {
            return Err(GluonError::Anvil(format!(
                "local chunk coords out of range (0..32): ({local_x}, {local_z})"
            )));
        }
        let Some(file_arc) = get_or_open_file(path)? else {
            return Ok(None);
        };
        let slot = (local_z as usize) * 32 + (local_x as usize);

        // Fast path: cached header hit with zero metadata syscalls and zero 8 KiB copy.
        let (file_len, sector_offset, sector_count) =
            if let Some(hit) = Self::read_header_slot_fast(path, slot) {
                hit
            } else {
                let mut file = file_arc.lock();
                let meta_len = file.metadata()?.len();
                if meta_len < HEADER_BYTES as u64 {
                    return Err(GluonError::Anvil(format!(
                        "region file smaller than {HEADER_BYTES} bytes"
                    )));
                }
                let (cached_len, header) = Self::read_header_cached(&mut file, path)?;
                let entry_offset = slot * 4;
                let s_off = ((u32::from(header[entry_offset]) << 16)
                    | (u32::from(header[entry_offset + 1]) << 8)
                    | u32::from(header[entry_offset + 2])) as u64;
                let s_cnt = u64::from(header[entry_offset + 3]);
                (cached_len, s_off, s_cnt)
            };

        if sector_offset == 0 || sector_count == 0 {
            return Ok(None);
        }

        let byte_offset = sector_offset
            .checked_mul(SECTOR_BYTES as u64)
            .ok_or_else(|| GluonError::Anvil("sector offset overflow".into()))?;
        let byte_span = sector_count
            .checked_mul(SECTOR_BYTES as u64)
            .ok_or_else(|| GluonError::Anvil("sector span overflow".into()))?;
        if byte_offset < HEADER_BYTES as u64 || byte_offset.saturating_add(5) > file_len {
            return Err(GluonError::Anvil("chunk offset out of file bounds".into()));
        }

        // Hold the file mutex strictly for the disk read, never during decompression.
        let (raw_compression, payload_inline) = {
            let mut file = file_arc.lock();
            file.seek(SeekFrom::Start(byte_offset))?;
            let mut prefix = [0u8; 5];
            file.read_exact(&mut prefix)?;
            let record_len =
                u32::from_be_bytes([prefix[0], prefix[1], prefix[2], prefix[3]]) as usize;
            let raw_comp = prefix[4];
            if record_len == 0 {
                return Err(GluonError::Anvil("zero-length chunk record".into()));
            }
            if (raw_comp & EXTERNAL_CHUNK_FLAG) != 0 {
                (raw_comp, None)
            } else {
                let payload_len = record_len - 1;
                if (payload_len as u64) > byte_span.saturating_sub(5)
                    || byte_offset.saturating_add(5 + payload_len as u64) > file_len
                {
                    return Err(GluonError::Anvil(
                        "chunk payload exceeds allocated sector span".into(),
                    ));
                }
                let mut buf = vec![0u8; payload_len];
                file.read_exact(&mut buf)?;
                (raw_comp, Some(buf))
            }
        };

        let compression_id = raw_compression & !EXTERNAL_CHUNK_FLAG;
        let payload = if let Some(buf) = payload_inline {
            buf
        } else {
            let (rx, rz) = parse_region_coords(path).ok_or_else(|| {
                GluonError::Anvil("cannot resolve external .mcc coordinates from path".into())
            })?;
            let chunk_x = rx * 32 + local_x;
            let chunk_z = rz * 32 + local_z;
            let mcc_name = format!("c.{chunk_x}.{chunk_z}.mcc");
            let mcc_path = path
                .parent()
                .map_or_else(|| PathBuf::from(&mcc_name), |p| p.join(&mcc_name));
            let mcc_file = File::open(&mcc_path)?;
            let mut buf = Vec::new();
            mcc_file
                .take(MAX_RECORD_DECOMPRESSED_BYTES as u64 + 1)
                .read_to_end(&mut buf)?;
            if buf.len() > MAX_RECORD_DECOMPRESSED_BYTES {
                return Err(GluonError::Compression(
                    "external .mcc file exceeds size limit".into(),
                ));
            }
            buf
        };

        Ok(Some((compression_id, payload)))
    }

    /// Reads and decompresses a single chunk from an `.mca` region file.
    ///
    /// Returns `Ok(None)` when the chunk slot is empty or the region file does not exist.
    pub fn read_chunk_raw(path: &Path, local_x: i32, local_z: i32) -> Result<Option<Vec<u8>>> {
        LAST_READ_MS.store(monotonic_ms(), Ordering::Relaxed);
        if let Some(hit) = Self::take_prefetched(path, local_x, local_z) {
            return Ok(Some(hit));
        }
        let Some((compression_id, payload)) =
            Self::read_compressed_payload(path, local_x, local_z)?
        else {
            return Ok(None);
        };
        let raw = decompress_record(compression_id, &payload, MAX_RECORD_DECOMPRESSED_BYTES)?;
        Ok(Some(raw))
    }

    /// Reads and decompresses a single chunk directly into `out` when it fits,
    /// avoiding intermediate `Vec` allocation for zlib/uncompressed chunks.
    ///
    /// Returns:
    /// - `Ok(None)` when the chunk slot is empty or the file does not exist.
    /// - `Ok(Some(Ok(len)))` when written directly into `out[..len]`.
    /// - `Ok(Some(Err(raw)))` when `out` was too small and fallback bytes are returned.
    pub fn read_chunk_raw_into(
        path: &Path,
        local_x: i32,
        local_z: i32,
        out: &mut [u8],
    ) -> Result<Option<std::result::Result<usize, Vec<u8>>>> {
        LAST_READ_MS.store(monotonic_ms(), Ordering::Relaxed);
        if let Some(hit) = Self::take_prefetched(path, local_x, local_z) {
            if hit.len() <= out.len() {
                out[..hit.len()].copy_from_slice(&hit);
                return Ok(Some(Ok(hit.len())));
            }
            return Ok(Some(Err(hit)));
        }
        let Some((compression_id, payload)) =
            Self::read_compressed_payload(path, local_x, local_z)?
        else {
            return Ok(None);
        };
        match compression_id {
            COMPRESSION_NONE => {
                if payload.len() > MAX_RECORD_DECOMPRESSED_BYTES {
                    return Err(GluonError::Compression(format!(
                        "uncompressed record {} exceeds limit {MAX_RECORD_DECOMPRESSED_BYTES}",
                        payload.len()
                    )));
                }
                if payload.len() <= out.len() {
                    out[..payload.len()].copy_from_slice(&payload);
                    Ok(Some(Ok(payload.len())))
                } else {
                    Ok(Some(Err(payload)))
                }
            }
            #[cfg(feature = "net")]
            COMPRESSION_ZLIB => {
                if let Ok(Some(written)) =
                    crate::net::zlib_decompress_into(&payload, MAX_RECORD_DECOMPRESSED_BYTES, out)
                {
                    return Ok(Some(Ok(written)));
                }
                let raw =
                    decompress_record(compression_id, &payload, MAX_RECORD_DECOMPRESSED_BYTES)?;
                Ok(Some(Err(raw)))
            }
            _ => {
                let raw =
                    decompress_record(compression_id, &payload, MAX_RECORD_DECOMPRESSED_BYTES)?;
                if raw.len() <= out.len() {
                    out[..raw.len()].copy_from_slice(&raw);
                    Ok(Some(Ok(raw.len())))
                } else {
                    Ok(Some(Err(raw)))
                }
            }
        }
    }

    /// Reads multiple chunks from the same region file on the dedicated I/O pool.
    pub fn read_chunks_batch(
        pools: &GluonPools,
        path: &Path,
        coords: &[(i32, i32)],
    ) -> Vec<Result<Option<Vec<u8>>>> {
        type ChunkReadJob = Box<dyn FnOnce() -> Result<Option<Vec<u8>>> + Send + 'static>;
        let jobs: Vec<ChunkReadJob> = coords
            .iter()
            .map(|&(lx, lz)| {
                let p = path.to_path_buf();
                let job: ChunkReadJob = Box::new(move || Self::read_chunk_raw(&p, lx, lz));
                job
            })
            .collect();

        let started = Instant::now();
        let results = pools.run_io_batch(jobs);
        pools.record_io_read(started.elapsed().as_nanos() as u64);

        results
            .into_iter()
            .map(|outer| match outer {
                Ok(inner) => inner,
                Err(e) => Err(e),
            })
            .collect()
    }
}

fn parse_region_coords(path: &Path) -> Option<(i32, i32)> {
    let name = path.file_name()?.to_str()?;
    let mut parts = name.split('.');
    if parts.next()? != "r" {
        return None;
    }
    let rx: i32 = parts.next()?.parse().ok()?;
    let rz: i32 = parts.next()?.parse().ok()?;
    if parts.next()? != "mca" {
        return None;
    }
    Some((rx, rz))
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::Compression;
    use flate2::write::ZlibEncoder;
    use std::io::Write;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("gluon_anvil_{tag}_{nanos}"));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn build_mca(slot: usize, compression: u8, payload: &[u8]) -> Vec<u8> {
        let mut buf = vec![0u8; HEADER_BYTES];
        let total = 5 + payload.len();
        let sectors = total.div_ceil(SECTOR_BYTES).max(1);
        let offset = 2u32;
        buf[slot * 4] = ((offset >> 16) & 0xFF) as u8;
        buf[slot * 4 + 1] = ((offset >> 8) & 0xFF) as u8;
        buf[slot * 4 + 2] = (offset & 0xFF) as u8;
        buf[slot * 4 + 3] = sectors as u8;

        let mut body = vec![0u8; sectors * SECTOR_BYTES];
        let rec_len = (payload.len() + 1) as u32;
        body[..4].copy_from_slice(&rec_len.to_be_bytes());
        body[4] = compression;
        body[5..5 + payload.len()].copy_from_slice(payload);
        buf.extend_from_slice(&body);
        buf
    }

    #[test]
    fn lz4_roundtrip_and_zip_bomb_guard() {
        let mut sample = Vec::new();
        for i in 0..512u32 {
            sample.extend_from_slice(b"minecraft:stone_bricks|");
            sample.extend_from_slice(&i.to_le_bytes());
        }
        let compressed = encode_lz4_block(&sample);
        assert!(compressed.len() < sample.len());
        let decoded = decode_lz4_block(&compressed, sample.len()).unwrap();
        assert_eq!(decoded, sample);
        // Reject when exceeding max_output.
        assert!(decode_lz4_block(&compressed, sample.len() - 1).is_none());
    }

    #[test]
    fn lz4_decode_overlapping_matches() {
        // offset=1 run: 1 literal 'Z', match_len 9 -> "Z" * 10.
        let run_block: [u8; 4] = [0x15, b'Z', 1, 0];
        assert_eq!(decode_lz4_block(&run_block, 64).unwrap(), vec![b'Z'; 10]);
        // offset=3 period with match_len (10) > offset: "abc" repeated.
        let mut period_block = vec![0x36u8];
        period_block.extend_from_slice(b"abc");
        period_block.extend_from_slice(&3u16.to_le_bytes());
        assert_eq!(
            decode_lz4_block(&period_block, 64).unwrap(),
            b"abcabcabcabca".to_vec()
        );
        // offset=16 period, match longer than the period.
        let mut wide_block = vec![0xFFu8, 1u8]; // 15+1 literals, match ext follows offset
        wide_block.extend_from_slice(b"0123456789abcdef");
        wide_block.extend_from_slice(&16u16.to_le_bytes());
        wide_block.push(20u8); // match_len = 4 + 15 + 20 = 39
        let mut expected = b"0123456789abcdef".repeat(4);
        expected.truncate(16 + 39);
        assert_eq!(decode_lz4_block(&wide_block, 128).unwrap(), expected);
    }

    #[test]
    fn mca_read_zlib_lz4_external_mcc_and_batch() {
        let dir = temp_dir("all");
        let raw_payload = b"\x0A\x00\x00HelloAnvilChunk\x00".repeat(20);

        // 1. zlib chunk at (1, 2)
        let mut enc = ZlibEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(&raw_payload).unwrap();
        let zlib_bytes = enc.finish().unwrap();
        let mca_path = dir.join("r.0.0.mca");
        std::fs::write(
            &mca_path,
            build_mca(2 * 32 + 1, COMPRESSION_ZLIB, &zlib_bytes),
        )
        .unwrap();

        let got = AnvilRegionReader::read_chunk_raw(&mca_path, 1, 2)
            .unwrap()
            .unwrap();
        assert_eq!(got, raw_payload);
        assert_eq!(detect_storage_format(&got), StorageFormat::VanillaAnvil);
        assert!(
            AnvilRegionReader::read_chunk_raw(&mca_path, 0, 0)
                .unwrap()
                .is_none()
        );

        // 2. external .mcc LZ4 chunk at (3, 4)
        let lz4_bytes = encode_lz4_block(&raw_payload);
        let mca_ext = dir.join("r.1.0.mca");
        let mcc_path = dir.join("c.35.4.mcc"); // 1*32 + 3 = 35
        std::fs::write(
            &mca_ext,
            build_mca(4 * 32 + 3, COMPRESSION_LZ4 | EXTERNAL_CHUNK_FLAG, &[]),
        )
        .unwrap();
        std::fs::write(&mcc_path, &lz4_bytes).unwrap();
        let got_ext = AnvilRegionReader::read_chunk_raw(&mca_ext, 3, 4)
            .unwrap()
            .unwrap();
        assert_eq!(got_ext, raw_payload);

        // 3. batch read on I/O pool
        let pools = GluonPools::new(2, 2).unwrap();
        let batch = AnvilRegionReader::read_chunks_batch(&pools, &mca_path, &[(1, 2), (0, 0)]);
        assert_eq!(batch.len(), 2);
        assert_eq!(
            batch[0].as_ref().unwrap().as_deref(),
            Some(raw_payload.as_slice())
        );
        assert!(batch[1].as_ref().unwrap().is_none());
        assert_eq!(pools.io_read_ops(), 1);

        // 4. invalidate_cache removes cached header cleanly
        assert!(header_cache().read().contains_key(&mca_path));
        AnvilRegionReader::invalidate_cache(&mca_path);
        assert!(!header_cache().read().contains_key(&mca_path));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn prefetch_populates_and_invalidates_cleanly() {
        let dir = temp_dir("prefetch");
        let raw_payload = b"\x0A\x00\x00PrefetchChunk\x00".repeat(16);
        let lz4_bytes = encode_lz4_block(&raw_payload);
        let mca_path = dir.join("r.0.0.mca");

        // Build 2-chunk region: (0,0) and (1,0)
        let mut buf = vec![0u8; HEADER_BYTES];
        for (slot, offset) in [(0usize, 2u32), (1usize, 3u32)] {
            buf[slot * 4] = 0;
            buf[slot * 4 + 1] = 0;
            buf[slot * 4 + 2] = offset as u8;
            buf[slot * 4 + 3] = 1;
        }
        for _ in 0..2 {
            let mut body = vec![0u8; SECTOR_BYTES];
            let rec_len = (lz4_bytes.len() + 1) as u32;
            body[..4].copy_from_slice(&rec_len.to_be_bytes());
            body[4] = COMPRESSION_LZ4;
            body[5..5 + lz4_bytes.len()].copy_from_slice(&lz4_bytes);
            buf.extend_from_slice(&body);
        }
        std::fs::write(&mca_path, buf).unwrap();

        assert_eq!(
            AnvilRegionReader::read_chunk_raw(&mca_path, 0, 0)
                .unwrap()
                .unwrap(),
            raw_payload
        );
        let pools = GluonPools::new(2, 1).unwrap();
        AnvilRegionReader::schedule_prefetch(&pools, &mca_path, 0, 0);
        // Wait briefly for the background I/O worker to finish prefetching (1, 0).
        for _ in 0..50 {
            if prefetch_cache()
                .lock()
                .entries
                .contains_key(&(mca_path.clone(), 1, 0))
            {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        assert_eq!(
            AnvilRegionReader::take_prefetched(&mca_path, 1, 0),
            Some(raw_payload)
        );
        AnvilRegionReader::invalidate_cache(&mca_path);
        assert!(
            !prefetch_cache()
                .lock()
                .scheduled_regions
                .contains(&mca_path)
        );
        let _ = std::fs::remove_dir_all(&dir);
    }
}
