package personal.projects.sqlite.utils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import lombok.Getter;

public class SegmentReader {
    @Getter
    private long offset;
    private final ByteBuffer buffer;

    public SegmentReader(byte[] buffer) {
        this.buffer = ByteBuffer.wrap(buffer).order(ByteOrder.BIG_ENDIAN);
        this.offset = 0;
    }

    public SegmentReader(ByteBuffer buffer) {
        this.buffer = buffer.duplicate().order(ByteOrder.BIG_ENDIAN);
        this.offset = 0;
    }

    public void goTo(long newOffset) {
        this.offset = newOffset;
    }

    public int readByte() {
        int val = buffer.get((int) offset) & 0xFF;
        offset += 1;
        return val;
    }

    public int readShort() {
        int val = buffer.getShort((int) offset) & 0xFFFF;
        offset += 2;
        return val;
    }

    public int readInt() {
        int val = buffer.getInt((int) offset);
        offset += 4;
        return val;
    }

    public int readByteSigned() {
        int val = buffer.get((int) offset);
        offset += 1;
        return val;
    }

    public int readShortSigned() {
        int val = buffer.getShort((int) offset);
        offset += 2;
        return val;
    }

    public int readIntSigned() {
        int val = buffer.getInt((int) offset);
        offset += 4;
        return val;
    }

    public long readSignedIntN(int n) {
        long val = 0;
        for (int i = 0; i < n; i++) {
            val = (val << 8) | (buffer.get((int) offset + i) & 0xFF);
        }
        offset += n;
        int shift = 64 - 8 * n;
        return (val << shift) >> shift;
    }

    public long readLong() {
        long val = buffer.getLong((int) offset);
        offset += 8;
        return val;
    }

    public byte[] readNBytes(int n) {
        byte[] result = new byte[n];
        buffer.get((int) offset, result);
        offset += n;
        return result;
    }

    public long readVarInt() {
        long result = 0;
        for (int i = 0; i < 8; i++) {
            int b = readByte();
            result = (result << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) return result;
        }
        return (result << 8) | readByte();
    }

    public boolean hasRemaining() {
        return offset < buffer.capacity();
    }

    public void skip(long n) {
        offset += n;
    }
}