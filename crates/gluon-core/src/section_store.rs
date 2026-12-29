//! Off-heap tiered (LZ4 Warm / Zstd Cold + trained dictionary) storage for inactive
//! chunk sections with 100%-collision-free content-addressed deduplication.
//!
//! Uses generational handles from [`HandleTable`] so Java never touches raw pointers.

use std::hash::Hasher;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Instant;

use parking_lot::{Mutex, RwLock};
use rayon::prelude::*;
use rustc_hash::{FxHashMap, FxHasher};

use crate::anvil::{decode_lz4_block, encode_lz4_block};
use crate::error::{GluonError, Result};
use crate::handles::{Handle, HandleTable};
use crate::pools::GluonPools;

const ZSTD_COLD_LEVEL: i32 = 3;
const DICT_TARGET_SAMPLES: usize = 64;
const DICT_SIZE_BYTES: usize = 16 * 1024;
const DICT_SAMPLE_MIN_BYTES: usize = 64;
const DICT_SAMPLE_MAX_BYTES: usize = 4096;

#[inline]
fn now_ms() -> u64 {
    static EPOCH: OnceLock<Instant> = OnceLock::new();
    let epoch = EPOCH.get_or_init(Instant::now);
    epoch.elapsed().as_millis() as u64
}

#[inline]
fn hash_bytes(bytes: &[u8]) -> u64 {
    let mut hasher = FxHasher::default();
    hasher.write(bytes);
    hasher.finish()
}

/// Compression codec used for a stored off-heap section.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum StorageCodec {
    Raw = 0,
    Lz4 = 1,
    Zstd = 2,
    ZstdDict = 3,
}

impl StorageCodec {
    #[inline]
    const fn is_cold(self) -> bool {
        matches!(self, Self::Zstd | Self::ZstdDict)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
struct DedupKey {
    raw_hash: u64,
    raw_len: u32,
    codec: StorageCodec,
}

struct SharedPayload {
    key: DedupKey,
    payload: Box<[u8]>,
}

/// Snapshot of off-heap section storage usage.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct SectionStoreStats {
    pub stored_sections: u64,
    pub cold_sections: u64,
    pub raw_bytes: u64,
    pub compressed_bytes: u64,
}

struct CompressedCandidate {
    world_id: u64,
    raw_hash: u64,
    raw_len: u32,
    codec: StorageCodec,
    payload: Box<[u8]>,
}

struct StoredSection {
    world_id: u64,
    raw_len: u32,
    stored_at_ms: u64,
    shared: Arc<SharedPayload>,
}

/// Thread-safe off-heap tiered section store with dictionary Zstd, deduplication,
/// and per-world cleanup.
pub struct SectionStore {
    table: HandleTable<StoredSection>,
    dedup: Mutex<FxHashMap<DedupKey, Vec<Arc<SharedPayload>>>>,
    dict: RwLock<Option<Arc<Vec<u8>>>>,
    dict_samples: Mutex<Option<Vec<Vec<u8>>>>,
    stored_sections: AtomicU64,
    cold_sections: AtomicU64,
    raw_bytes: AtomicU64,
    compressed_bytes: AtomicU64,
}

impl Default for SectionStore {
    fn default() -> Self {
        Self::new()
    }
}

impl SectionStore {
    #[must_use]
    pub fn new() -> Self {
        Self {
            table: HandleTable::new(),
            dedup: Mutex::new(FxHashMap::default()),
            dict: RwLock::new(None),
            dict_samples: Mutex::new(Some(Vec::new())),
            stored_sections: AtomicU64::new(0),
            cold_sections: AtomicU64::new(0),
            raw_bytes: AtomicU64::new(0),
            compressed_bytes: AtomicU64::new(0),
        }
    }

    fn maybe_collect_dict_sample(&self, raw: &[u8]) {
        if raw.len() < DICT_SAMPLE_MIN_BYTES || raw.len() > DICT_SAMPLE_MAX_BYTES {
            return;
        }
        let samples_to_train = {
            let mut guard = self.dict_samples.lock();
            let Some(ref mut samples) = *guard else {
                return;
            };
            samples.push(raw.to_vec());
            if samples.len() >= DICT_TARGET_SAMPLES {
                guard.take()
            } else {
                None
            }
        };
        if let Some(samples) = samples_to_train
            && let Ok(trained) = zstd::dict::from_samples(&samples, DICT_SIZE_BYTES)
            && !trained.is_empty()
        {
            *self.dict.write() = Some(Arc::new(trained));
        }
    }

    fn current_dict(&self) -> Option<Arc<Vec<u8>>> {
        self.dict.read().as_ref().map(Arc::clone)
    }

