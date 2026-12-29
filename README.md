# Gluon

Cross-loader (**Fabric + NeoForge**) optimization mod for **Minecraft: Java Edition 26.4.1+** powered by a safe **Rust `cdylib`** core via the **Java 25 FFM API (`java.lang.foreign`)**.

## What is included (MVP Step 1.2)
- **`RegionFileStorageMixin`**: routes chunk reads through Rust `.mca` / `.mcc` (`zlib-rs`, `LZ4`, `gzip`, uncompressed) with bounded 8 KiB header caching, and invalidates the cache on writes. Silent fallback to vanilla on any error.
- **`PalettedContainerMixin` + `GluonSectionSweeper`**: weak-reference sweeper periodically offloads idle `SimpleBitStorage` arrays into Rust's off-heap LZ4 `SectionStore` and transparently decompresses them on access.
- **`CompressionDecoderMixin` / `CompressionEncoderMixin`**: optional Rust `zlib-rs` Netty packet compression (off by default via `network_codec_enabled=false`).
- **`/gluonstats`**: shows active mode (native vs. Java fallback), off-heap MB, compression ratio, I/O ops & avg ms, CPU/IO threads, active ciphers, and fallback counters.

## Running
1. Copy `mod/build/libs/gluon-0.1.0+mc26.4.1.jar` into your Fabric or NeoForge 26.4.1 `mods/` folder.
2. Add JVM flag (Java 25):
   ```
   --enable-native-access=ALL-UNNAMED
   ```
   Without this flag (or on an unsupported OS), Gluon silently falls back to pure Java.
3. Optional config is generated at `config/gluon.properties` (per-module kill-switches):
   - `enabled=true`
   - `anvil_io_enabled=true`
   - `section_offheap_enabled=true`
   - `network_codec_enabled=false`
   - `network_crypto_enabled=false`
   - `cpu_threads=0` (`0` = auto)
   - `io_threads=2`

## Building
```powershell
cargo build --release -p gluon-ffi
python scripts/build_mods.py --version 0.1.0 --mc-version 26.4.1 --native-lib target/release/gluon_ffi.dll --out-dir mod/build/libs
```
