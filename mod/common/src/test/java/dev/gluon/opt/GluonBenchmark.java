package dev.gluon.opt;

import dev.gluon.opt.nativeapi.GluonNative;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Head-to-head Java 25 vs Rust FFM microbenchmark on real MC 26.4.1 .mca files.
 */
public final class GluonBenchmark {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: GluonBenchmark <gluon_ffi.dll> <r.0.0.mca>");
        }
        Path libPath = Path.of(args[0]).toAbsolutePath();
        Path mcaPath = Path.of(args[1]).toAbsolutePath();
        if (!Files.isRegularFile(mcaPath)) {
            throw new IllegalArgumentException("Missing .mca file: " + mcaPath);
        }

        GluonNative api = new GluonNative(libPath);
        api.init(0, 2);

        try {
            // Discover all populated chunk slots in r.0.0.mca.
            List<int[]> slots = new ArrayList<>();
            byte[] header = new byte[8192];
            try (RandomAccessFile raf = new RandomAccessFile(mcaPath.toFile(), "r")) {
                raf.readFully(header);
            }
            for (int z = 0; z < 32; z++) {
                for (int x = 0; x < 32; x++) {
                    int idx = (z * 32 + x) * 4;
                    int off = ((header[idx] & 0xFF) << 16) | ((header[idx + 1] & 0xFF) << 8) | (header[idx + 2] & 0xFF);
                    int cnt = header[idx + 3] & 0xFF;
                    if (off != 0 && cnt != 0) {
                        slots.add(new int[]{x, z});
                    }
                }
            }
            int sampleCount = Math.min(slots.size(), 128);
            List<int[]> sample = slots.subList(0, sampleCount);
            System.out.printf("=== Gluon Microbenchmark (%d chunks from %s) ===%n", sampleCount, mcaPath.getFileName());

            // 1. .mca chunk read + decompress: Java vs Rust FFM
            byte[][] rawChunks = new byte[sampleCount][];
            long totalRawBytes = 0;
            for (int i = 0; i < sampleCount; i++) {
                int[] c = sample.get(i);
                Optional<byte[]> got = api.readMcaChunk(mcaPath, c[0], c[1]);
                rawChunks[i] = got.orElse(new byte[0]);
                totalRawBytes += rawChunks[i].length;
            }
            // Warmup
            for (int[] c : sample) {
                readMcaJava(mcaPath, c[0], c[1]);
                api.readMcaChunk(mcaPath, c[0], c[1]);
            }
            int mcaRounds = 3;
            long jMcaStart = System.nanoTime();
            for (int r = 0; r < mcaRounds; r++) {
                for (int[] c : sample) {
                    readMcaJava(mcaPath, c[0], c[1]);
                }
            }
            double jMcaMs = (System.nanoTime() - jMcaStart) / 1_000_000.0;

            long rMcaStart = System.nanoTime();
            for (int r = 0; r < mcaRounds; r++) {
                for (int[] c : sample) {
                    api.readMcaChunk(mcaPath, c[0], c[1]);
                }
            }
            double rMcaMs = (System.nanoTime() - rMcaStart) / 1_000_000.0;
            System.out.printf(
                    "[.mca read]  Java=%.2f ms | Rust FFM=%.2f ms | speedup=%.2fx (raw=%.2f MB/round)%n",
                    jMcaMs, rMcaMs, jMcaMs / rMcaMs, totalRawBytes / (1024.0 * 1024.0)
            );

            // 2. Off-heap LZ4 SectionStore batch store/load
            long sStart = System.nanoTime();
            long[] handles = api.storeSectionsBatch(99L, rawChunks);
            double storeMs = (System.nanoTime() - sStart) / 1_000_000.0;
            GluonNative.StatsSnapshot st = api.getStats();

            long lStart = System.nanoTime();
            for (long h : handles) {
                api.loadSection(h);
            }
            double loadMs = (System.nanoTime() - lStart) / 1_000_000.0;
            api.clearWorld(99L);
            double mb = totalRawBytes / (1024.0 * 1024.0);
            System.out.printf(
                    "[LZ4 store]  raw=%.2f MB -> off-heap=%.2f MB (ratio=%.2fx) | store=%.2f ms (%.0f MB/s) | load=%.2f ms (%.0f MB/s)%n",
                    st.offHeapRawBytes() / (1024.0 * 1024.0),
                    st.offHeapMb(),
                    st.compressionRatio(),
                    storeMs, mb / (storeMs / 1000.0),
                    loadMs, mb / (loadMs / 1000.0)
            );

            // 3. zlib-rs vs JVM Deflater/Inflater
            int zRounds = 2;
            byte[][] zComp = new byte[sampleCount][];
            long jDefStart = System.nanoTime();
            for (int r = 0; r < zRounds; r++) {
                for (int i = 0; i < sampleCount; i++) {
                    zComp[i] = zlibCompressJava(rawChunks[i], 4);
                }
            }
            double jDefMs = (System.nanoTime() - jDefStart) / 1_000_000.0;

            long rDefStart = System.nanoTime();
            for (int r = 0; r < zRounds; r++) {
                for (int i = 0; i < sampleCount; i++) {
                    zComp[i] = api.zlibCompress(rawChunks[i], 4).orElseThrow();
                }
            }
            double rDefMs = (System.nanoTime() - rDefStart) / 1_000_000.0;

            long jInfStart = System.nanoTime();
            for (int r = 0; r < zRounds; r++) {
                for (int i = 0; i < sampleCount; i++) {
                    zlibDecompressJava(zComp[i]);
                }
            }
            double jInfMs = (System.nanoTime() - jInfStart) / 1_000_000.0;

            long rInfStart = System.nanoTime();
            for (int r = 0; r < zRounds; r++) {
                for (int i = 0; i < sampleCount; i++) {
                    api.zlibDecompress(zComp[i], 8 * 1024 * 1024).orElseThrow();
                }
            }
            double rInfMs = (System.nanoTime() - rInfStart) / 1_000_000.0;
            System.out.printf(
                    "[zlib enc]   Java=%.2f ms | Rust zlib-rs=%.2f ms | speedup=%.2fx%n",
                    jDefMs, rDefMs, jDefMs / rDefMs
            );
            System.out.printf(
                    "[zlib dec]   Java=%.2f ms | Rust zlib-rs=%.2f ms | speedup=%.2fx%n",
                    jInfMs, rInfMs, jInfMs / rInfMs
            );

            // 4. AES-128-CFB8: javax.crypto.Cipher vs Rust AES-NI
            byte[] key = new byte[16];
            Arrays.fill(key, (byte) 0x5A);
            byte[] pkt = new byte[64 * 1024];
            for (int i = 0; i < pkt.length; i++) {
                pkt[i] = (byte) (i * 31 + 7);
            }
            int cRounds = 64;
            Cipher jEnc = Cipher.getInstance("AES/CFB8/NoPadding");
            jEnc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
            Cipher jDec = Cipher.getInstance("AES/CFB8/NoPadding");
            jDec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));

            long jEncStart = System.nanoTime();
            byte[] jOut = pkt;
            for (int i = 0; i < cRounds; i++) {
                jOut = jEnc.update(jOut);
            }
            double jEncMs = (System.nanoTime() - jEncStart) / 1_000_000.0;

            long jDecStart = System.nanoTime();
            for (int i = 0; i < cRounds; i++) {
                jOut = jDec.update(jOut);
            }
            double jDecMs = (System.nanoTime() - jDecStart) / 1_000_000.0;

            long rEncH = api.createCipher(key);
            long rDecH = api.createCipher(key);
            long rEncStart = System.nanoTime();
            byte[] rOut = pkt;
            for (int i = 0; i < cRounds; i++) {
                rOut = api.encrypt(rEncH, rOut);
            }
            double rEncMs = (System.nanoTime() - rEncStart) / 1_000_000.0;

            long rDecStart = System.nanoTime();
            for (int i = 0; i < cRounds; i++) {
                rOut = api.decrypt(rDecH, rOut);
            }
            double rDecMs = (System.nanoTime() - rDecStart) / 1_000_000.0;
            api.destroyCipher(rEncH);
            api.destroyCipher(rDecH);

            double cMb = (cRounds * pkt.length) / (1024.0 * 1024.0);
            System.out.printf(
                    "[AES enc]    Java=%.2f ms (%.1f MB/s) | Rust AES-NI=%.2f ms (%.1f MB/s) | speedup=%.2fx%n",
                    jEncMs, cMb / (jEncMs / 1000.0), rEncMs, cMb / (rEncMs / 1000.0), jEncMs / rEncMs
            );
            System.out.printf(
                    "[AES dec]    Java=%.2f ms (%.1f MB/s) | Rust 16x-AES=%.2f ms (%.1f MB/s) | speedup=%.2fx%n",
                    jDecMs, cMb / (jDecMs / 1000.0), rDecMs, cMb / (rDecMs / 1000.0), jDecMs / rDecMs
            );
        } finally {
            api.shutdown();
        }
    }

    private static byte[] readMcaJava(Path mcaPath, int lx, int lz) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(mcaPath.toFile(), "r")) {
            raf.seek((lz * 32L + lx) * 4L);
            int entry = raf.readInt();
            int off = (entry >>> 8) & 0xFFFFFF;
            if (off == 0) {
                return new byte[0];
            }
            raf.seek(off * 4096L);
            int len = raf.readInt();
            int comp = raf.readByte() & 0xFF;
            byte[] payload = new byte[len - 1];
            raf.readFully(payload);
            if (comp == 2) {
                return zlibDecompressJava(payload);
            }
            return payload;
        }
    }

    private static byte[] zlibCompressJava(byte[] in, int level) {
        Deflater d = new Deflater(level);
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(in.length / 2);
        byte[] buf = new byte[4096];
        while (!d.finished()) {
            int n = d.deflate(buf);
            baos.write(buf, 0, n);
        }
        d.end();
        return baos.toByteArray();
    }

    private static byte[] zlibDecompressJava(byte[] in) throws Exception {
        Inflater inf = new Inflater();
        inf.setInput(in);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(in.length * 4);
        byte[] buf = new byte[4096];
        while (!inf.finished()) {
            int n = inf.inflate(buf);
            if (n == 0 && inf.needsInput()) {
                break;
            }
            baos.write(buf, 0, n);
        }
        inf.end();
        return baos.toByteArray();
    }
}