    fn compress_zstd(raw: &[u8], dict: Option<&[u8]>) -> Option<(StorageCodec, Box<[u8]>)> {
        if raw.is_empty() {
            return None;
        }
        if let Some(d) = dict
            && let Ok(mut compressor) = zstd::bulk::Compressor::with_dictionary(ZSTD_COLD_LEVEL, d)
            && let Ok(compressed) = compressor.compress(raw)
            && compressed.len() < raw.len()
        {
            return Some((StorageCodec::ZstdDict, compressed.into_boxed_slice()));
        }
        if let Ok(compressed) = zstd::bulk::compress(raw, ZSTD_COLD_LEVEL)
            && compressed.len() < raw.len()
        {
            return Some((StorageCodec::Zstd, compressed.into_boxed_slice()));
        }
        None
    }

    fn compress_candidate(
        world_id: u64,
        raw: &[u8],
        codec: StorageCodec,
        dict: Option<&[u8]>,
    ) -> CompressedCandidate {
        let raw_hash = hash_bytes(raw);
        let (final_codec, payload) = match codec {
            StorageCodec::Raw => (StorageCodec::Raw, raw.to_vec().into_boxed_slice()),
            StorageCodec::Lz4 => {
                let compressed = encode_lz4_block(raw);
                if !raw.is_empty() && compressed.len() < raw.len() {
                    (StorageCodec::Lz4, compressed.into_boxed_slice())
                } else {
                    (StorageCodec::Raw, raw.to_vec().into_boxed_slice())
                }
            }
            StorageCodec::Zstd | StorageCodec::ZstdDict => {
                if let Some(res) = Self::compress_zstd(raw, dict) {
                    res
                } else {
                    let lz4 = encode_lz4_block(raw);
                    if !raw.is_empty() && lz4.len() < raw.len() {
                        (StorageCodec::Lz4, lz4.into_boxed_slice())
                    } else {
                        (StorageCodec::Raw, raw.to_vec().into_boxed_slice())
                    }
                }
            }
        };
        CompressedCandidate {
            world_id,
            raw_hash,
            raw_len: raw.len() as u32,
            codec: final_codec,
            payload,
        }
    }

    fn intern_shared(
        &self,
        raw_hash: u64,
        raw_len: u32,
        codec: StorageCodec,
        payload: Box<[u8]>,
    ) -> Arc<SharedPayload> {
        let key = DedupKey {
            raw_hash,
            raw_len,
            codec,
        };
        let mut map = self.dedup.lock();
        let bucket = map.entry(key).or_default();
        if let Some(existing) = bucket
            .iter()
            .find(|e| e.payload.as_ref() == payload.as_ref())
        {
            return Arc::clone(existing);
        }
        let added_bytes = payload.len() as u64;
        let arc = Arc::new(SharedPayload { key, payload });
        bucket.push(Arc::clone(&arc));
        self.compressed_bytes
            .fetch_add(added_bytes, Ordering::Relaxed);
        arc
    }

    fn release_shared(&self, shared: Arc<SharedPayload>) {
        let key = shared.key;
        let mut map = self.dedup.lock();
        drop(shared);
        if let Some(bucket) = map.get_mut(&key) {
            let mut freed_bytes = 0u64;
            bucket.retain(|entry| {
                if Arc::strong_count(entry) == 1 {
                    freed_bytes += entry.payload.len() as u64;
                    false
                } else {
                    true
                }
            });
            if freed_bytes > 0 {
                self.compressed_bytes
                    .fetch_sub(freed_bytes, Ordering::Relaxed);
            }
            if bucket.is_empty() {
                map.remove(&key);
            }
        }
    }

    fn insert_candidate(&self, cand: CompressedCandidate) -> Handle {
        let raw_len = u64::from(cand.raw_len);
        let is_cold = cand.codec.is_cold();
        let shared = self.intern_shared(cand.raw_hash, cand.raw_len, cand.codec, cand.payload);
        let entry = StoredSection {
            world_id: cand.world_id,
            raw_len: cand.raw_len,
            stored_at_ms: now_ms(),
            shared,
        };
        let handle = self.table.insert(entry);
        self.stored_sections.fetch_add(1, Ordering::Relaxed);
        if is_cold {
            self.cold_sections.fetch_add(1, Ordering::Relaxed);
        }
        self.raw_bytes.fetch_add(raw_len, Ordering::Relaxed);
        handle
    }

    /// Compresses and stores a single section off-heap using LZ4 (Warm tier).
    pub fn store(&self, world_id: u64, raw: &[u8]) -> Handle {
        self.maybe_collect_dict_sample(raw);
        let cand = Self::compress_candidate(world_id, raw, StorageCodec::Lz4, None);
        self.insert_candidate(cand)
    }

