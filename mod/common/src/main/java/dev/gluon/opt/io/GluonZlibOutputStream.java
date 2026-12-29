package dev.gluon.opt.io;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Optional;
import java.util.zip.DeflaterOutputStream;

/**
 * Buffers an Anvil chunk write in a reusable thread-local {@code byte[]} and compresses
 * it once via Rust {@code zlib-rs} on {@link #close()}. Falls back transparently to
 * {@link DeflaterOutputStream} if native compression fails.
 */
public final class GluonZlibOutputStream extends OutputStream {
    private static final int INITIAL_BUF_SIZE = 16 * 1024;
    private static final int MAX_RETAINED_BUF_SIZE = 1024 * 1024;
    private static final int ZLIB_LEVEL = 4;

    private static final class Buf {
        byte[] data = new byte[INITIAL_BUF_SIZE];
        int count = 0;

        void ensure(int extra) {
            int needed = count + extra;
            if (needed <= data.length) {
                return;
            }
            int next = Math.max(needed, data.length << 1);
            data = Arrays.copyOf(data, next);
        }

        void reset() {
            count = 0;
            if (data.length > MAX_RETAINED_BUF_SIZE) {
                data = new byte[INITIAL_BUF_SIZE];
            }
        }
    }

    private static final ThreadLocal<Buf> THREAD_BUF = ThreadLocal.withInitial(Buf::new);

    private final OutputStream delegate;
    private final GluonNative api;
    private final Buf buf;
    private boolean closed;

    public GluonZlibOutputStream(OutputStream delegate, GluonNative api) {
        this.delegate = delegate;
        this.api = api;
        this.buf = THREAD_BUF.get();
        this.buf.count = 0;
    }

    @Override
    public void write(int b) {
        buf.ensure(1);
        buf.data[buf.count++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) {
        if (len <= 0) {
            return;
        }
        buf.ensure(len);
        System.arraycopy(b, off, buf.data, buf.count, len);
        buf.count += len;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        int len = buf.count;
        byte[] raw = buf.data;
        try {
            Optional<byte[]> compressed = api.zlibCompress(raw, len, ZLIB_LEVEL);
            if (compressed.isPresent()) {
                byte[] out = compressed.get();
                delegate.write(out, 0, out.length);
                delegate.flush();
                return;
            }
            GluonRuntime.get().stats().recordAnvilFallback();
            try (DeflaterOutputStream def = new DeflaterOutputStream(delegate)) {
                def.write(raw, 0, len);
            }
        } catch (Throwable t) {
            if (t instanceof IOException io) {
                throw io;
            }
            GluonRuntime.get().stats().recordAnvilFallback();
            try (DeflaterOutputStream def = new DeflaterOutputStream(delegate)) {
                def.write(raw, 0, len);
            }
        } finally {
            buf.reset();
            delegate.close();
        }
    }
}
