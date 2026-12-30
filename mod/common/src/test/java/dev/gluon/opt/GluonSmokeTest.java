package dev.gluon.opt;

import dev.gluon.opt.compat.GluonCompatDetector;
import dev.gluon.opt.config.GluonConfig;
import dev.gluon.opt.io.GluonZlibOutputStream;
import dev.gluon.opt.nativeapi.GluonNative;
import dev.gluon.opt.nativeapi.MemorySegmentDataInput;
import dev.gluon.opt.section.GluonBitStorageDedup;
import dev.gluon.opt.section.GluonClientDedup;
import dev.gluon.opt.section.GluonLightDedup;
import dev.gluon.opt.section.GluonNbtStringDedup;
import dev.gluon.opt.section.GluonSectionSweeper;
import dev.gluon.opt.section.GluonStateCacheDedup;
import dev.gluon.opt.section.GluonStringDedup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.zip.Deflater;
import java.util.zip.InflaterInputStream;

/**
 * End-to-end Java 25 FFM smoke test for {@code gluon_ffi}.
 */
public final class GluonSmokeTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: GluonSmokeTest <path-to-gluon_ffi.dll/.so/.dylib>");
        }
        Path libPath = Path.of(args[0]).toAbsolutePath();

        // 1. Mod compatibility auto-detection unit checks.
        testCompatDetector();

        // 1b. Copy-on-Write BitStorage, Light, BlockState cache, Identifier & client model dedup checks.
        testBitStorageCowDedup();
        testLightCowDedup();
        testStateCacheDedup();
        testStringAndClientDedup();

        // 1c. Client-side off-heap guard + GLFS stats reason counters.
        testClientSideGuardAndGlfsStats();

        // 2. Silent Java fallback when native library is missing.
        Path emptyDir = Files.createTempDirectory("gluon-fallback-test");
        System.setProperty("gluon.native.path", emptyDir.resolve("nonexistent.dll").toString());
        GluonRuntime runtime = GluonRuntime.get();
        runtime.init(emptyDir);
        if (runtime.isNativeActive()) {
            throw new AssertionError("Expected Java fallback when native library is missing");
        }
        if (runtime.stats().totalFallbacks() < 1) {
            throw new AssertionError("Expected fallback counter >= 1");
        }
        System.out.println("[ok] silent fallback: " + runtime.statsReport());

        // 2. Load real native library via FFM and verify ABI + init.
        System.setProperty("gluon.native.path", libPath.toString());
        GluonNative api = new GluonNative(libPath);
        int abi = api.abiVersion();
        if (abi != GluonNative.EXPECTED_ABI_VERSION) {
            throw new AssertionError("ABI mismatch: " + abi);
        }
        if (api.init(2, 2) != GluonNative.STATUS_OK) {
            throw new AssertionError("gluon_init failed");
        }

        try {
            // 3. Batch section store/load/ratio/clear_world + stale handle rejection.
            byte[] secA = new byte[4096];
            Arrays.fill(secA, (byte) 0x42);
            byte[] secB = new byte[4096];
            for (int i = 0; i < secB.length; i++) {
                secB[i] = (byte) (i % 7);
            }
            long[] handles = api.storeSectionsBatch(10L, new byte[][]{secA, secB});
            if (handles.length != 2 || handles[0] == 0 || handles[1] == 0) {
                throw new AssertionError("Invalid handles returned");
            }
            byte[] loadedA = api.loadSection(handles[0]).orElseThrow();
            byte[] loadedB = api.loadSection(handles[1]).orElseThrow();
            if (!Arrays.equals(secA, loadedA) || !Arrays.equals(secB, loadedB)) {
                throw new AssertionError("Section roundtrip mismatch");
            }
            GluonNative.StatsSnapshot snap = api.getStats();
            if (snap.storedSections() != 2 || snap.compressionRatio() <= 1.0) {
                throw new AssertionError("Unexpected section stats: " + snap);
            }
            if (api.clearWorld(10L) != GluonNative.STATUS_OK) {
                throw new AssertionError("clearWorld failed");
            }
            if (api.loadSection(handles[0]).isPresent()) {
                throw new AssertionError("Stale handle should have been rejected after clearWorld");
            }
            System.out.println("[ok] section store batch + ratio=" + String.format("%.2fx", snap.compressionRatio()) + " + stale handle guard");

            // 4. .mca read + flat NBT section extraction.
            byte[] sampleNbt = buildMinimalChunkNbt();
            Path tempMca = emptyDir.resolve("r.0.0.mca");
            writeMinimalMca(tempMca, 0, sampleNbt);
            byte[] readChunk = api.readMcaChunk(tempMca, 0, 0).orElseThrow();
            if (!Arrays.equals(sampleNbt, readChunk)) {
                throw new AssertionError(".mca chunk payload mismatch");
            }
            Optional<byte[]> flatOpt = api.extractVanillaSectionsFlat(readChunk);
            byte[] flat = flatOpt.orElseThrow();
            if (flat.length < 6 || flat[0] != 'G' || flat[1] != 'L' || flat[2] != 'F' || flat[3] != 'S') {
                throw new AssertionError("Missing GLFS magic header in flat sections buffer");
            }
            System.out.println("[ok] .mca read + GLFS flat NBT extraction (" + flat.length + " bytes)");

            // 5. zlib-rs compress/decompress roundtrip.
            byte[] payload = "Gluon zlib-rs roundtrip payload! ".repeat(32).getBytes(StandardCharsets.UTF_8);
            byte[] compressed = api.zlibCompress(payload, 4).orElseThrow();
            byte[] restored = api.zlibDecompress(compressed, payload.length).orElseThrow();
            if (!Arrays.equals(payload, restored) || compressed.length >= payload.length) {
                throw new AssertionError("zlib-rs roundtrip failed");
            }
            System.out.println("[ok] zlib-rs roundtrip (" + payload.length + " -> " + compressed.length + " bytes)");

            // 6. AES-128-CFB8 encrypt/decrypt roundtrip.
            byte[] key = new byte[16];
            Arrays.fill(key, (byte) 0x5A);
            long cEnc = api.createCipher(key);
            long cDec = api.createCipher(key);
            if (cEnc == 0 || cDec == 0) {
                throw new AssertionError("Failed to create cipher handles");
            }
            byte[] cipherText = api.encrypt(cEnc, payload);
            if (Arrays.equals(cipherText, payload)) {
                throw new AssertionError("Encryption did not alter payload");
            }
            byte[] plainText = api.decrypt(cDec, cipherText);
            if (!Arrays.equals(plainText, payload)) {
                throw new AssertionError("AES-128-CFB8 decrypt mismatch");
            }
            api.destroyCipher(cEnc);
            api.destroyCipher(cDec);
            System.out.println("[ok] AES-128-CFB8 roundtrip + destroy");

            // 7. Sweeper batch offload + concurrent-access race guard.
            testSweeperRaceGuard(api);

            // 8. Zstd cold tier + in-place promotion + StatsSnapshot.coldSections.
            testZstdColdTierAndPromotion(api);

            // 9. Zero-copy direct ByteBuffer AES-128-CFB8 & zlib-rs roundtrips.
            testZeroCopyDirectBuffers(api, key, payload);

            // 10. Off-heap content-addressed deduplication check.
            testDeduplication(api);

            // 11. Zero-copy MemorySegmentDataInput roundtrip + readMcaChunkZeroCopy.
            testMemorySegmentDataInput(api, tempMca, sampleNbt);

            // 12. GluonZlibOutputStream (auto-save zlib-rs) + SIMD density batch ops.
            testZlibOutputStreamAndDensitySimd(api, payload);

            GluonNative.StatsSnapshot finalSnap = api.getStats();
            System.out.println("[ok] stats snapshot: " + finalSnap);
        } finally {
            api.shutdown();
            Files.deleteIfExists(emptyDir.resolve("r.0.0.mca"));
            Files.deleteIfExists(emptyDir.resolve("config").resolve("gluon.properties"));
            Files.deleteIfExists(emptyDir.resolve("config"));
            Files.deleteIfExists(emptyDir);
        }
    }

    private static void testZstdColdTierAndPromotion(GluonNative api) {
        byte[] pattern = new byte[8192];
        for (int i = 0; i < pattern.length; i++) {
            pattern[i] = (byte) ((i * 13) % 19);
        }
        long[] coldHandles = api.storeSectionsBatchTiered(77L, GluonNative.TIER_COLD_ZSTD, new byte[][]{pattern});
        if (coldHandles[0] == 0L || api.getStats().coldSections() != 1) {
            throw new AssertionError("Expected 1 cold Zstd section after tiered store");
        }
        byte[] loadedCold = api.loadSection(coldHandles[0]).orElseThrow();
        if (!Arrays.equals(pattern, loadedCold)) {
            throw new AssertionError("Zstd cold roundtrip mismatch");
        }
        long zstdBytes = api.getStats().offHeapCompressedBytes();

        long[] warmHandles = api.storeSectionsBatch(78L, new byte[][]{pattern});
        long beforeBytes = api.getStats().offHeapCompressedBytes();
        int promoted = api.promoteColdSections(78L, 0L, 16);
        api.promoteColdSectionsAsync(78L, 0L, 16);
        long afterBytes = api.getStats().offHeapCompressedBytes();
        if (promoted != 1 || api.getStats().coldSections() != 2 || afterBytes >= beforeBytes) {
            throw new AssertionError("Expected promoteColdSections to shrink bytes (before=" + beforeBytes + ", after=" + afterBytes + ", promoted=" + promoted + ")");
        }
        byte[] loadedPromoted = api.loadSection(warmHandles[0]).orElseThrow();
        if (!Arrays.equals(pattern, loadedPromoted)) {
            throw new AssertionError("Promoted Zstd handle roundtrip mismatch");
        }
        api.clearWorld(77L);
        api.clearWorld(78L);
        if (api.getStats().coldSections() != 0) {
            throw new AssertionError("Expected coldSections=0 after clearWorld");
        }
        System.out.println("[ok] Zstd cold tier + promotion (" + (beforeBytes - zstdBytes) + " -> " + (afterBytes - zstdBytes) + " bytes)");
    }

    private static void testZeroCopyDirectBuffers(GluonNative api, byte[] key, byte[] payload) {
        ByteBuffer inDirect = ByteBuffer.allocateDirect(payload.length);
        ByteBuffer compDirect = ByteBuffer.allocateDirect(payload.length + 64);
        ByteBuffer outDirect = ByteBuffer.allocateDirect(payload.length);
        inDirect.put(payload).flip();

        int compLen = api.zlibCompressDirect(inDirect, compDirect, 4);
        if (compLen <= 0 || compLen >= payload.length) {
            throw new AssertionError("zlibCompressDirect failed: " + compLen);
        }
        compDirect.position(0).limit(compLen);
        int decLen = api.zlibDecompressDirect(compDirect, outDirect, payload.length);
        if (decLen != payload.length) {
            throw new AssertionError("zlibDecompressDirect length mismatch: " + decLen);
        }
        byte[] restored = new byte[payload.length];
        outDirect.position(0).limit(payload.length);
        outDirect.get(restored);
        if (!Arrays.equals(payload, restored)) {
            throw new AssertionError("zlib direct roundtrip mismatch");
        }

        long cEnc = api.createCipher(key);
        long cDec = api.createCipher(key);
        outDirect.position(0).limit(payload.length);
        if (!api.encryptDirectInPlace(cEnc, outDirect)) {
            throw new AssertionError("encryptDirectInPlace failed");
        }
        outDirect.position(0).limit(payload.length);
        if (!api.decryptDirectInPlace(cDec, outDirect)) {
            throw new AssertionError("decryptDirectInPlace failed");
        }
        byte[] aesOut = new byte[payload.length];
        outDirect.position(0).limit(payload.length);
        outDirect.get(aesOut);
        api.destroyCipher(cEnc);
        api.destroyCipher(cDec);
        if (!Arrays.equals(payload, aesOut)) {
            throw new AssertionError("Direct AES-128-CFB8 roundtrip mismatch");
        }
        System.out.println("[ok] zero-copy direct ByteBuffer zlib-rs (" + payload.length + " -> " + compLen + ") + AES-128-CFB8");
    }

    private static void testBitStorageCowDedup() {
        GluonBitStorageDedup.clear();
        long[] a = {1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L};
        long[] b = a.clone();
        long[] c = {1L, 2L, 3L, 4L, 5L, 6L, 7L, 99L};
        long[] ra = GluonBitStorageDedup.intern(a);
        long[] rb = GluonBitStorageDedup.intern(b);
        long[] rc = GluonBitStorageDedup.intern(c);
        if (ra != a || rb != a || rc == a || GluonBitStorageDedup.dedupHits() != 1) {
            throw new AssertionError("CoW BitStorage dedup check failed (hits=" + GluonBitStorageDedup.dedupHits() + ")");
        }
        GluonBitStorageDedup.clear();
        if (GluonBitStorageDedup.dedupHits() != 0) {
            throw new AssertionError("Expected GluonBitStorageDedup.clear() to reset hits");
        }
        System.out.println("[ok] CoW BitStorage deduplication");
    }

    private static void testLightCowDedup() {
        GluonLightDedup.clear();
        byte[] a = new byte[2048];
        for (int i = 0; i < a.length; i++) {
            a[i] = (byte) (i & 0xFF);
        }
        byte[] b = a.clone();
        byte[] c = a.clone();
        c[100] ^= 0x0F;
        byte[] ra = GluonLightDedup.intern(a);
        byte[] rb = GluonLightDedup.intern(b);
        byte[] rc = GluonLightDedup.intern(c);
        if (ra != a || rb != a || rc == a || GluonLightDedup.dedupHits() != 1) {
            throw new AssertionError("CoW Light dedup check failed (hits=" + GluonLightDedup.dedupHits() + ")");
        }
        GluonLightDedup.recordHomogenousCompacted();
        if (GluonLightDedup.homogenousCompacted() != 1) {
            throw new AssertionError("Expected homogenousCompacted == 1");
        }
        GluonLightDedup.clear();
        if (GluonLightDedup.dedupHits() != 0 || GluonLightDedup.homogenousCompacted() != 0) {
            throw new AssertionError("Expected GluonLightDedup.clear() to reset counters");
        }
        System.out.println("[ok] CoW Light deduplication + homogenous counter");
    }

    private static void testStateCacheDedup() {
        GluonStateCacheDedup.clear();
        Object c1 = new Object();
        Object c2 = new Object();
        Object c3 = new Object();
        Object r1 = GluonStateCacheDedup.internCache("k1", c1);
        Object r2 = GluonStateCacheDedup.internCache("k1", c2);
        Object r3 = GluonStateCacheDedup.internCache("k2", c3);
        if (r1 != c1 || r2 != c1 || r3 != c3 || GluonStateCacheDedup.cacheHits() != 1) {
            throw new AssertionError("State cache dedup check failed (hits=" + GluonStateCacheDedup.cacheHits() + ")");
        }
        String[] f1 = {"a"};
        String[] f2 = {"a"};
        if (GluonStateCacheDedup.internFaces("f1", f1) != f1
                || GluonStateCacheDedup.internFaces("f1", f2) != f1
                || GluonStateCacheDedup.facesHits() != 1
                || GluonStateCacheDedup.totalHits() != 2) {
            throw new AssertionError("Faces dedup check failed");
        }
        GluonStateCacheDedup.clear();
        System.out.println("[ok] State cache & occlusion faces deduplication");
    }

    private static void testStringAndClientDedup() {
        GluonStringDedup.clear();
        String ns1 = new String("minecraft");
        String ns2 = new String("minecraft");
        String p1 = new String("stone_bricks");
        String p2 = new String("stone_bricks");
        if (GluonStringDedup.internNamespace(ns1) != ns1
                || GluonStringDedup.internNamespace(ns2) != ns1
                || GluonStringDedup.internPath(p1) != p1
                || GluonStringDedup.internPath(p2) != p1
                || GluonStringDedup.hits() != 2) {
            throw new AssertionError("GluonStringDedup check failed (hits=" + GluonStringDedup.hits() + ")");
        }
        GluonStringDedup.clear();

        GluonClientDedup.clear();
        Object v1 = new Object();
        Object v2 = new Object();
        Object v3 = new Object();
        int one = Float.floatToIntBits(1.0f);
        int zero = Float.floatToIntBits(0.0f);
        if (GluonClientDedup.internVec3(one, zero, zero, v1) != v1
                || GluonClientDedup.internVec3(one, zero, zero, v2) != v1
                || GluonClientDedup.internVec3(zero, one, zero, v3) != v3
                || GluonClientDedup.vec3Hits() != 1) {
            throw new AssertionError("GluonClientDedup vec3 check failed");
        }
        String m1 = new String("mat:stone");
        String m2 = new String("mat:stone");
        if (GluonClientDedup.internMaterialInfo(m1) != m1
                || GluonClientDedup.internMaterialInfo(m2) != m1
                || GluonClientDedup.materialHits() != 1
                || GluonClientDedup.totalHits() != 2) {
            throw new AssertionError("GluonClientDedup material check failed");
        }
        GluonClientDedup.clear();
        GluonNbtStringDedup.clear();
        Object tag1 = new Object();
        GluonNbtStringDedup.put("minecraft:stone", tag1);
        if (GluonNbtStringDedup.get(new String("minecraft:stone")) != tag1
                || GluonNbtStringDedup.get("minecraft:air") != null
                || GluonNbtStringDedup.hits() != 1) {
            throw new AssertionError("GluonNbtStringDedup check failed");
        }
        GluonNbtStringDedup.clear();
        System.out.println("[ok] Identifier, NBT StringTag & client BakedQuad/MaterialInfo deduplication");
    }

    private static void testClientSideGuardAndGlfsStats() {
        // In smoke-test JVM there is no Minecraft client class, so this must be false.
        if (GluonRuntime.isClientSide()) {
            throw new AssertionError("isClientSide() should be false in smoke test JVM");
        }

        dev.gluon.opt.stats.GluonStats stats = new dev.gluon.opt.stats.GluonStats();
        stats.recordGlfsExtractFail();
        stats.recordGlfsDecodeFail();
        stats.recordGlfsBuildFail();
        stats.recordGlfsStashFail();
        stats.recordGlfsRawEmpty();
        stats.recordGlfsOk();
        String report = stats.formatReport(
                true,
                "",
                new dev.gluon.opt.nativeapi.GluonNative.StatsSnapshot(0L, 0L, 0L, 0L, 0L, 0, 0, 0, 0),
                0.37,
                "NORMAL");
        if (!report.contains("glfs=1") || !report.contains("glfsFb=5")
                || !report.contains("glfsWhy=R1/E1/D1/B1/S1")) {
            throw new AssertionError("GLFS stats reason counters missing: " + report);
        }
        System.out.println("[ok] Client-side guard + GLFS stats reason counters");
    }

    private static void testCompatDetector() {
        GluonConfig cfg = new GluonConfig();
        cfg.networkCodecEnabled = true;
        cfg.networkCryptoEnabled = true;
        var report = GluonCompatDetector.apply(cfg, id ->
                id.equals("c2me") || id.equals("krypton") || id.equals("scalablelux")
                        || id.equals("sodium") || id.equals("lithium") || id.equals("ferritecore"));
        if (cfg.anvilIoEnabled || cfg.networkCodecEnabled || cfg.networkCryptoEnabled || cfg.lightOffheapEnabled
                || cfg.stripThreadingDetector || cfg.dedupBlockStateCache) {
            throw new AssertionError("Expected conflicting modules to be auto-disabled: " + report);
        }
        if (!cfg.sectionOffheapEnabled) {
            throw new AssertionError("Expected sectionOffheapEnabled to remain true alongside compatible mods");
        }
        if (!report.detectedMods().contains("sodium") || !report.autoDisabled().contains("anvil_io(c2me)")) {
            throw new AssertionError("Unexpected compat report: " + report);
        }

        GluonConfig override = new GluonConfig();
        override.autoCompatEnabled = false;
        override.networkCodecEnabled = true;
        GluonCompatDetector.apply(override, id -> id.equals("c2me") || id.equals("krypton") || id.equals("scalablelux"));
        if (!override.anvilIoEnabled || !override.networkCodecEnabled || !override.lightOffheapEnabled) {
            throw new AssertionError("Expected autoCompatEnabled=false to preserve user settings");
        }
        System.out.println("[ok] compat detector: " + report.formatSummary().trim());
    }

    private static void testSweeperRaceGuard(GluonNative api) {
        final long oldStamp = 1L;
        final long newStamp = 2L;
        class FakeSection implements GluonSectionSweeper.CompressibleSection {
            final boolean simulateRace;
            volatile long lastAccess = oldStamp;
            volatile long handle = 0L;
            volatile boolean freedOnRace = false;

            FakeSection(boolean simulateRace) {
                this.simulateRace = simulateRace;
            }

            @Override
            public long gluonLastAccessMs() {
                return lastAccess;
            }

            @Override
            public boolean gluonIsCompressed() {
                return handle != 0L;
            }

            @Override
            public int gluonEstimateRawBytes() {
                return 2048;
            }

            @Override
            public int gluonCopyRawTo(MemorySegment dst, long offset, int maxBytes) {
                if (simulateRace) {
                    lastAccess = newStamp;
                }
                byte[] buf = new byte[2048];
                Arrays.fill(buf, (byte) 0x11);
                MemorySegment.copy(buf, 0, dst, ValueLayout.JAVA_BYTE, offset, buf.length);
                return buf.length;
            }

            @Override
            public void gluonMarkCompressed(long h, long expectedAccessMs) {
                if (this.lastAccess != expectedAccessMs) {
                    api.freeSection(h);
                    freedOnRace = true;
                    return;
                }
                this.handle = h;
            }
        }

        FakeSection clean = new FakeSection(false);
        FakeSection raced = new FakeSection(true);
        long[] handles = api.storeSectionsBatchDirect(
                99L,
                GluonNative.TIER_WARM_LZ4,
                2,
                4096,
                (i, dst, off) -> (i == 0 ? clean : raced).gluonCopyRawTo(dst, off, 2048)
        );
        clean.gluonMarkCompressed(handles[0], oldStamp);
        raced.gluonMarkCompressed(handles[1], oldStamp);
        if (!clean.gluonIsCompressed()) {
            throw new AssertionError("Expected clean section to be marked compressed");
        }
        if (raced.gluonIsCompressed() || !raced.freedOnRace) {
            throw new AssertionError("Expected raced section to reject stale handle");
        }
        api.clearWorld(99L);
        System.out.println("[ok] sweeper zero-alloc direct copy + race guard");
    }

    private static void testMemorySegmentDataInput(GluonNative api, Path tempMca, byte[] expectedNbt) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeBoolean(true);
        dos.writeByte(-42);
        dos.writeShort(12345);
        dos.writeChar('Q');
        dos.writeInt(-987654321);
        dos.writeLong(0x0102030405060708L);
        dos.writeFloat(3.25f);
        dos.writeDouble(-123.456789);
        dos.writeUTF("minecraft:stone_bricks");
        dos.writeUTF("minecraft:stone_bricks");
        dos.writeUTF("Привіт 🚀 Gluon!");
        byte[] rawTail = {1, 2, 3, 4, 5};
        dos.write(rawTail);
        byte[] encoded = baos.toByteArray();

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocateFrom(ValueLayout.JAVA_BYTE, encoded);
            MemorySegmentDataInput in = new MemorySegmentDataInput();
            in.reset(seg, encoded.length);
            if (!in.readBoolean() || in.readByte() != -42 || in.readShort() != 12345 || in.readChar() != 'Q') {
                throw new AssertionError("Primitive mismatch in MemorySegmentDataInput");
            }
            if (in.readInt() != -987654321 || in.readLong() != 0x0102030405060708L
                    || in.readFloat() != 3.25f || in.readDouble() != -123.456789) {
                throw new AssertionError("Numeric mismatch in MemorySegmentDataInput");
            }
            String s1 = in.readUTF();
            String s2 = in.readUTF();
            if (!"minecraft:stone_bricks".equals(s1) || s1 != s2) {
                throw new AssertionError("ASCII readUTF interning mismatch");
            }
            if (!"Привіт 🚀 Gluon!".equals(in.readUTF())) {
                throw new AssertionError("Modified UTF-8 readUTF mismatch");
            }
            byte[] gotTail = new byte[5];
            in.readFully(gotTail);
            if (!Arrays.equals(rawTail, gotTail)) {
                throw new AssertionError("readFully tail mismatch");
            }
            boolean gotEof = false;
            try {
                in.readByte();
            } catch (EOFException expected) {
                gotEof = true;
            }
            if (!gotEof) {
                throw new AssertionError("Expected EOFException at end of segment");
            }
        }

        byte[] pathUtf8 = tempMca.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8);
        byte[] zc = api.readMcaChunkZeroCopy(pathUtf8, 0, 0, in -> {
            byte[] buf = new byte[expectedNbt.length];
            in.readFully(buf);
            return buf;
        }).orElseThrow();
        if (!Arrays.equals(expectedNbt, zc)) {
            throw new AssertionError("readMcaChunkZeroCopy payload mismatch");
        }
        System.out.println("[ok] MemorySegmentDataInput + ASCII interning + readMcaChunkZeroCopy");
    }

    private static void testZlibOutputStreamAndDensitySimd(GluonNative api, byte[] payload) throws Exception {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (GluonZlibOutputStream zout = new GluonZlibOutputStream(sink, api)) {
            zout.write(payload);
        }
        byte[] compressed = sink.toByteArray();
        byte[] inflated;
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            inflated = iis.readAllBytes();
        }
        if (!Arrays.equals(payload, inflated) || compressed.length >= payload.length) {
            throw new AssertionError("GluonZlibOutputStream standard zlib roundtrip mismatch");
        }

        float[] dst = {-2.0f, 0.0f, 2.0f};
        if (!api.densityBatchOp(GluonNative.DENSITY_ADD, dst, new float[]{1.0f, 1.0f, -1.0f}, 0.0f, 0.0f)
                || !Arrays.equals(dst, new float[]{-1.0f, 1.0f, 1.0f})) {
            throw new AssertionError("DENSITY_ADD mismatch: " + Arrays.toString(dst));
        }
        if (!api.densityBatchOp(GluonNative.DENSITY_CLAMP, dst, null, -0.5f, 0.5f)
                || !Arrays.equals(dst, new float[]{-0.5f, 0.5f, 0.5f})) {
            throw new AssertionError("DENSITY_CLAMP mismatch: " + Arrays.toString(dst));
        }
        if (!api.densityBatchOp(GluonNative.DENSITY_SQUEEZE, dst, null, 0.0f, 0.0f)) {
            throw new AssertionError("DENSITY_SQUEEZE failed");
        }
        float expected = 0.5f * 0.5f - (0.5f * 0.5f * 0.5f) / 24.0f;
        if (Math.abs(dst[1] - expected) > 1e-6f) {
            throw new AssertionError("DENSITY_SQUEEZE value mismatch: " + dst[1]);
        }
        // Zero-copy range variant (DensityBuffer views): only the subrange changes.
        float[] wide = {99.0f, -2.0f, 0.0f, 2.0f, 99.0f};
        float[] wideRhs = {7.0f, 1.0f, 1.0f, -1.0f, 7.0f};
        if (!api.densityBatchOpRange(GluonNative.DENSITY_ADD, wide, 1, 3, wideRhs, 1, 0.0f, 0.0f)
                || !Arrays.equals(wide, new float[]{99.0f, -1.0f, 1.0f, 1.0f, 99.0f})) {
            throw new AssertionError("DENSITY_ADD range mismatch: " + Arrays.toString(wide));
        }
        if (api.densityBatchOpRange(GluonNative.DENSITY_ADD, wide, 3, 3, null, 0, 0.0f, 0.0f)) {
            throw new AssertionError("DENSITY_ADD range must reject out-of-bounds subrange");
        }
        System.out.println("[ok] GluonZlibOutputStream (" + payload.length + " -> " + compressed.length + " B) + SIMD density batch");
    }

    private static void testDeduplication(GluonNative api) {
        byte[][] same = new byte[32][];
        byte[] block = new byte[2048];
        Arrays.fill(block, (byte) 0x7A);
        Arrays.fill(same, block);
        api.storeSectionsBatch(123L, same);
        GluonNative.StatsSnapshot s = api.getStats();
        if (s.storedSections() != 32 || s.compressionRatio() < 500.0) {
            throw new AssertionError("Expected deduplication ratio > 500x, got: " + s);
        }
        System.out.println("[ok] off-heap deduplication (32 sections -> " + s.offHeapCompressedBytes()
                + " B, ratio=" + String.format("%.1fx", s.compressionRatio()) + ")");
        api.clearWorld(123L);
    }

    private static byte[] buildMinimalChunkNbt() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        // Root TAG_Compound("")
        out.writeByte(10);
        out.writeShort(0);
        // TAG_List("sections") of TAG_Compound, len 1
        out.writeByte(9);
        out.writeShort(8);
        out.writeBytes("sections");
        out.writeByte(10);
        out.writeInt(1);
        // Section Y = 0
        out.writeByte(1);
        out.writeShort(1);
        out.writeBytes("Y");
        out.writeByte(0);
        // Section TAG_End
        out.writeByte(0);
        // Root TAG_End
        out.writeByte(0);
        return baos.toByteArray();
    }

    private static void writeMinimalMca(Path path, int slot, byte[] rawPayload) throws Exception {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        deflater.setInput(rawPayload);
        deflater.finish();
        byte[] tmp = new byte[4096];
        ByteArrayOutputStream zos = new ByteArrayOutputStream();
        while (!deflater.finished()) {
            int n = deflater.deflate(tmp);
            zos.write(tmp, 0, n);
        }
        deflater.end();
        byte[] compressed = zos.toByteArray();

        byte[] file = new byte[8192 + 4096];
        // sector offset = 2, sector count = 1
        file[slot * 4] = 0;
        file[slot * 4 + 1] = 0;
        file[slot * 4 + 2] = 2;
        file[slot * 4 + 3] = 1;

        int recLen = compressed.length + 1;
        file[8192] = (byte) ((recLen >> 24) & 0xFF);
        file[8193] = (byte) ((recLen >> 16) & 0xFF);
        file[8194] = (byte) ((recLen >> 8) & 0xFF);
        file[8195] = (byte) (recLen & 0xFF);
        file[8196] = 2; // zlib
        System.arraycopy(compressed, 0, file, 8197, compressed.length);
        Files.write(path, file);
    }
}