    /// Compresses and stores a batch of sections using the requested [`StorageCodec`].
    pub fn store_batch_with_codec(
        &self,
        pools: &GluonPools,
        world_id: u64,
        slices: &[&[u8]],
        codec: StorageCodec,
    ) -> Vec<Handle> {
        if slices.is_empty() {
            return Vec::new();
        }
        // Sample incoming sections for Zstd dictionary training until ready.
        for &raw in slices {
            if self.dict.read().is_some() {
                break;
            }
            self.maybe_collect_dict_sample(raw);
        }
        let dict_arc = if codec.is_cold() {
            self.current_dict()
        } else {
            None
        };
        let dict_ref = dict_arc.as_deref().map(Vec::as_slice);

        let cands: Vec<CompressedCandidate> = if slices.len() >= 4 {
            pools.cpu().install(|| {
                slices
                    .par_iter()
                    .map(|raw| Self::compress_candidate(world_id, raw, codec, dict_ref))
                    .collect()
            })
        } else {
            slices
                .iter()
                .map(|raw| Self::compress_candidate(world_id, raw, codec, dict_ref))
                .collect()
        };

        let mut handles = Vec::with_capacity(cands.len());
        for cand in cands {
            handles.push(self.insert_candidate(cand));
        }
        handles
    }

    /// Compresses a batch of sections in parallel on the CPU-bound `rayon` pool (LZ4 Warm tier).
    pub fn store_batch(&self, pools: &GluonPools, world_id: u64, slices: &[&[u8]]) -> Vec<Handle> {
        self.store_batch_with_codec(pools, world_id, slices, StorageCodec::Lz4)
    }

    /// Re-compresses aged Warm (LZ4) sections into Cold (Zstd / ZstdDict) in place, preserving handles.
    pub fn promote_cold(
        &self,
        pools: &GluonPools,
        world_id: u64,
        min_age_ms: u64,
        max_batch: usize,
    ) -> usize {
        if max_batch == 0 {
            return 0;
        }
        let now = now_ms();
        let handles = self.table.collect_handles(max_batch, |entry| {
            entry.world_id == world_id
                && entry.shared.key.codec == StorageCodec::Lz4
                && now.saturating_sub(entry.stored_at_ms) >= min_age_ms
        });
        if handles.is_empty() {
            return 0;
        }

        let mut jobs: Vec<(Handle, Arc<SharedPayload>)> = Vec::with_capacity(handles.len());
        for handle in handles {
            if let Some(job) = self.table.with_ref(handle, |entry| {
                if entry.shared.key.codec == StorageCodec::Lz4 {
                    Some((handle, Arc::clone(&entry.shared)))
                } else {
                    None
                }
            }) && let Some(j) = job
            {
                jobs.push(j);
            }
        }
        if jobs.is_empty() {
            return 0;
        }

        let dict_arc = self.current_dict();
        let dict_ref = dict_arc.as_deref().map(Vec::as_slice);

        let recompress = |(handle, old_shared): (Handle, Arc<SharedPayload>)| {
            let raw_len = old_shared.key.raw_len as usize;
            let raw = decode_lz4_block(&old_shared.payload, raw_len)?;
            let (new_codec, zstd_bytes) = Self::compress_zstd(&raw, dict_ref)?;
            if zstd_bytes.len() < old_shared.payload.len() {
                Some((
                    handle,
                    old_shared.key.raw_hash,
                    old_shared.key.raw_len,
                    new_codec,
                    zstd_bytes,
                ))
            } else {
                None
            }
        };

        type PromoteUpgrade = (Handle, u64, u32, StorageCodec, Box<[u8]>);
        let upgrades: Vec<PromoteUpgrade> = if jobs.len() >= 4 {
            pools
                .cpu()
                .install(|| jobs.into_par_iter().filter_map(recompress).collect())
        } else {
            jobs.into_iter().filter_map(recompress).collect()
        };

        let mut promoted = 0usize;
        for (handle, raw_hash, raw_len, new_codec, zstd_payload) in upgrades {
            let new_shared = self.intern_shared(raw_hash, raw_len, new_codec, zstd_payload);
            let old_opt = self.table.with_mut(handle, |entry| {
                if entry.shared.key.codec != StorageCodec::Lz4 {
                    return None;
                }
                let prev = std::mem::replace(&mut entry.shared, Arc::clone(&new_shared));
                Some(prev)
            });
            match old_opt {
                Some(Some(prev)) => {
                    self.release_shared(prev);
                    self.cold_sections.fetch_add(1, Ordering::Relaxed);
                    promoted += 1;
                }
                _ => {
                    self.release_shared(new_shared);
                }
            }
        }
        promoted
    }

