package dev.gluon.opt.nativeapi;

import java.io.DataInput;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Zero-JNI Java 25 FFM API ({@code java.lang.foreign}) bindings to {@code gluon_ffi}.
 *
 * Uses generational {@code long} handles (never raw pointers) and expects every Rust
 * entrypoint to guard panics via {@code catch_unwind}.
 */
public final class GluonNative {
    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int STATUS_OK = 0;
    public static final int STATUS_NULL_PTR = -1;
    public static final int STATUS_INVALID_ARG = -2;
    public static final int STATUS_BUFFER_TOO_SMALL = -3;
    public static final int STATUS_INVALID_HANDLE = -4;
    public static final int STATUS_IO_ERROR = -5;
    public static final int STATUS_CORRUPT_DATA = -6;
    public static final int STATUS_INTERNAL_PANIC = -99;
    public static final int TIER_WARM_LZ4 = 0;
    public static final int TIER_COLD_ZSTD = 1;

    public static final int DENSITY_ADD = 0;
    public static final int DENSITY_MUL = 1;
    public static final int DENSITY_CLAMP = 2;
    public static final int DENSITY_ABS = 3;
    public static final int DENSITY_SQUARE = 4;
    public static final int DENSITY_CUBE = 5;
    public static final int DENSITY_SQUEEZE = 6;
    public static final int DENSITY_HALF_NEGATIVE = 7;
    public static final int DENSITY_QUARTER_NEGATIVE = 8;

    private static final StructLayout STATS_LAYOUT = MemoryLayout.structLayout(
            ValueLayout.JAVA_LONG.withName("off_heap_compressed_bytes"),
            ValueLayout.JAVA_LONG.withName("off_heap_raw_bytes"),
            ValueLayout.JAVA_LONG.withName("stored_sections"),
            ValueLayout.JAVA_LONG.withName("io_read_ops"),
            ValueLayout.JAVA_LONG.withName("io_read_nanos"),
            ValueLayout.JAVA_INT.withName("cpu_threads"),
            ValueLayout.JAVA_INT.withName("io_threads"),
            ValueLayout.JAVA_INT.withName("active_ciphers"),
            ValueLayout.JAVA_INT.withName("cold_sections")
    );

    public record StatsSnapshot(
            long offHeapCompressedBytes,
            long offHeapRawBytes,
            long storedSections,
            long ioReadOps,
            long ioReadNanos,
            int cpuThreads,
            int ioThreads,
            int activeCiphers,
            int coldSections
    ) {
        public static final StatsSnapshot EMPTY = new StatsSnapshot(0, 0, 0, 0, 0, 0, 0, 0, 0);

        public double compressionRatio() {
            if (offHeapCompressedBytes <= 0) {
                return 1.0;
            }
            return (double) offHeapRawBytes / (double) offHeapCompressedBytes;
        }

        public double offHeapMb() {
            return offHeapCompressedBytes / (1024.0 * 1024.0);
        }

        public double avgIoMs() {
            if (ioReadOps <= 0) {
                return 0.0;
            }
            return (ioReadNanos / 1_000_000.0) / ioReadOps;
        }
    }

    private static final class Scratch {
        final Arena arena = Arena.ofAuto();
        final MemorySegment outLen = arena.allocate(ValueLayout.JAVA_INT);
        final MemorySegmentDataInput dataInput = new MemorySegmentDataInput();
        MemorySegment inBuf = arena.allocate(ValueLayout.JAVA_BYTE, 16 * 1024);
        MemorySegment outBuf = arena.allocate(ValueLayout.JAVA_BYTE, 64 * 1024);
        MemorySegment pathBuf = arena.allocate(ValueLayout.JAVA_BYTE, 1024);
        MemorySegment batchPtrs = arena.allocate(ValueLayout.ADDRESS, 64);
        MemorySegment batchLens = arena.allocate(ValueLayout.JAVA_INT, 64);
        MemorySegment batchHandles = arena.allocate(ValueLayout.JAVA_LONG, 64);

        MemorySegment ensureIn(int needed) {
            if (inBuf.byteSize() < needed) {
                inBuf = arena.allocate(ValueLayout.JAVA_BYTE, nextPow2(needed));
            }
            return inBuf;
        }

