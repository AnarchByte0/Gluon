# Gluon

Cross-loader (**Fabric + NeoForge**) optimization mod for **Minecraft: Java Edition 26.4.1+** (built-in Vulkan 1.3 renderer untouched) powered by a safe **Rust `cdylib`** core via the **Java 25 FFM API (`java.lang.foreign`)**.

## Key Features (v0.4.0)
- **Zero-copy `.mca` / `.mcc` Reader (`RegionFileStorageMixin` + `MemorySegmentDataInput`)**:
  - Rust `.mca`/`.mcc` reader with `Arc<[u8; 8192]>` cached headers, bounded open-file handles, lock-free decompression, and a bounded `4 MiB` async neighborhood prefetcher (auto-evicted after 5s idle).
  - Feeds `NbtIo.read` directly from off-heap memory (zero `byte[]` / `DataInputStream` allocation) with a 512-slot per-thread ASCII string intern cache.
- **Accelerated Auto-Save (`RegionFileVersionMixin` + `GluonZlibOutputStream`)**:
  - Compresses standard DEFLATE/zlib (`.mca` `id == 2`) chunk writes via Rust `zlib-rs` while keeping the on-disk format 100% vanilla-compatible.
- **Tiered Off-Heap Sections & Light (`PalettedContainerMixin` + `DataLayerMixin`)**:
  - Zero-allocation sweeper copies idle `SimpleBitStorage` and vanilla `DataLayer` (exact class check) arrays straight into Rust's off-heap `SectionStore`.
  - **Warm (LZ4)** → **Cold (Zstd + trained 16 KiB dictionary)** with **content-addressed deduplication** (`FxHasher` + exact byte equality).
  - **Copy-on-Write `GluonBitStorageDedup` & `GluonLightDedup`**: shares identical `long[]` arrays (on network `read`/`write`, disk `unpack`, and `copy`) and identical `byte[2048]` light arrays across chunks and singleplayer server↔client with zero extra heap until mutated.
  - **Homogenous `DataLayer` Compaction**: immediately collapses uniform `byte[2048]` light nibble arrays to `defaultValue` + `data = null` (`lightCompact` counter in `/gluonstats`).
  - **`BlockStateBase$Cache` & `occlusionShapesByFace` Deduplication (`BlockStateBaseMixin` + `GluonStateCacheDedup`)**: collapses duplicate immutable block-state caches and face occlusion arrays by exact AABB value equality (`stateDedup` counter in `/gluonstats`; auto-disabled alongside `ferritecore`).
  - **`ThreadingDetector` Strip & Lazy Sweeper Registration**: replaces per-container `ThreadingDetector` instances (`Semaphore` + `ReentrantLock` + `NonfairSync` × 2) with a shared no-op instance and skips `acquire()`/`release()` lock traffic; skips registering `ZeroBitStorage`/empty `DataLayer` containers.
  - **Adaptive + Budget-Aware Sweeper**: reacts to `MemoryMXBean` heap pressure (`NORMAL` / `PRESSURE` ≥65% / `CRITICAL` ≥80%) and defers/halves work when `avgTickTimeNanos` exceeds 25 ms / 40 ms.
  - Automatic GC reclamation via `ReferenceQueue` and full cleanup on world unload.
- **Zero-Copy Netty Networking (`CipherBaseMixin`, `CompressionDecoderMixin`, `CompressionEncoderMixin`)**:
  - Rust `AES-128-CFB8` (`AES-NI` + 16-block parallel decrypt) and `zlib-rs` packet compression with zero-copy direct `ByteBuf` support via `MemorySegment.ofBuffer`.
- **Automatic Mod Compatibility (`GluonCompatDetector`)**:
  - Automatically disables overlapping modules when `c2me` (`anvil_io`), `krypton`/`velocity-native` (`network`), `scalablelux`/`starlight`/`phosphor` (`light_offheap`), or `ferritecore` (`state_dedup`) are detected.
  - Compatible out-of-the-box with `sodium`, `lithium`, `ferritecore`, `modernfix`, `immediatelyfast`, `iris`, `distanthorizons`, and `voxy`.
- **SIMD Math Core (`simd_math.rs`)**:
  - Auto-vectorized `f32` batch operations (`Add`, `Mul`, `Clamp`, `Abs`, `Square`, `Cube`, `Squeeze`, `HalfNegative`, `QuarterNegative`) exposed via `gluon_density_batch_op`.
- **`/gluonstats`**: live mode, off-heap MB, sections, cold count, compression ratio, CoW hits, heap %, I/O ops & avg ms, threads, ciphers, fallback counts, and compat report.

## Benchmark Results (MC 26.4.1, `-Xms512M -Xmx2G`, 3-way warm load, post-GC `live_heap`)

| Run | Server `Done (...)` | Wall | Peak RSS | Final RSS | Live Heap (post-GC) | Mixin Errors |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| Vanilla Warm Load | `0.745s` | `4.62s` | `852.9 MB` | `772.3 MB` | `167.1 MB` | `0` |
| Fabric Only Warm Load | `0.878s` | `9.90s` | `868.6 MB` | `813.2 MB` | `178.5 MB` | `0` |
| **Fabric + Gluon v0.4.0** | **`0.852s`** | **`9.62s`** | `890.1 MB` | `821.8 MB` | **`172.1 MB` (−6.4 MB)** | `0` |

Live telemetry: `.mca` I/O **`0.04 ms/chunk` (`1,399 ops`)**, `6,726` off-heap sections (`cold=332`, `ratio=3.63x`), **`stateDedup=60,279`**, **`cow=754`**, **`lightCompact=569`**, `fallbacks=0`.

## Running & Recommended JVM Flags (Java 25)
1. Place `gluon-0.4.0+mc26.4.1.jar` in your Fabric or NeoForge 26.4.1 `mods/` folder.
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
| `auto_compat_enabled` | `true` | Auto-disable modules overlapping with other perf mods |
| `adaptive_memory_enabled` | `true` | `MemoryMXBean` Hot/Warm/Cold pressure policy |
| `network_codec_enabled` | `true` | Rust `zlib-rs` Netty packet compression |
| `network_crypto_enabled` | `true` | Rust `AES-NI` Netty `AES-128-CFB8` |
| `cpu_threads` | `0` | `0` = auto (`cores / 4`, clamped `2..4`) |
| `io_threads` | `1` | Dedicated small blocking I/O pool |
| `section_idle_ms` | `10000` | Idle time before Warm LZ4 offload |
| `section_cold_ms` | `30000` | Age before Cold Zstd (dictionary) promotion |
| `section_sweep_interval_ticks` | `60` | Sweep interval in ticks |
| `section_sweep_batch` | `512` | Max sections compressed per sweep |
| `section_min_longs` | `4` | Minimum `long[]` size for offload/dedup |

## Building
```powershell
cargo build --release -p gluon-ffi
python scripts/build_mods.py --version 0.4.0 --mc-version 26.4.1 --native-lib target/release/gluon_ffi.dll --out-dir mod/build/libs
```

Multi-platform CI builds (`windows-x86_64`, `linux-x86_64` with `mimalloc/local_dynamic_tls`, `linux-aarch64`, `macos-aarch64`) are configured in `.github/workflows/ci.yml`.