    /// Decompresses and returns a copy of the section bytes identified by `handle`.
    pub fn load(&self, handle: Handle) -> Result<Vec<u8>> {
        let dict_arc = self.current_dict();
        let result = self
            .table
            .with_ref(handle, |entry| match entry.shared.key.codec {
                StorageCodec::Raw => Ok(entry.shared.payload.to_vec()),
                StorageCodec::Lz4 => {
                    decode_lz4_block(&entry.shared.payload, entry.raw_len as usize)
                        .ok_or_else(|| GluonError::Compression("corrupt stored LZ4 section".into()))
                }
                StorageCodec::Zstd => {
                    zstd::bulk::decompress(&entry.shared.payload, entry.raw_len as usize).map_err(
                        |e| GluonError::Compression(format!("corrupt stored Zstd section: {e}")),
                    )
                }
                StorageCodec::ZstdDict => {
                    let Some(ref d) = dict_arc else {
                        return Err(GluonError::Compression(
                            "missing Zstd dictionary for stored section".into(),
                        ));
                    };
                    let mut decompressor = zstd::bulk::Decompressor::with_dictionary(d)
                        .map_err(|e| GluonError::Compression(format!("zstd dict init: {e}")))?;
                    decompressor
                        .decompress(&entry.shared.payload, entry.raw_len as usize)
                        .map_err(|e| {
                            GluonError::Compression(format!("corrupt ZstdDict section: {e}"))
                        })
                }
            });
        match result {
            Some(inner) => inner,
            None => Err(GluonError::InvalidHandle(handle.raw())),
        }
    }

    /// Frees a single stored section and invalidates its handle.
    pub fn remove(&self, handle: Handle) -> bool {
        if let Some(entry) = self.table.remove(handle) {
            self.stored_sections.fetch_sub(1, Ordering::Relaxed);
            if entry.shared.key.codec.is_cold() {
                self.cold_sections.fetch_sub(1, Ordering::Relaxed);
            }
            self.raw_bytes
                .fetch_sub(u64::from(entry.raw_len), Ordering::Relaxed);
            self.release_shared(entry.shared);
            true
        } else {
            false
        }
    }

    /// Drops every stored section belonging to `world_id` and returns the freed count.
    pub fn clear_world(&self, world_id: u64) -> usize {
        let mut freed_raw = 0u64;
        let mut freed_cold = 0u64;
        let mut to_release = Vec::new();
        let removed = self.table.retain(|entry| {
            if entry.world_id == world_id {
                freed_raw += u64::from(entry.raw_len);
                if entry.shared.key.codec.is_cold() {
                    freed_cold += 1;
                }
                to_release.push(Arc::clone(&entry.shared));
                false
            } else {
                true
            }
        });
        for shared in to_release {
            self.release_shared(shared);
        }
        if removed > 0 {
            self.stored_sections
                .fetch_sub(removed as u64, Ordering::Relaxed);
            if freed_cold > 0 {
                self.cold_sections.fetch_sub(freed_cold, Ordering::Relaxed);
            }
            self.raw_bytes.fetch_sub(freed_raw, Ordering::Relaxed);
        }
        removed
    }

    /// Drops every stored section across all worlds and clears any trained dictionary.
    pub fn clear_all(&self) {
        self.table.clear();
        self.dedup.lock().clear();
        *self.dict.write() = None;
        *self.dict_samples.lock() = Some(Vec::new());
        self.stored_sections.store(0, Ordering::Relaxed);
        self.cold_sections.store(0, Ordering::Relaxed);
        self.raw_bytes.store(0, Ordering::Relaxed);
        self.compressed_bytes.store(0, Ordering::Relaxed);
    }

