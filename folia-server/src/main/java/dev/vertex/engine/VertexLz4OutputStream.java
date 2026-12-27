package dev.vertex.engine;

import java.io.IOException;
import java.io.OutputStream;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.xxhash.XXHash32;
import net.jpountz.xxhash.XXHashFactory;

/**
 * Writes the format of {@code net.jpountz.lz4.LZ4BlockOutputStream} at its default block size, without allocating and
 * clearing its two 64 KiB buffers for every chunk saved: each thread keeps one pair and lends it to one stream at a time.
 */
public final class VertexLz4OutputStream extends OutputStream {

    private static final int BLOCK = 1 << 16;
    private static final byte[] MAGIC = {'L', 'Z', '4', 'B', 'l', 'o', 'c', 'k'};
    private static final int HEADER = MAGIC.length + 1 + 4 + 4 + 4;
    private static final int LEVEL = 6; // log2(BLOCK) - 10
    private static final int RAW = 0x10;
    private static final int LZ4 = 0x20;
    private static final int SEED = 0x9747b28c;
    private static final LZ4Compressor COMPRESSOR;
    private static final XXHash32 HASH;

    static {
        LZ4Factory lz4;
        XXHashFactory hash;
        try {
            lz4 = LZ4Factory.nativeInstance();
            hash = XXHashFactory.nativeInstance();
        } catch (final Throwable noNative) {
            lz4 = LZ4Factory.fastestJavaInstance();
            hash = XXHashFactory.fastestJavaInstance();
        }
        COMPRESSOR = lz4.fastCompressor();
        HASH = hash.hash32();
    }

    private static final class Buffers {
        final byte[] plain = new byte[BLOCK];
        final byte[] packed = new byte[HEADER + COMPRESSOR.maxCompressedLength(BLOCK)];
    }

    private static final ThreadLocal<Buffers> SPARE = new ThreadLocal<>();

    private final OutputStream out;
    private Buffers buffers;
    private int used;

    public VertexLz4OutputStream(final OutputStream out) {
        this.out = out;
        final Buffers spare = SPARE.get();
        if (spare != null) {
            SPARE.set(null);
            this.buffers = spare;
        } else {
            this.buffers = new Buffers();
        }
    }

    private void ensureOpen() throws IOException {
        if (this.buffers == null) {
            throw new IOException("Stream closed");
        }
    }

    @Override
    public void write(final int value) throws IOException {
        this.ensureOpen();
        if (this.used == BLOCK) {
            this.writeBlock();
        }
        this.buffers.plain[this.used++] = (byte)value;
    }

    @Override
    public void write(final byte[] from, int offset, int length) throws IOException {
        java.util.Objects.checkFromIndexSize(offset, length, from.length);
        this.ensureOpen();
        while (length > 0) {
            if (this.used == BLOCK) {
                this.writeBlock();
            }
            final int now = Math.min(length, BLOCK - this.used);
            System.arraycopy(from, offset, this.buffers.plain, this.used, now);
            this.used += now;
            offset += now;
            length -= now;
        }
    }

    private void writeBlock() throws IOException {
        if (this.used == 0) {
            return;
        }
        final byte[] plain = this.buffers.plain;
        final byte[] packed = this.buffers.packed;
        final int check = HASH.hash(plain, 0, this.used, SEED) & 0xFFFFFFF;
        int size = COMPRESSOR.compress(plain, 0, this.used, packed, HEADER);
        int method = LZ4;
        if (size >= this.used) {
            method = RAW;
            size = this.used;
            System.arraycopy(plain, 0, packed, HEADER, size);
        }
        header(packed, method, size, this.used, check);
        this.out.write(packed, 0, HEADER + size);
        this.used = 0;
    }

    private static void header(final byte[] into, final int method, final int size, final int plainSize, final int check) {
        System.arraycopy(MAGIC, 0, into, 0, MAGIC.length);
        into[MAGIC.length] = (byte)(method | LEVEL);
        writeInt(into, MAGIC.length + 1, size);
        writeInt(into, MAGIC.length + 5, plainSize);
        writeInt(into, MAGIC.length + 9, check);
    }

    private static void writeInt(final byte[] into, final int at, final int value) {
        into[at] = (byte)value;
        into[at + 1] = (byte)(value >>> 8);
        into[at + 2] = (byte)(value >>> 16);
        into[at + 3] = (byte)(value >>> 24);
    }

    @Override
    public void flush() throws IOException {
        // like the stream this replaces without syncFlush: a flush does not cut the block short
        if (this.buffers != null) {
            this.out.flush();
        }
    }

    @Override
    public void close() throws IOException {
        if (this.buffers == null) {
            return;
        }
        try {
            this.writeBlock();
            header(this.buffers.packed, RAW, 0, 0, 0);
            this.out.write(this.buffers.packed, 0, HEADER);
        } finally {
            SPARE.set(this.buffers);
            this.buffers = null;
            this.out.close();
        }
    }
}
