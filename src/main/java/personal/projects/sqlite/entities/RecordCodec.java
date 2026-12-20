package personal.projects.sqlite.entities;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.utils.SegmentReader;

/** SQLite record encoding/decoding: serial types, varints, and record comparison. */
final class RecordCodec {

    private RecordCodec() {
    }

    static byte[] encodeRecord(List<Object> values) {
        List<Byte> header = new ArrayList<>();
        List<Byte> body = new ArrayList<>();

        for (Object val : values) {
            if (val == null) {
                header.addAll(toList(encodeVarInt(0)));
            } else if (val instanceof String s) {
                byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
                header.addAll(toList(encodeVarInt(bytes.length * 2 + 13)));
                body.addAll(toList(bytes));
            } else if (val instanceof Long l) {
                int[] serial = minimalIntegerSerialType(l);
                header.addAll(toList(encodeVarInt(serial[0])));
                body.addAll(toList(encodeInteger(l, serial[0])));
            } else if (val instanceof Integer i) {
                long l = i.longValue();
                int[] serial = minimalIntegerSerialType(l);
                header.addAll(toList(encodeVarInt(serial[0])));
                body.addAll(toList(encodeInteger(l, serial[0])));
            } else if (val instanceof Double d) {
                header.addAll(toList(encodeVarInt(7)));
                body.addAll(toList(longToBytesBE(Double.doubleToRawLongBits(d))));
            } else if (val instanceof Float f) {
                header.addAll(toList(encodeVarInt(7)));
                body.addAll(toList(longToBytesBE(Double.doubleToRawLongBits(f.doubleValue()))));
            } else if (val instanceof byte[] blob) {
                header.addAll(toList(encodeVarInt(blob.length * 2 + 12)));
                body.addAll(toList(blob));
            } else {
                throw new IllegalArgumentException("Unsupported value type: " + val.getClass().getName());
            }
        }

        int headerSize = header.size() + 1;
        byte[] headerSizeVar = encodeVarInt(headerSize);
        if (headerSizeVar.length != 1) {
            headerSize = header.size() + headerSizeVar.length;
            headerSizeVar = encodeVarInt(headerSize);
        }

        byte[] result = new byte[headerSizeVar.length + header.size() + body.size()];
        int p = 0;
        for (byte b : headerSizeVar) result[p++] = b;
        for (byte b : header) result[p++] = b;
        for (byte b : body) result[p++] = b;
        return result;
    }

    static int compareRecords(byte[] a, byte[] b) {
        return compareRecords(a, b, Integer.MAX_VALUE);
    }

    static int compareRecords(byte[] a, byte[] b, int maxColumns) {
        SegmentReader ra = new SegmentReader(java.nio.ByteBuffer.wrap(a));
        SegmentReader rb = new SegmentReader(java.nio.ByteBuffer.wrap(b));
        int headerA = (int) ra.readVarInt();
        int headerB = (int) rb.readVarInt();

        List<Integer> typesA = readSerialTypes(ra, headerA);
        List<Integer> typesB = readSerialTypes(rb, headerB);

        int n = Math.min(maxColumns, Math.min(typesA.size(), typesB.size()));
        for (int i = 0; i < n; i++) {
            int c = compareValue(typesA.get(i), typesB.get(i), ra, rb);
            if (c != 0) return c;
        }
        return 0;
    }

    static int countSerialTypes(byte[] record) {
        SegmentReader r = new SegmentReader(java.nio.ByteBuffer.wrap(record));
        int headerSize = (int) r.readVarInt();
        long headerEnd = r.getOffset() + (headerSize - 1);
        int count = 0;
        while (r.getOffset() < headerEnd) {
            r.readVarInt();
            count++;
        }
        return count;
    }

