# Gluon

Cross-loader (**Fabric + NeoForge**) optimization mod for **Minecraft: Java Edition 26.4.1+** (built-in Vulkan 1.3 renderer untouched) powered by a safe **Rust `cdylib`** core via the **Java 25 FFM API (`java.lang.foreign`)**.

## Key Features (v0.10.2)
- **GLFS v2 Chunk Decode (`RegionFileStorageMixin` + `SerializableChunkDataMixin`)**: Rust decodes paletted sections (palette + packed bit-storage) and strips them from the rest-of-chunk compound, so Java never materializes section `CompoundTag` trees; strict validation with full vanilla fallback (`glfs=` / `glfsFb=` counters, `glfs_enabled` kill-switch).
- **Zero-copy `.mca` / `.mcc` Reader (`RegionFileStorageMixin` + `MemorySegmentDataInput`)**:
  - Rust `.mca`/`.mcc` reader with `Arc<[u8; 8192]>` cached headers, bounded open-file handles, lock-free decompression, and a predictive directional dual-pool `4 MiB` async prefetcher (tracks travel vector `(vx, vz)`, `io_pool` reads neighbor batches, `rayon` `cpu_pool` decompresses in parallel; auto-evicted after 5s idle).
  - Feeds `NbtIo.read` directly from off-heap memory (zero `byte[]` / `DataInputStream` allocation) with a 512-slot per-thread ASCII string intern cache.
- **Accelerated Auto-Save (`RegionFileVersionMixin` + `GluonZlibOutputStream`)**:
  - Compresses standard DEFLATE/zlib (`.mca` `id == 2`) chunk writes via Rust `zlib-rs` while keeping the on-disk format 100% vanilla-compatible.
- **Tiered Off-Heap Sections & Light (`PalettedContainerMixin` + `DataLayerMixin`)**:
  - Zero-allocation sweeper copies idle `SimpleBitStorage` and vanilla `DataLayer` (exact class check) arrays straight into Rust's off-heap `SectionStore`.
  - **Warm (LZ4)** → **Cold (Zstd + trained 16 KiB dictionary)** with **non-blocking background promotion (`gluon_section_promote_cold_async` on `rayon`)** and **content-addressed deduplication** (`FxHasher` + exact byte equality).
  - **Copy-on-Write `GluonBitStorageDedup` & `GluonLightDedup`**: shares identical `long[]` arrays (on network `read`/`write`, disk `unpack`, and `copy`) and identical `byte[2048]` light arrays across chunks and singleplayer server↔client with zero extra heap until mutated.
  - **Homogenous `DataLayer` Compaction**: immediately collapses uniform `byte[2048]` light nibble arrays to `defaultValue` + `data = null` (`lightCompact` counter in `/gluonstats`).
  - **`BlockStateBase$Cache` & `occlusionShapesByFace` Deduplication (`BlockStateBaseMixin` + `GluonStateCacheDedup`)**: collapses duplicate immutable block-state caches and face occlusion arrays by exact AABB value equality (`stateDedup` counter in `/gluonstats`; auto-disabled alongside `ferritecore`).
  - **`ThreadingDetector` Strip & Lazy Sweeper Registration**: replaces per-container `ThreadingDetector` instances (`Semaphore` + `ReentrantLock` + `NonfairSync` × 2) with a shared no-op instance and skips `acquire()`/`release()` lock traffic; skips registering `ZeroBitStorage`/empty `DataLayer` containers.
  - **`Identifier` String Deduplication (`IdentifierMixin` + `GluonStringDedup`)**: lock-free 16,384-slot direct-mapped `AtomicReferenceArray` (zero `WeakReference`, ~64 KB fixed footprint) sharing duplicate namespace/path strings across registries, recipes, models, and NBT on both client and server (`idDedup` counter in `/gluonstats`).
  - **Client Baked Model Deduplication (`BakedQuadMixin` + `BakedQuadMaterialInfoMixin` + `GluonClientDedup`)**: client-only canonicalization of `Vector3fc` vertex positions and `BakedQuad.MaterialInfo` records (`modelDedup` counter; auto-disabled alongside `ferritecore`).
  - **Singleplayer Zero-Copy Chunk Transfer (`ClientboundLevelChunkPacketDataMixin` + `LevelChunkMixin`)**: skips allocating/serializing the ~60 KB `byte[]` chunk buffer in pure singleplayer by passing CoW-shared `LevelChunkSection` snapshots (with lazy serialization fallback when LAN opens or mods access `STREAM_CODEC`; `localZC` counter in `/gluonstats`).
  - **Global NBT `StringTag` Deduplication (`StringTagMixin` + `GluonNbtStringDedup`)**: lock-free 8,192-slot direct-mapped cache (~64 KB fixed, zero `WeakReference`) deduplicating immutable `StringTag` instances across chunks, entities, block entities, items, and structures (`nbtStr` counter in `/gluonstats`).
  - **Adaptive + Budget-Aware Sweeper**: reacts to `MemoryMXBean` heap pressure (`NORMAL` / `PRESSURE` ≥55% / `CRITICAL` ≥70%) and defers/halves work when `avgTickTimeNanos` exceeds 25 ms / 40 ms.
  - Automatic GC reclamation via `ReferenceQueue` and full cleanup on world unload.
