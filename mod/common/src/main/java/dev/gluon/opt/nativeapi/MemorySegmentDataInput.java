package dev.gluon.opt.nativeapi;

import java.io.DataInput;
import java.io.EOFException;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Zero-allocation, unsynchronized {@link DataInput} backed directly by an off-heap
 * {@link MemorySegment}. Designed to feed {@code NbtIo.read} straight from Rust's
 * decompressed `.mca` scratch buffer without copying to {@code byte[]}.
 */
public final class MemorySegmentDataInput implements DataInput {
    private static final ValueLayout.OfShort BE_SHORT = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfChar BE_CHAR = ValueLayout.JAVA_CHAR_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfInt BE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong BE_LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfFloat BE_FLOAT = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfDouble BE_DOUBLE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    private static final int UTF_CACHE_SIZE = 512;
    private static final int UTF_CACHE_MASK = UTF_CACHE_SIZE - 1;
    private static final int UTF_CACHE_MAX_LEN = 64;

    private MemorySegment seg;
    private long pos;
    private long limit;
    private char[] charBuf = new char[128];
    private final String[] utfCache = new String[UTF_CACHE_SIZE];

    public void reset(MemorySegment segment, long length) {
        this.seg = segment;
        this.pos = 0L;
        this.limit = length;
    }

    private void require(long n) throws EOFException {
        if (pos + n > limit) {
            throw new EOFException("Unexpected end of MemorySegmentDataInput at " + pos + " (limit " + limit + ")");
        }
    }

    @Override
    public void readFully(byte[] b) throws IOException {
        readFully(b, 0, b.length);
    }

    @Override
    public void readFully(byte[] b, int off, int len) throws IOException {
        if (len < 0) {
            throw new IndexOutOfBoundsException();
        }
        if (len == 0) {
            return;
        }
        require(len);
        MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, pos, b, off, len);
        pos += len;
    }

    @Override
    public int skipBytes(int n) {
        if (n <= 0) {
            return 0;
        }
        long avail = limit - pos;
        long skipped = Math.min(n, avail);
        pos += skipped;
        return (int) skipped;
    }

    @Override
    public boolean readBoolean() throws IOException {
        return readUnsignedByte() != 0;
    }

    @Override
    public byte readByte() throws IOException {
        require(1);
        byte v = seg.get(ValueLayout.JAVA_BYTE, pos);
        pos += 1;
        return v;
    }

    @Override
    public int readUnsignedByte() throws IOException {
        require(1);
        int v = seg.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
        pos += 1;
        return v;
    }

    @Override
    public short readShort() throws IOException {
        require(2);
        short v = seg.get(BE_SHORT, pos);
        pos += 2;
        return v;
    }

    @Override
    public int readUnsignedShort() throws IOException {
        require(2);
        int v = seg.get(BE_SHORT, pos) & 0xFFFF;
        pos += 2;
        return v;
    }

    @Override
    public char readChar() throws IOException {
        require(2);
        char v = seg.get(BE_CHAR, pos);
        pos += 2;
        return v;
    }

    @Override
    public int readInt() throws IOException {
        require(4);
        int v = seg.get(BE_INT, pos);
        pos += 4;
        return v;
    }

    @Override
    public long readLong() throws IOException {
        require(8);
        long v = seg.get(BE_LONG, pos);
        pos += 8;
        return v;
    }

    @Override
    public float readFloat() throws IOException {
        require(4);
        float v = seg.get(BE_FLOAT, pos);
        pos += 4;
        return v;
    }

    @Override
    public double readDouble() throws IOException {
        require(8);
        double v = seg.get(BE_DOUBLE, pos);
        pos += 8;
        return v;
    }

    @Override
    public String readLine() throws IOException {
        if (pos >= limit) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        while (pos < limit) {
            int c = seg.get(ValueLayout.JAVA_BYTE, pos++) & 0xFF;
            if (c == '\n') {
                break;
            }
            if (c == '\r') {
                if (pos < limit && (seg.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == '\n') {
                    pos++;
                }
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    @Override
    public String readUTF() throws IOException {
        int utfLen = readUnsignedShort();
        if (utfLen == 0) {
            return "";
        }
        require(utfLen);
        if (charBuf.length < utfLen) {
            charBuf = new char[utfLen];
        }
        long start = pos;
        long end = start + utfLen;
        int charPos = 0;
        int hash = utfLen;
        boolean canCache = utfLen <= UTF_CACHE_MAX_LEN;

        // Fast path for pure ASCII (covers >99% of NBT keys & resource IDs).
        while (pos < end) {
            int c = seg.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
            if (c > 127) {
                canCache = false;
                break;
            }
            pos++;
            charBuf[charPos++] = (char) c;
            hash = 31 * hash + c;
        }

        if (canCache && pos == end) {
            int slot = hash & UTF_CACHE_MASK;
            String cached = utfCache[slot];
            if (cached != null && cached.length() == utfLen) {
                boolean match = true;
                for (int i = 0; i < utfLen; i++) {
                    if (cached.charAt(i) != charBuf[i]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    return cached;
                }
            }
            String created = new String(charBuf, 0, utfLen);
            utfCache[slot] = created;
            return created;
        }

        // Standard Java Modified UTF-8 slow path for multi-byte characters.
        while (pos < end) {
            int c = seg.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
            switch (c >> 4) {
                case 0, 1, 2, 3, 4, 5, 6, 7 -> {
                    pos++;
                    charBuf[charPos++] = (char) c;
                }
                case 12, 13 -> {
                    pos += 2;
                    if (pos > end) {
                        throw new UTFDataFormatException("malformed input: partial character at end");
                    }
                    int char2 = seg.get(ValueLayout.JAVA_BYTE, pos - 1) & 0xFF;
                    if ((char2 & 0xC0) != 0x80) {
                        throw new UTFDataFormatException("malformed input around byte " + (pos - start));
                    }
                    charBuf[charPos++] = (char) (((c & 0x1F) << 6) | (char2 & 0x3F));
                }
                case 14 -> {
                    pos += 3;
                    if (pos > end) {
                        throw new UTFDataFormatException("malformed input: partial character at end");
                    }
                    int char2 = seg.get(ValueLayout.JAVA_BYTE, pos - 2) & 0xFF;
                    int char3 = seg.get(ValueLayout.JAVA_BYTE, pos - 1) & 0xFF;
                    if (((char2 & 0xC0) != 0x80) || ((char3 & 0xC0) != 0x80)) {
                        throw new UTFDataFormatException("malformed input around byte " + (pos - start - 1));
                    }
                    charBuf[charPos++] = (char) (((c & 0x0F) << 12) | ((char2 & 0x3F) << 6) | (char3 & 0x3F));
                }
                default -> throw new UTFDataFormatException("malformed input around byte " + (pos - start));
            }
        }
        return new String(charBuf, 0, charPos);
    }
}