    /// Current off-heap section storage statistics.
    #[must_use]
    pub fn stats(&self) -> SectionStoreStats {
        SectionStoreStats {
            stored_sections: self.stored_sections.load(Ordering::Relaxed),
            cold_sections: self.cold_sections.load(Ordering::Relaxed),
            raw_bytes: self.raw_bytes.load(Ordering::Relaxed),
            compressed_bytes: self.compressed_bytes.load(Ordering::Relaxed),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn batch_store_load_and_clear_world() {
        let pools = GluonPools::new(2, 1).unwrap();
        let store = SectionStore::new();
        let sec_a = vec![0x42u8; 4096];
        let sec_b = (0..4096u32).map(|i| (i % 7) as u8).collect::<Vec<_>>();
        let sec_c = vec![0x11u8; 2048];

        let h_w1 = store.store_batch(&pools, 1, &[&sec_a, &sec_b]);
        let h_w2 = store.store(2, &sec_c);
        assert_eq!(store.stats().stored_sections, 3);
        assert_eq!(store.stats().cold_sections, 0);
        assert!(store.stats().compressed_bytes < store.stats().raw_bytes);

        assert_eq!(store.load(h_w1[0]).unwrap(), sec_a);
        assert_eq!(store.load(h_w1[1]).unwrap(), sec_b);
        assert_eq!(store.load(h_w2).unwrap(), sec_c);

        assert_eq!(store.clear_world(1), 2);
        assert_eq!(store.stats().stored_sections, 1);
        assert!(store.load(h_w1[0]).is_err());
        assert_eq!(store.load(h_w2).unwrap(), sec_c);

        assert!(store.remove(h_w2));
        assert!(!store.remove(h_w2));
        assert_eq!(store.stats(), SectionStoreStats::default());
    }

    #[test]
    fn zstd_cold_store_and_promote_preserves_handles() {
        let pools = GluonPools::new(2, 1).unwrap();
        let store = SectionStore::new();
        let pattern: Vec<u8> = (0..8192u32).map(|i| ((i * 13) % 19) as u8).collect();

        let h_cold = store.store_batch_with_codec(&pools, 7, &[&pattern], StorageCodec::Zstd);
        assert_eq!(store.stats().cold_sections, 1);
        assert_eq!(store.load(h_cold[0]).unwrap(), pattern);
        let zstd_bytes = store.stats().compressed_bytes;

        let h_warm = store.store_batch(&pools, 8, &[&pattern]);
        let before_stats = store.stats();
        let lz4_bytes = before_stats.compressed_bytes - zstd_bytes;
        assert!(
            zstd_bytes < lz4_bytes,
            "expected Zstd ({zstd_bytes}) < LZ4 ({lz4_bytes}) on structured data"
        );

        let promoted = store.promote_cold(&pools, 8, 0, 16);
        assert_eq!(promoted, 1);
        assert_eq!(store.stats().cold_sections, 2);
        assert_eq!(store.stats().compressed_bytes, zstd_bytes);
        assert_eq!(store.load(h_warm[0]).unwrap(), pattern);
        assert_eq!(store.clear_world(7) + store.clear_world(8), 2);
        assert_eq!(store.stats(), SectionStoreStats::default());
    }

    #[test]
    fn zstd_dictionary_trains_and_roundtrips() {
        let pools = GluonPools::new(2, 1).unwrap();
        let store = SectionStore::new();
        let samples: Vec<Vec<u8>> = (0..DICT_TARGET_SAMPLES)
            .map(|i| {
                let mut v = Vec::with_capacity(2048);
                for j in 0..128u32 {
                    v.extend_from_slice(b"stone_air_dirt_");
                    v.push(((i as u32 + j) % 7) as u8);
                }
                v
            })
            .collect();
        let refs: Vec<&[u8]> = samples.iter().map(Vec::as_slice).collect();
        let handles = store.store_batch_with_codec(&pools, 3, &refs, StorageCodec::Zstd);
        assert_eq!(handles.len(), DICT_TARGET_SAMPLES);
        assert_eq!(store.stats().cold_sections, DICT_TARGET_SAMPLES as u64);
        for (h, orig) in handles.iter().zip(samples.iter()) {
            assert_eq!(store.load(*h).unwrap(), *orig);
        }
        store.clear_all();
        assert_eq!(store.stats(), SectionStoreStats::default());
    }

    #[test]
    fn dedup_identical_sections_shares_single_allocation() {
        let pools = GluonPools::new(2, 1).unwrap();
        let store = SectionStore::new();
        let uniform = vec![0xFFu8; 2048];
        let slices: Vec<&[u8]> = vec![uniform.as_slice(); 64];

        let handles = store.store_batch(&pools, 5, &slices);
        let stats = store.stats();
        assert_eq!(stats.stored_sections, 64);
        assert_eq!(stats.raw_bytes, 64 * 2048);
        assert!(
            stats.compressed_bytes < 128,
            "expected single shared payload (<128 B), got {}",
            stats.compressed_bytes
        );

        for &h in &handles[..63] {
            assert!(store.remove(h));
        }
        assert_eq!(store.stats().stored_sections, 1);
        assert_eq!(store.stats().compressed_bytes, stats.compressed_bytes);
        assert_eq!(store.load(handles[63]).unwrap(), uniform);

        assert!(store.remove(handles[63]));
        assert_eq!(store.stats(), SectionStoreStats::default());
    }
}