- **Zero-Copy Netty Networking (`CipherBaseMixin`, `CompressionDecoderMixin`, `CompressionEncoderMixin`)**:
  - Rust `AES-128-CFB8` (`AES-NI` + 16-block parallel decrypt) and `zlib-rs` packet compression with zero-copy direct `ByteBuf` support via `MemorySegment.ofBuffer`.
- **Automatic Mod Compatibility (`GluonCompatDetector`)**:
  - Automatically disables overlapping modules when `c2me` (`anvil_io`), `krypton`/`velocity-native` (`network`), `scalablelux`/`starlight`/`phosphor` (`light_offheap`), or `ferritecore` (`state_dedup`) are detected.
  - Compatible out-of-the-box with `sodium`, `lithium`, `ferritecore`, `modernfix`, `immediatelyfast`, `iris`, `distanthorizons`, and `voxy`.
- **SIMD Density Sampling (`simd_math.rs` + density sampler mixins)**:
  - Auto-vectorized `f32` batch operations (`Add`, `Mul`, `Clamp`, `Abs`, `Square`, `Cube`, `Squeeze`, `HalfNegative`, `QuarterNegative`) via `gluon_density_batch_op`, wired into the `sampleVolume` implementations of `UnaryFunction`/`BinaryFunction`/`ClampFunction` samplers (bit-exact vs vanilla, gated to batches ≥1024 elements, `density=` counter in `/gluonstats`).
  - Fast LZ4 block decode (memset / doubling-copy match expansion) for off-heap section loads and `.mca` prefetch.
- **`/gluonstats`**: live mode, off-heap MB, sections, cold count, compression ratio, CoW hits, heap %, I/O ops & avg ms, threads, ciphers, fallback counts, and compat report.

## Benchmark Results (MC 26.4.1, `-Xms512M -Xmx2G`, 3-way large-world warm load, post-GC `live_heap`)

| Run (`--large`, `view-distance=16`) | Server `Done (...)` | Wall | Peak RSS | Final RSS | Live Heap (post-GC) | Errors |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| Vanilla Warm Load | `1.639s` | `6.01s` | `852.6 MB` | `800.2 MB` | `223.2 MB` | `0` |
| Fabric Only Warm Load | `1.536s` | `10.08s` | `1142.2 MB` | `1113.2 MB` | `233.7 MB` | `0` |
| **Fabric + Gluon v0.7.0** | `1.712s` | `10.22s` | `1357.9 MB` | `1337.4 MB` | **`213.1 MB` (−20.6 MB vs Fabric, −10.1 MB vs Vanilla)** | `0` |

