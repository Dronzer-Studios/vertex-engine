package dev.vertex.engine;

import org.jspecify.annotations.Nullable;

/** A packet that goes to several players and is the same for all of them, so it is encoded only once. */
public abstract class SharedPacket {

    /** Set before the packet is handed out. */
    boolean vertex$shared;
    private volatile byte @Nullable [] vertex$encoded;

    public final byte @Nullable [] vertex$encoded() {
        return this.vertex$encoded;
    }

    public final void vertex$encoded(final io.netty.buffer.ByteBuf from, final int start) {
        if (this.vertex$shared) {
            final byte[] bytes = new byte[from.writerIndex() - start];
            from.getBytes(start, bytes);
            this.vertex$encoded = bytes;
        }
    }
}
