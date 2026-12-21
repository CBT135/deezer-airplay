package com.cells.deezerairplay.core;

/**
 * Thread-safe FIFO of 16-bit stereo PCM bytes (4 bytes per frame).
 * Fed by the WebView (in bursts), drained by the AirPlay sender (at a steady rate).
 */
public final class PcmBuffer {
    private final byte[] data;
    private int read, write, size;

    public PcmBuffer(int capacityFrames) {
        data = new byte[capacityFrames * 4];
    }

    public synchronized void write(byte[] src, int off, int len) {
        len -= len % 4;
        if (len > data.length) {          // keep only the newest audio
            off += len - data.length;
            len = data.length;
        }
        int overflow = size + len - data.length;
        if (overflow > 0) {               // drop oldest frames
            read = (read + overflow) % data.length;
            size -= overflow;
        }
        int first = Math.min(len, data.length - write);
        System.arraycopy(src, off, data, write, first);
        System.arraycopy(src, off + first, data, 0, len - first);
        write = (write + len) % data.length;
        size += len;
    }

    /** Reads exactly dst.length bytes if available, otherwise returns false and reads nothing. */
    public synchronized boolean read(byte[] dst) {
        if (size < dst.length) return false;
        int first = Math.min(dst.length, data.length - read);
        System.arraycopy(data, read, dst, 0, first);
        System.arraycopy(data, 0, dst, first, dst.length - first);
        read = (read + dst.length) % data.length;
        size -= dst.length;
        return true;
    }

    /** Drops the oldest frames so that at most keepFrames remain. */
    public synchronized void trimTo(int keepFrames) {
        int keep = keepFrames * 4;
        if (size > keep) {
            int drop = size - keep;
            read = (read + drop) % data.length;
            size = keep;
        }
    }

    public synchronized int frames() { return size / 4; }

    public synchronized void clear() { read = write = size = 0; }
}