Live telemetry: `.mca` I/O **`0.04 ms/chunk` (`2,644 ops`)**, `7,560` off-heap sections (`cold=393`, `ratio=3.45x`), **`nbtStr=568,377`**, **`idDedup=540,411`**, **`stateDedup=60,279`**, **`cow=2,633`**, **`lightCompact=1,130`**, `fallbacks=0`.

## Running & Recommended JVM Flags (Java 25)
1. Place `gluon-0.10.2+mc26.4.1.jar` in your Fabric or NeoForge 26.4.1 `mods/` folder.
2. Recommended JVM flags:
   ```
   -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED
   ```
   Without `--enable-native-access=ALL-UNNAMED` (or on unsupported platforms), Gluon silently falls back to pure Java.

## Configuration (`config/gluon.properties`)
| Key | Default | Description |
| :--- | :---: | :--- |
| `enabled` | `true` | Master kill-switch |
| `anvil_io_enabled` | `true` | Rust `.mca`/`.mcc` reader + prefetcher |
| `anvil_write_zlib_enabled` | `true` | Rust `zlib-rs` auto-save compression |
| `section_offheap_enabled` | `true` | Off-heap `PalettedContainer` compression |
| `light_offheap_enabled` | `true` | Off-heap `DataLayer` light compression |
| `cow_dedup_enabled` | `true` | Copy-on-Write `long[]` / `byte[2048]` sharing |
| `strip_threading_detector` | `true` | Shared no-op `ThreadingDetector` + skip `acquire`/`release` |
| `dedup_blockstate_cache` | `true` | Deduplicate `BlockStateBase$Cache` & `occlusionShapesByFace` |
| `dedup_identifiers` | `true` | Deduplicate `Identifier` namespace/path strings |
| `dedup_nbt_strings` | `true` | Global lock-free NBT `StringTag` deduplication |
| `dedup_client_models` | `true` | Client-only `BakedQuad` vertex & `MaterialInfo` dedup |
| `singleplayer_zero_copy_enabled` | `true` | Zero-copy local chunk transfer in pure singleplayer |
| `auto_compat_enabled` | `true` | Auto-disable modules overlapping with other perf mods |
| `adaptive_memory_enabled` | `true` | `MemoryMXBean` Hot/Warm/Cold pressure policy |
| `network_codec_enabled` | `true` | Rust `zlib-rs` Netty packet compression |
| `network_crypto_enabled` | `true` | Rust `AES-NI` Netty `AES-128-CFB8` |
| `density_simd_enabled` | `true` | Rust SIMD density-function batch ops in world generation |
| `glfs_enabled` | `true` | Rust GLFS v2 decoded chunk sections (vanilla fallback on any doubt) |
| `cpu_threads` | `0` | `0` = auto (`cores / 4`, clamped `2..4`) |
| `io_threads` | `1` | Dedicated small blocking I/O pool |
| `section_idle_ms` | `4000` | Idle time before Warm LZ4 offload |
| `section_cold_ms` | `12000` | Age before Cold Zstd (dictionary) promotion |
| `section_sweep_interval_ticks` | `30` | Sweep interval in ticks |
| `section_sweep_batch` | `1024` | Max sections compressed per sweep |
| `section_min_longs` | `4` | Minimum `long[]` size for offload/dedup |

## Building
```powershell
cargo build --release -p gluon-ffi
python scripts/build_mods.py --version 0.10.2 --mc-version 26.4.1 --native-lib target/release/gluon_ffi.dll --out-dir mod/build/libs
```

Multi-platform CI builds (`windows-x86_64`, `linux-x86_64` with `mimalloc/local_dynamic_tls`, `linux-aarch64`, `macos-aarch64`) are configured in `.github/workflows/ci.yml`, and tagged releases (`v*`) are published automatically via `.github/workflows/release.yml`.