        MemorySegment ensureOut(int needed) {
            if (outBuf.byteSize() < needed) {
                outBuf = arena.allocate(ValueLayout.JAVA_BYTE, nextPow2(needed));
            }
            return outBuf;
        }

        MemorySegment ensurePath(int needed) {
            if (pathBuf.byteSize() < needed) {
                pathBuf = arena.allocate(ValueLayout.JAVA_BYTE, nextPow2(needed));
            }
            return pathBuf;
        }

        void ensureBatchArrays(int count) {
            if (batchPtrs.byteSize() < (long) count * ValueLayout.ADDRESS.byteSize()) {
                int cap = (int) nextPow2(count);
                batchPtrs = arena.allocate(ValueLayout.ADDRESS, cap);
                batchLens = arena.allocate(ValueLayout.JAVA_INT, cap);
                batchHandles = arena.allocate(ValueLayout.JAVA_LONG, cap);
            }
        }

        private static long nextPow2(int n) {
            long v = Math.max(256, n);
            v--;
            v |= v >> 1;
            v |= v >> 2;
            v |= v >> 4;
            v |= v >> 8;
            v |= v >> 16;
            return v + 1;
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private final Linker linker;
    private final SymbolLookup lookup;

    private final MethodHandle abiVersion;
    private final MethodHandle init;
    private final MethodHandle shutdown;
    private final MethodHandle getStats;
    private final MethodHandle sectionStoreBatch;
    private final MethodHandle sectionStoreBatchTiered;
    private final MethodHandle sectionPromoteCold;
    private final MethodHandle sectionPromoteColdAsync;
    private final MethodHandle sectionLoad;
    private final MethodHandle sectionFree;
    private final MethodHandle sectionClearWorld;
    private final MethodHandle mcaReadChunk;
    private final MethodHandle mcaInvalidatePath;
    private final MethodHandle nbtExtractSectionsFlat;
    private final MethodHandle nbtExtractGlfsV2;
    private final MethodHandle zlibCompress;
    private final MethodHandle zlibDecompress;
    private final MethodHandle cipherCreate;
    private final MethodHandle cipherCreateWithIv;
    private final MethodHandle cipherEncryptInplace;
    private final MethodHandle cipherDecryptInplace;
    private final MethodHandle cipherDestroy;
    private final MethodHandle densityBatchOp;

    public GluonNative(Path libraryPath) {
        this.linker = Linker.nativeLinker();
        this.lookup = SymbolLookup.libraryLookup(libraryPath, Arena.global());

        this.abiVersion = downcall("gluon_abi_version",
                FunctionDescriptor.of(ValueLayout.JAVA_INT));
        this.init = downcall("gluon_init",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        this.shutdown = downcall("gluon_shutdown",
                FunctionDescriptor.of(ValueLayout.JAVA_INT));
        this.getStats = downcall("gluon_get_stats",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        this.sectionStoreBatch = downcall("gluon_section_store_batch",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS));
        this.sectionStoreBatchTiered = downcall("gluon_section_store_batch_tiered",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS));
        this.sectionPromoteCold = downcall("gluon_section_promote_cold",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.sectionPromoteColdAsync = lookup.find("gluon_section_promote_cold_async")
                .map(sym -> linker.downcallHandle(sym, FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT)))
                .orElse(null);
        this.sectionLoad = downcall("gluon_section_load",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.sectionFree = downcall("gluon_section_free",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        this.sectionClearWorld = downcall("gluon_section_clear_world",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        this.mcaReadChunk = downcall("gluon_mca_read_chunk",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.mcaInvalidatePath = downcall("gluon_mca_invalidate_path",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT));
        this.nbtExtractSectionsFlat = downcall("gluon_nbt_extract_sections_flat",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.nbtExtractGlfsV2 = downcall("gluon_nbt_extract_glfs_v2",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.zlibCompress = downcall("gluon_zlib_compress",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.zlibDecompress = downcall("gluon_zlib_decompress",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS));
        this.cipherCreate = downcall("gluon_cipher_create",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        this.cipherCreateWithIv = downcall("gluon_cipher_create_with_iv",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT));
        this.cipherEncryptInplace = downcall("gluon_cipher_encrypt_inplace",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        this.cipherDecryptInplace = downcall("gluon_cipher_decrypt_inplace",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        this.cipherDestroy = downcall("gluon_cipher_destroy",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        this.densityBatchOp = downcall("gluon_density_batch_op",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_FLOAT,
                        ValueLayout.JAVA_FLOAT));
    }

    private MethodHandle downcall(String name, FunctionDescriptor desc) {
        MemorySegment sym = lookup.find(name)
                .orElseThrow(() -> new UnsatisfiedLinkError("Missing native symbol: " + name));
        return linker.downcallHandle(sym, desc);
    }

    public int abiVersion() {
        try {
            return (int) abiVersion.invokeExact();
        } catch (Throwable t) {
            throw new RuntimeException("gluon_abi_version failed", t);
        }
    }

    public int init(int cpuThreads, int ioThreads) {
        try {
            return (int) init.invokeExact(cpuThreads, ioThreads);
        } catch (Throwable t) {
            return STATUS_INTERNAL_PANIC;
        }
    }

    public int shutdown() {
        try {
            return (int) shutdown.invokeExact();
        } catch (Throwable t) {
            return STATUS_INTERNAL_PANIC;
        }
    }

    public StatsSnapshot getStats() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(STATS_LAYOUT);
            int rc = (int) getStats.invokeExact(seg);
            if (rc != STATUS_OK) {
                return StatsSnapshot.EMPTY;
            }
            return new StatsSnapshot(
                    seg.get(ValueLayout.JAVA_LONG, 0),
                    seg.get(ValueLayout.JAVA_LONG, 8),
                    seg.get(ValueLayout.JAVA_LONG, 16),
                    seg.get(ValueLayout.JAVA_LONG, 24),
                    seg.get(ValueLayout.JAVA_LONG, 32),
                    seg.get(ValueLayout.JAVA_INT, 40),
                    seg.get(ValueLayout.JAVA_INT, 44),
                    seg.get(ValueLayout.JAVA_INT, 48),
                    seg.get(ValueLayout.JAVA_INT, 52)
            );
        } catch (Throwable t) {
            return StatsSnapshot.EMPTY;
        }
    }

    @FunctionalInterface
    public interface BatchCopier {
        /**
         * Copies section payload {@code index} directly into {@code dst} at {@code offset}.
         *
         * @return number of bytes written, or {@code 0} to skip this entry.
         */
        int copyInto(int index, MemorySegment dst, long offset);
    }

    public long[] storeSectionsBatch(long worldId, byte[][] sections) {
        return storeSectionsBatchTiered(worldId, TIER_WARM_LZ4, sections);
    }

    public long[] storeSectionsBatchDirect(
            long worldId,
            int tier,
            int count,
            int totalBytes,
            BatchCopier copier
    ) {
        long[] handles = new long[count];
        if (count == 0 || totalBytes <= 0) {
            return handles;
        }
        try {
            Scratch sc = SCRATCH.get();
            sc.ensureBatchArrays(count);
            MemorySegment packed = sc.ensureIn(totalBytes);
            long offset = 0;
            for (int i = 0; i < count; i++) {
                int written = copier.copyInto(i, packed, offset);
                if (written <= 0 || offset + written > totalBytes) {
                    sc.batchPtrs.setAtIndex(ValueLayout.ADDRESS, i, MemorySegment.NULL);
                    sc.batchLens.setAtIndex(ValueLayout.JAVA_INT, i, 0);
                } else {
                    sc.batchPtrs.setAtIndex(ValueLayout.ADDRESS, i, packed.asSlice(offset, written));
                    sc.batchLens.setAtIndex(ValueLayout.JAVA_INT, i, written);
                    offset += written;
                }
            }
            if (offset == 0) {
                return handles;
            }
            int rc = (int) sectionStoreBatchTiered.invokeExact(
                    worldId, tier, count, sc.batchPtrs, sc.batchLens, sc.batchHandles);
            if (rc != STATUS_OK) {
                throw new IllegalStateException("gluon_section_store_batch_tiered failed: " + rc);
            }
            MemorySegment.copy(sc.batchHandles, ValueLayout.JAVA_LONG, 0, handles, 0, count);
            return handles;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_section_store_batch_tiered error", t);
        }
    }

    public long[] storeSectionsBatchTiered(long worldId, int tier, byte[][] sections) {
        int n = sections.length;
        long[] handles = new long[n];
        if (n == 0) {
            return handles;
        }
        try {
            long totalBytes = 0;
            for (byte[] s : sections) {
                if (s != null) {
                    totalBytes += s.length;
                }
            }
            if (totalBytes > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Batch payload too large: " + totalBytes);
            }

            Scratch sc = SCRATCH.get();
            sc.ensureBatchArrays(n);
            MemorySegment packed = totalBytes > 0 ? sc.ensureIn((int) totalBytes) : MemorySegment.NULL;
            long offset = 0;
            for (int i = 0; i < n; i++) {
                byte[] s = sections[i];
                if (s == null || s.length == 0) {
                    sc.batchPtrs.setAtIndex(ValueLayout.ADDRESS, i, MemorySegment.NULL);
                    sc.batchLens.setAtIndex(ValueLayout.JAVA_INT, i, 0);
                } else {
                    MemorySegment.copy(s, 0, packed, ValueLayout.JAVA_BYTE, offset, s.length);
                    sc.batchPtrs.setAtIndex(ValueLayout.ADDRESS, i, packed.asSlice(offset, s.length));
                    sc.batchLens.setAtIndex(ValueLayout.JAVA_INT, i, s.length);
                    offset += s.length;
                }
            }

            int rc = (int) sectionStoreBatchTiered.invokeExact(
                    worldId, tier, n, sc.batchPtrs, sc.batchLens, sc.batchHandles);
            if (rc != STATUS_OK) {
                throw new IllegalStateException("gluon_section_store_batch_tiered failed: " + rc);
            }
            MemorySegment.copy(sc.batchHandles, ValueLayout.JAVA_LONG, 0, handles, 0, n);
            return handles;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_section_store_batch_tiered error", t);
        }
    }

    public int promoteColdSections(long worldId, long minAgeMs, int maxBatch) {
        if (maxBatch <= 0) {
            return 0;
        }
        try {
            Scratch s = SCRATCH.get();
            int rc = (int) sectionPromoteCold.invokeExact(worldId, minAgeMs, maxBatch, s.outLen);
            if (rc != STATUS_OK) {
                return 0;
            }
            return s.outLen.get(ValueLayout.JAVA_INT, 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    public void promoteColdSectionsAsync(long worldId, long minAgeMs, int maxBatch) {
        if (maxBatch <= 0) {
            return;
        }
        if (sectionPromoteColdAsync == null) {
            promoteColdSections(worldId, minAgeMs, maxBatch);
            return;
        }
        try {
            int ignored = (int) sectionPromoteColdAsync.invokeExact(worldId, minAgeMs, maxBatch);
        } catch (Throwable ignored) {
            // Non-fatal: background promotion is best-effort.
        }
    }

    public Optional<byte[]> loadSection(long handle) {
        try {
            Scratch s = SCRATCH.get();
            MemorySegment buf = s.outBuf;
            int cap = (int) Math.min(buf.byteSize(), Integer.MAX_VALUE);
            for (int attempt = 0; attempt < 2; attempt++) {
                int rc = (int) sectionLoad.invokeExact(handle, buf, cap, s.outLen);
                if (rc == STATUS_OK) {
                    int len = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    byte[] result = new byte[len];
                    MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, result, 0, len);
                    return Optional.of(result);
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        return Optional.empty();
                    }
                    buf = s.ensureOut(cap);
                    continue;
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    public int freeSection(long handle) {
        try {
            return (int) sectionFree.invokeExact(handle);
        } catch (Throwable t) {
            return STATUS_INTERNAL_PANIC;
        }
    }

    public int clearWorld(long worldId) {
        try {
            return (int) sectionClearWorld.invokeExact(worldId);
        } catch (Throwable t) {
            return STATUS_INTERNAL_PANIC;
        }
    }

    /**
     * Reads a chunk payload from an {@code .mca} file.
     *
     * @throws IllegalStateException when the native call fails (so callers can fall back to Java).
     * @return {@code Optional.empty()} strictly when the chunk slot is empty or missing on disk.
     */
    @FunctionalInterface
    public interface DataInputReader<T> {
        T read(DataInput in) throws Exception;
    }

    /**
     * Reads and decompresses a chunk directly into the thread-local off-heap scratch
     * buffer and passes a zero-copy {@link MemorySegmentDataInput} to {@code reader}
     * (zero intermediate {@code byte[]} or {@code DataInputStream} allocation).
     */
    public <T> Optional<T> readMcaChunkZeroCopy(
            byte[] pathBytes,
            int localX,
            int localZ,
            DataInputReader<T> reader
    ) {
        try {
            Scratch s = SCRATCH.get();
            MemorySegment pathSeg = s.ensurePath(pathBytes.length);
            MemorySegment.copy(pathBytes, 0, pathSeg, ValueLayout.JAVA_BYTE, 0, pathBytes.length);
            MemorySegment buf = s.outBuf;
            int cap = (int) Math.min(buf.byteSize(), Integer.MAX_VALUE);
            for (int attempt = 0; attempt < 2; attempt++) {
                int rc = (int) mcaReadChunk.invokeExact(pathSeg, pathBytes.length, localX, localZ, buf, cap, s.outLen);
                if (rc == STATUS_OK) {
                    int len = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (len == 0) {
                        return Optional.empty();
                    }
                    s.dataInput.reset(buf, len);
                    return Optional.ofNullable(reader.read(s.dataInput));
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        throw new IllegalStateException("Invalid required buffer size: " + cap);
                    }
                    buf = s.ensureOut(cap);
                    continue;
                }
                throw new IllegalStateException("gluon_mca_read_chunk failed with status: " + rc);
            }
            throw new IllegalStateException("gluon_mca_read_chunk buffer resize exhausted");
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_mca_read_chunk zero-copy error", t);
        }
    }

    public Optional<byte[]> readMcaChunk(Path mcaPath, int localX, int localZ) {
        byte[] pathBytes = mcaPath.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8);
        return readMcaChunkUtf8(pathBytes, localX, localZ);
    }

    public Optional<byte[]> readMcaChunkUtf8(byte[] pathBytes, int localX, int localZ) {
        try {
            Scratch s = SCRATCH.get();
            MemorySegment pathSeg = s.ensurePath(pathBytes.length);
            MemorySegment.copy(pathBytes, 0, pathSeg, ValueLayout.JAVA_BYTE, 0, pathBytes.length);
            MemorySegment buf = s.outBuf;
            int cap = (int) Math.min(buf.byteSize(), Integer.MAX_VALUE);
            for (int attempt = 0; attempt < 2; attempt++) {
                int rc = (int) mcaReadChunk.invokeExact(pathSeg, pathBytes.length, localX, localZ, buf, cap, s.outLen);
                if (rc == STATUS_OK) {
                    int len = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (len == 0) {
                        return Optional.empty();
                    }
                    byte[] result = new byte[len];
                    MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, result, 0, len);
                    return Optional.of(result);
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        throw new IllegalStateException("Invalid required buffer size: " + cap);
                    }
                    buf = s.ensureOut(cap);
                    continue;
                }
                throw new IllegalStateException("gluon_mca_read_chunk failed with status: " + rc);
            }
            throw new IllegalStateException("gluon_mca_read_chunk buffer resize exhausted");
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_mca_read_chunk error", t);
        }
    }

    public void invalidateMcaPath(Path mcaPath) {
        if (mcaPath == null) {
            return;
        }
        invalidateMcaPathUtf8(mcaPath.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
    }

    public void invalidateMcaPathUtf8(byte[] pathBytes) {
        if (pathBytes == null || pathBytes.length == 0) {
            return;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment pathSeg = s.ensurePath(pathBytes.length);
            MemorySegment.copy(pathBytes, 0, pathSeg, ValueLayout.JAVA_BYTE, 0, pathBytes.length);
            int unused = (int) mcaInvalidatePath.invokeExact(pathSeg, pathBytes.length);
        } catch (Throwable ignored) {
            // Non-fatal cache invalidation failure.
        }
    }

    public Optional<byte[]> extractVanillaSectionsFlat(byte[] nbtBytes) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocateFrom(ValueLayout.JAVA_BYTE, nbtBytes);
            MemorySegment outLen = arena.allocate(ValueLayout.JAVA_INT);
            int cap = Math.max(256, nbtBytes.length);
            for (int attempt = 0; attempt < 2; attempt++) {
                MemorySegment buf = arena.allocate(ValueLayout.JAVA_BYTE, cap);
                int rc = (int) nbtExtractSectionsFlat.invokeExact(src, nbtBytes.length, buf, cap, outLen);
                if (rc == STATUS_OK) {
                    int len = outLen.get(ValueLayout.JAVA_INT, 0);
                    return Optional.of(buf.asSlice(0, len).toArray(ValueLayout.JAVA_BYTE));
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        return Optional.empty();
                    }
                    continue;
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    public Optional<byte[]> extractGlfsV2(byte[] nbtBytes) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocateFrom(ValueLayout.JAVA_BYTE, nbtBytes);
            MemorySegment outLen = arena.allocate(ValueLayout.JAVA_INT);
            int cap = Math.max(256, nbtBytes.length);
            for (int attempt = 0; attempt < 2; attempt++) {
                MemorySegment buf = arena.allocate(ValueLayout.JAVA_BYTE, cap);
                int rc = (int) nbtExtractGlfsV2.invokeExact(src, nbtBytes.length, buf, cap, outLen);
                if (rc == STATUS_OK) {
                    int len = outLen.get(ValueLayout.JAVA_INT, 0);
                    return Optional.of(buf.asSlice(0, len).toArray(ValueLayout.JAVA_BYTE));
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        return Optional.empty();
                    }
                    continue;
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    public Optional<byte[]> zlibCompress(byte[] input, int level) {
        return zlibCompress(input, input.length, level);
    }

    public Optional<byte[]> zlibCompress(byte[] input, int inputLen, int level) {
        try {
            Scratch s = SCRATCH.get();
            MemorySegment src = MemorySegment.NULL;
            if (inputLen > 0) {
                src = s.ensureIn(inputLen);
                MemorySegment.copy(input, 0, src, ValueLayout.JAVA_BYTE, 0, inputLen);
            }
            MemorySegment buf = s.ensureOut(Math.max(64, inputLen + 64));
            int cap = (int) Math.min(buf.byteSize(), Integer.MAX_VALUE);
            for (int attempt = 0; attempt < 2; attempt++) {
                int rc = (int) zlibCompress.invokeExact(src, inputLen, level, buf, cap, s.outLen);
                if (rc == STATUS_OK) {
                    int len = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    byte[] result = new byte[len];
                    MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, result, 0, len);
                    return Optional.of(result);
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        return Optional.empty();
                    }
                    buf = s.ensureOut(cap);
                    continue;
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    public Optional<byte[]> zlibDecompress(byte[] compressed, int maxOutput) {
        try {
            Scratch s = SCRATCH.get();
            MemorySegment src = MemorySegment.NULL;
            if (compressed.length > 0) {
                src = s.ensureIn(compressed.length);
                MemorySegment.copy(compressed, 0, src, ValueLayout.JAVA_BYTE, 0, compressed.length);
            }
            MemorySegment buf = s.ensureOut(Math.max(256, compressed.length * 4));
            int cap = (int) Math.min(buf.byteSize(), Integer.MAX_VALUE);
            for (int attempt = 0; attempt < 2; attempt++) {
                int rc = (int) zlibDecompress.invokeExact(src, compressed.length, maxOutput, buf, cap, s.outLen);
                if (rc == STATUS_OK) {
                    int len = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    byte[] result = new byte[len];
                    MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, result, 0, len);
                    return Optional.of(result);
                }
                if (rc == STATUS_BUFFER_TOO_SMALL) {
                    cap = s.outLen.get(ValueLayout.JAVA_INT, 0);
                    if (cap <= 0) {
                        return Optional.empty();
                    }
                    buf = s.ensureOut(cap);
                    continue;
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    public long createCipher(byte[] key16) {
        if (key16 == null || key16.length != 16) {
            return 0L;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment seg = s.ensureIn(16);
            MemorySegment.copy(key16, 0, seg, ValueLayout.JAVA_BYTE, 0, 16);
            return (long) cipherCreate.invokeExact(seg, 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public long createCipherWithIv(byte[] key16, byte[] iv16) {
        if (key16 == null || key16.length != 16 || iv16 == null || iv16.length != 16) {
            return 0L;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment seg = s.ensureIn(32);
            MemorySegment.copy(key16, 0, seg, ValueLayout.JAVA_BYTE, 0, 16);
            MemorySegment.copy(iv16, 0, seg, ValueLayout.JAVA_BYTE, 16, 16);
            return (long) cipherCreateWithIv.invokeExact(seg, 16, seg.asSlice(16, 16), 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public byte[] encrypt(long handle, byte[] data) {
        if (data.length == 0) {
            return data;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment seg = s.ensureIn(data.length);
            MemorySegment.copy(data, 0, seg, ValueLayout.JAVA_BYTE, 0, data.length);
            int rc = (int) cipherEncryptInplace.invokeExact(handle, seg, data.length);
            if (rc != STATUS_OK) {
                throw new IllegalStateException("gluon_cipher_encrypt_inplace failed: " + rc);
            }
            byte[] out = new byte[data.length];
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, out, 0, data.length);
            return out;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_cipher_encrypt_inplace error", t);
        }
    }

    public byte[] decrypt(long handle, byte[] data) {
        if (data.length == 0) {
            return data;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment seg = s.ensureIn(data.length);
            MemorySegment.copy(data, 0, seg, ValueLayout.JAVA_BYTE, 0, data.length);
            int rc = (int) cipherDecryptInplace.invokeExact(handle, seg, data.length);
            if (rc != STATUS_OK) {
                throw new IllegalStateException("gluon_cipher_decrypt_inplace failed: " + rc);
            }
            byte[] out = new byte[data.length];
            MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, out, 0, data.length);
            return out;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("gluon_cipher_decrypt_inplace error", t);
        }
    }

    public int destroyCipher(long handle) {
        try {
            return (int) cipherDestroy.invokeExact(handle);
        } catch (Throwable t) {
            return STATUS_INTERNAL_PANIC;
        }
    }

    /**
     * Zero-copy in-place AES-128-CFB8 encryption over a direct {@link ByteBuffer}'s
     * remaining range ({@code [position, limit)}).
     */
    public boolean encryptDirectInPlace(long handle, ByteBuffer directBuf) {
        if (directBuf == null || !directBuf.isDirect() || directBuf.isReadOnly()) {
            return false;
        }
        int len = directBuf.remaining();
        if (len == 0) {
            return true;
        }
        try {
            MemorySegment seg = MemorySegment.ofBuffer(directBuf);
            int rc = (int) cipherEncryptInplace.invokeExact(handle, seg, len);
            return rc == STATUS_OK;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Zero-copy in-place AES-128-CFB8 decryption over a direct {@link ByteBuffer}'s
     * remaining range ({@code [position, limit)}).
     */
    public boolean decryptDirectInPlace(long handle, ByteBuffer directBuf) {
        if (directBuf == null || !directBuf.isDirect() || directBuf.isReadOnly()) {
            return false;
        }
        int len = directBuf.remaining();
        if (len == 0) {
            return true;
        }
        try {
            MemorySegment seg = MemorySegment.ofBuffer(directBuf);
            int rc = (int) cipherDecryptInplace.invokeExact(handle, seg, len);
            return rc == STATUS_OK;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Zero-copy {@code zlib-rs} compression between two direct {@link ByteBuffer}s.
     *
     * @return number of bytes written to {@code outDirect}, or {@code -1} on error / buffer too small.
     */
    public int zlibCompressDirect(ByteBuffer inDirect, ByteBuffer outDirect, int level) {
        if (inDirect == null || outDirect == null || !inDirect.isDirect() || !outDirect.isDirect() || outDirect.isReadOnly()) {
            return -1;
        }
        int inLen = inDirect.remaining();
        int outCap = outDirect.remaining();
        if (outCap <= 0) {
            return -1;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment src = inLen == 0 ? MemorySegment.NULL : MemorySegment.ofBuffer(inDirect);
            MemorySegment dst = MemorySegment.ofBuffer(outDirect);
            int rc = (int) zlibCompress.invokeExact(src, inLen, level, dst, outCap, s.outLen);
            if (rc != STATUS_OK) {
                return -1;
            }
            return s.outLen.get(ValueLayout.JAVA_INT, 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Evaluates an auto-vectorized Rust SIMD {@code f32} batch operation in place over {@code dst}.
     */
    public boolean densityBatchOp(int op, float[] dst, float[] rhs, float p0, float p1) {
        if (dst == null || dst.length == 0) {
            return true;
        }
        if (rhs != null && rhs.length != dst.length) {
            return false;
        }
        try {
            int n = dst.length;
            int bytes = n * 4;
            Scratch s = SCRATCH.get();
            MemorySegment dstSeg = s.ensureOut(bytes);
            MemorySegment.copy(dst, 0, dstSeg, ValueLayout.JAVA_FLOAT, 0, n);
            MemorySegment rhsSeg = MemorySegment.NULL;
            if (rhs != null) {
                rhsSeg = s.ensureIn(bytes);
                MemorySegment.copy(rhs, 0, rhsSeg, ValueLayout.JAVA_FLOAT, 0, n);
            }
            int rc = (int) densityBatchOp.invokeExact(op, n, dstSeg, rhsSeg, p0, p1);
            if (rc != STATUS_OK) {
                return false;
            }
            MemorySegment.copy(dstSeg, ValueLayout.JAVA_FLOAT, 0, dst, 0, n);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Range variant of {@link #densityBatchOp} over subranges of {@code dst}/{@code rhs}
     * (DensityBuffer views share one backing array with offset 0 and {@code size} elements).
     * Heap segments cannot be passed to a downcall directly, so only the subrange is
     * copied through the thread-local scratch buffers.
     */
    public boolean densityBatchOpRange(int op, float[] dst, int dstOff, int len, float[] rhs, int rhsOff, float p0, float p1) {
        if (dst == null || len <= 0) {
            return len == 0;
        }
        if (dstOff < 0 || len > dst.length - dstOff) {
            return false;
        }
        if (rhs != null && (rhsOff < 0 || len > rhs.length - rhsOff)) {
            return false;
        }
        try {
            int bytes = len * 4;
            Scratch s = SCRATCH.get();
            MemorySegment dstSeg = s.ensureOut(bytes);
            MemorySegment.copy(dst, dstOff, dstSeg, ValueLayout.JAVA_FLOAT, 0, len);
            MemorySegment rhsSeg = MemorySegment.NULL;
            if (rhs != null) {
                rhsSeg = s.ensureIn(bytes);
                MemorySegment.copy(rhs, rhsOff, rhsSeg, ValueLayout.JAVA_FLOAT, 0, len);
            }
            int rc = (int) densityBatchOp.invokeExact(op, len, dstSeg, rhsSeg, p0, p1);
            if (rc != STATUS_OK) {
                return false;
            }
            MemorySegment.copy(dstSeg, ValueLayout.JAVA_FLOAT, 0, dst, dstOff, len);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Zero-copy {@code zlib-rs} decompression between two direct {@link ByteBuffer}s.
     *
     * @return number of bytes written to {@code outDirect}, or {@code -1} on error / buffer too small.
     */
    public int zlibDecompressDirect(ByteBuffer inDirect, ByteBuffer outDirect, int maxOutput) {
        if (inDirect == null || outDirect == null || !inDirect.isDirect() || !outDirect.isDirect() || outDirect.isReadOnly()) {
            return -1;
        }
        int inLen = inDirect.remaining();
        int outCap = outDirect.remaining();
        if (outCap <= 0) {
            return -1;
        }
        try {
            Scratch s = SCRATCH.get();
            MemorySegment src = inLen == 0 ? MemorySegment.NULL : MemorySegment.ofBuffer(inDirect);
            MemorySegment dst = MemorySegment.ofBuffer(outDirect);
            int rc = (int) zlibDecompress.invokeExact(src, inLen, maxOutput, dst, outCap, s.outLen);
            if (rc != STATUS_OK) {
                return -1;
            }
            return s.outLen.get(ValueLayout.JAVA_INT, 0);
        } catch (Throwable t) {
            return -1;
        }
    }
}