    static byte[] encodeVarInt(long value) {
        if (value < 0) throw new IllegalArgumentException("varint cannot encode negative values: " + value);
        if (value == 0) return new byte[]{0};
        List<Byte> bytes = new ArrayList<>();
        while (value > 0) {
            bytes.add(0, (byte) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        bytes.set(bytes.size() - 1, (byte) (bytes.get(bytes.size() - 1) & 0x7F));
        byte[] res = new byte[bytes.size()];
        for (int i = 0; i < bytes.size(); i++) res[i] = bytes.get(i);
        return res;
    }

    static int varintLen(long value) {
        int len = 0;
        do {
            value >>>= 7;
            len++;
        } while (value > 0);
        return len;
    }

    static int getSerialTypeSize(int type) {
        return switch (type) {
            case 0, 8, 9 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 3;
            case 4 -> 4;
            case 5 -> 6;
            case 6, 7 -> 8;
            default -> {
                if (type < 12) {
                    throw new IllegalArgumentException("Unknown serial type: " + type);
                }
                yield type % 2 == 0 ? (type - 12) / 2 : (type - 13) / 2;
            }
        };
    }

    private static int[] minimalIntegerSerialType(long v) {
        if (v >= -128 && v <= 127) return new int[]{1, 1};
        if (v >= -32768 && v <= 32767) return new int[]{2, 2};
        if (v >= -8388608 && v <= 8388607) return new int[]{3, 3};
        if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return new int[]{4, 4};
        if (v >= -140737488355328L && v <= 140737488355327L) return new int[]{5, 6};
        return new int[]{6, 8};
    }

    private static byte[] encodeInteger(long v, int serialType) {
        int bytes = serialType <= 3 ? serialType : (serialType == 5 ? 6 : 8);
        byte[] out = new byte[bytes];
        for (int i = bytes - 1; i >= 0; i--) {
            out[i] = (byte) v;
            v >>= 8;
        }
        return out;
    }

    private static byte[] longToBytesBE(long v) {
        byte[] out = new byte[8];
        for (int i = 7; i >= 0; i--) {
            out[i] = (byte) v;
            v >>= 8;
        }
        return out;
    }

    private static List<Byte> toList(byte[] arr) {
        List<Byte> list = new ArrayList<>();
        for (byte b : arr) list.add(b);
        return list;
    }

    private static List<Integer> readSerialTypes(SegmentReader r, int headerSize) {
        List<Integer> types = new ArrayList<>();
        long headerEnd = r.getOffset() + (headerSize - 1);
        while (r.getOffset() < headerEnd) {
            types.add((int) r.readVarInt());
        }
        return types;
    }

    private static int compareValue(int ta, int tb, SegmentReader ra, SegmentReader rb) {
        int ca = typeClass(ta);
        int cb = typeClass(tb);
        if (ca != cb) return Integer.compare(ca, cb);
        if (ca == 0) return 0;

        if (ca == 1) {
            boolean ia = isInteger(ta);
            boolean ib = isInteger(tb);
            if (ia && ib) {
                long va = readInteger(ra, ta);
                long vb = readInteger(rb, tb);
                return Long.compare(va, vb);
            }
            double da = ia ? (double) readInteger(ra, ta) : readDouble(ra);
            double db = ib ? (double) readInteger(rb, tb) : readDouble(rb);
            return Double.compare(da, db);
        }

        int sa = getSerialTypeSize(ta);
        int sb = getSerialTypeSize(tb);
        byte[] va = ra.readNBytes(sa);
        byte[] vb = rb.readNBytes(sb);
        return compareBytes(va, vb);
    }

    private static int typeClass(int type) {
        if (type == 0) return 0;
        if (type <= 9) return 1;
        return type % 2 == 0 ? 3 : 2;
    }

    private static boolean isInteger(int type) {
        return type != 7;
    }

    private static long readInteger(SegmentReader r, int type) {
        return switch (type) {
            case 1 -> r.readByteSigned();
            case 2 -> r.readShortSigned();
            case 3 -> r.readSignedIntN(3);
            case 4 -> r.readIntSigned();
            case 5 -> r.readSignedIntN(6);
            case 6 -> r.readLong();
            case 8 -> 0L;
            case 9 -> 1L;
            default -> 0L;
        };
    }

    private static double readDouble(SegmentReader r) {
        return Double.longBitsToDouble(r.readLong());
    }

    private static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int cmp = Integer.compare(a[i] & 0xFF, b[i] & 0xFF);
            if (cmp != 0) return cmp;
        }
        return Integer.compare(a.length, b.length);
    }
}
