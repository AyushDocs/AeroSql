package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import lombok.RequiredArgsConstructor;
import personal.projects.sqlite.utils.SegmentReader;

@RequiredArgsConstructor
public class BTreeReader {

    private final ByteBuffer dbFile;
    private final int pageSize;

    public List<Row> readTable(int rootPageNumber) {
        ensureNoAutoVacuum();
        List<Row> rows = new ArrayList<>();
        parsePage(rootPageNumber, rows);
        return rows;
    }

    public String describe(int rootPage) {
        StringBuilder sb = new StringBuilder();
        describePage(rootPage, 0, new HashSet<>(), sb);
        return sb.toString().trim();
    }

    private void describePage(int pageNo, int depth, Set<Integer> seen, StringBuilder sb) {
        String indent = "  ".repeat(depth);
        PageType type = pageType(pageNo);
        sb.append(indent).append("Page ").append(pageNo)
                .append(" [").append(type).append("] cells=").append(numCells(pageNo));
        if (type == PageType.INTERIOR_TABLE || type == PageType.INTERIOR_INDEX) {
            sb.append(" rightmost=").append(rightMostChild(pageNo));
        }
        sb.append("\n");
        if (!seen.add(pageNo)) {
            return;
        }
        if (type == PageType.INTERIOR_TABLE) {
            for (int off : cellPointers(pageNo, headerLen(type))) {
                SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
                r.goTo(off);
                int child = r.readInt();
                long keyRowId = r.readVarInt();
                sb.append(indent).append("  cell key=rowid=").append(keyRowId)
                        .append(" -> page ").append(child).append("\n");
                describePage(child, depth + 1, seen, sb);
            }
            describePage(rightMostChild(pageNo), depth + 1, seen, sb);
        } else if (type == PageType.INTERIOR_INDEX) {
            for (IndexInteriorCell cell : indexInteriorCells(pageNo)) {
                sb.append(indent).append("  cell -> page ").append(cell.childPage()).append("\n");
                describePage(cell.childPage(), depth + 1, seen, sb);
            }
            describePage(rightMostChild(pageNo), depth + 1, seen, sb);
        } else if (type == PageType.LEAF_TABLE) {
            for (Row row : readTableLeafRows(pageNo)) {
                sb.append(indent).append("  rowid=").append(row.rowId())
                        .append(" columns=").append(row.columns()).append("\n");
            }
        } else if (type == PageType.LEAF_INDEX) {
            for (byte[] payload : indexLeafPayloads(pageNo)) {
                sb.append(indent).append("  record rowid=").append(decodeRowId(payload)).append("\n");
            }
        }
    }

    public Set<Integer> allPageNumbers(int root) {
        Set<Integer> pages = new HashSet<>();
        collectPages(root, pages);
        return pages;
    }

    private void collectPages(int pageNo, Set<Integer> pages) {
        if (!pages.add(pageNo)) {
            return;
        }
        PageType type = pageType(pageNo);
        if (type == PageType.INTERIOR_TABLE || type == PageType.INTERIOR_INDEX) {
            SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
            for (int off : cellPointers(pageNo, headerLen(type))) {
                r.goTo(off);
                collectPages(r.readInt(), pages);
            }
            collectPages(rightMostChild(pageNo), pages);
        }
    }

    private void parsePage(int pageNumber, List<Row> rows) {
        int btreeHeaderOffset = (pageNumber == 1) ? 100 : 0;
        long pageStart = (long) (pageNumber - 1) * pageSize;

        SegmentReader reader = new SegmentReader(pageSlice(pageStart));
        reader.goTo(btreeHeaderOffset);

        PageType pageType = PageType.fromByte((byte) reader.readByte());
        reader.goTo(btreeHeaderOffset + 3);
        int numCells = reader.readShort();

        if (pageType == PageType.INTERIOR_TABLE || pageType == PageType.INTERIOR_INDEX) {
            for (int i = 0; i < numCells; i++) {
                reader.goTo(btreeHeaderOffset + 12 + i * 2);
                int cellOffset = reader.readShort();
                reader.goTo(cellOffset);
                int childPage = reader.readInt();
                parsePage(childPage, rows);
            }
            reader.goTo(btreeHeaderOffset + 8);
            parsePage(reader.readInt(), rows);
        } else if (pageType == PageType.LEAF_TABLE) {
            rows.addAll(readTableLeafRows(pageNumber));
        }
    }

    public List<Long> searchIndex(int rootPage, byte[] keyRecord, int keyColumns, String operator) {
        ensureNoAutoVacuum();
        List<Long> rowIds = new ArrayList<>();
        if ("=".equals(operator)) {
            prunedExact(rootPage, keyRecord, keyColumns, rowIds);
        } else {
            List<byte[]> payloads = new ArrayList<>();
            collectIndexRecords(rootPage, payloads);
            for (byte[] p : payloads) {
                if (matches(operator, BTreeWriter.compareRecords(p, keyRecord, keyColumns))) {
                    rowIds.add(decodeRowId(p));
                }
            }
        }
        return rowIds;
    }

    private void prunedExact(int pageNo, byte[] key, int keyColumns, List<Long> out) {
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_INDEX) {
            List<byte[]> payloads = indexLeafPayloads(pageNo);
            int lo = lowerBound(payloads, key, keyColumns);
            for (int i = lo; i < payloads.size(); i++) {
                if (BTreeWriter.compareRecords(payloads.get(i), key, keyColumns) != 0) break;
                out.add(decodeRowId(payloads.get(i)));
            }
            return;
        }
        if (type == PageType.INTERIOR_INDEX) {
            List<IndexInteriorCell> cells = indexInteriorCells(pageNo);
            for (int i = 0; i < cells.size(); i++) {
                byte[] sep = cells.get(i).separator();
                int c = BTreeWriter.compareRecords(sep, key, keyColumns);
                if (c >= 0) {
                    prunedExact(cells.get(i).childPage(), key, keyColumns, out);
                    if (c == 0) {
                        out.add(decodeRowId(sep));
                        int nextChild = i + 1 < cells.size() ? cells.get(i + 1).childPage() : rightMostChild(pageNo);
                        prunedExact(nextChild, key, keyColumns, out);
                    }
                    return;
                }
            }
            prunedExact(rightMostChild(pageNo), key, keyColumns, out);
            return;
        }
        throw new IllegalStateException("Unexpected page type " + type + " on index page " + pageNo);
    }

    private int lowerBound(List<byte[]> payloads, byte[] key, int keyColumns) {
        int lo = 0;
        int hi = payloads.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (BTreeWriter.compareRecords(payloads.get(mid), key, keyColumns) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static boolean matches(String operator, int cmp) {
        return switch (operator) {
            case "=" -> cmp == 0;
            case "!=", "<>" -> cmp != 0;
            case "<" -> cmp < 0;
            case "<=" -> cmp <= 0;
            case ">" -> cmp > 0;
            case ">=" -> cmp >= 0;
            default -> throw new IllegalArgumentException("Unsupported operator: " + operator);
        };
    }

    private List<byte[]> indexLeafPayloads(int pageNo) {
        List<byte[]> payloads = new ArrayList<>();
        for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_INDEX))) {
            SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
            r.goTo(off);
            long payloadSize = r.readVarInt();
            payloads.add(readPayload(r, payloadSize, PageType.LEAF_INDEX, pageNo, "index leaf cell"));
        }
        return payloads;
    }

    private record IndexInteriorCell(int childPage, byte[] separator) {}

    private List<IndexInteriorCell> indexInteriorCells(int pageNo) {
        List<IndexInteriorCell> cells = new ArrayList<>();
        for (int off : cellPointers(pageNo, headerLen(PageType.INTERIOR_INDEX))) {
            SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
            r.goTo(off);
            int childPage = r.readInt();
            long sepLen = r.readVarInt();
            byte[] sep = readPayload(r, sepLen, PageType.INTERIOR_INDEX, pageNo, "index interior cell");
            cells.add(new IndexInteriorCell(childPage, sep));
        }
        return cells;
    }

    private void collectIndexRecords(int pageNo, List<byte[]> out) {
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_INDEX) {
            out.addAll(indexLeafPayloads(pageNo));
            return;
        }
        if (type == PageType.INTERIOR_INDEX) {
            for (IndexInteriorCell cell : indexInteriorCells(pageNo)) {
                out.add(cell.separator());
                collectIndexRecords(cell.childPage(), out);
            }
            collectIndexRecords(rightMostChild(pageNo), out);
            return;
        }
        throw new IllegalStateException("Unexpected page type " + type + " on index page " + pageNo);
    }

    private static long decodeRowId(byte[] payload) {
        SegmentReader r = new SegmentReader(payload);
        int headerSize = (int) r.readVarInt();
        long headerEnd = r.getOffset() + (headerSize - 1);
        List<Integer> types = new ArrayList<>();
        while (r.getOffset() < headerEnd) {
            types.add((int) r.readVarInt());
        }
        Number rowId = 0L;
        for (int t : types) {
            int size = RecordCodec.getSerialTypeSize(t);
            if (t == 0 || t >= 12) {
                if (t >= 12) r.readNBytes(size);
                rowId = 0L;
            } else {
                rowId = (Number) readNumeric(r, t);
            }
        }
        return rowId.longValue();
    }

    public Row readRowById(int rootPage, long rowId) {
        PageType type = pageType(rootPage);
        if (type == PageType.LEAF_TABLE) {
            for (Row row : readTableLeafRows(rootPage)) {
                if (row.rowId() == rowId) return row;
            }
            return null;
        }
        if (type == PageType.INTERIOR_TABLE) {
            int child = rightMostChild(rootPage);
            for (int off : cellPointers(rootPage, headerLen(PageType.INTERIOR_TABLE))) {
                SegmentReader r = new SegmentReader(pageSlice(pageStart(rootPage)));
                r.goTo(off);
                int childPage = r.readInt();
                long keyRowId = r.readVarInt();
                if (rowId <= keyRowId) {
                    child = childPage;
                    break;
                }
            }
            return readRowById(child, rowId);
        }
        throw new IllegalStateException("Unexpected page type " + type + " on table page " + rootPage);
    }

    private List<Row> readTableLeafRows(int pageNo) {
        List<Row> rows = new ArrayList<>();
        for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_TABLE))) {
            SegmentReader reader = new SegmentReader(pageSlice(pageStart(pageNo)));
            reader.goTo(off);
            long payloadSize = reader.readVarInt();
            long rowId = reader.readVarInt();
            byte[] payload = readPayload(reader, payloadSize, PageType.LEAF_TABLE, pageNo,
                    "table leaf rowid " + rowId);

            SegmentReader pr = new SegmentReader(payload);
            int headerSize = (int) pr.readVarInt();
            long headerEnd = headerSize;
            List<Integer> serialTypes = new ArrayList<>();
            while (pr.getOffset() < headerEnd) {
                serialTypes.add((int) pr.readVarInt());
            }
            List<Object> values = new ArrayList<>();
            for (int serialType : serialTypes) {
                int size = RecordCodec.getSerialTypeSize(serialType);
                if (serialType == 0) {
                    values.add(null);
                } else if (serialType >= 13 && serialType % 2 != 0) {
                    values.add(new String(pr.readNBytes(size), StandardCharsets.UTF_8));
                } else if (serialType >= 12 && serialType % 2 == 0) {
                    values.add(pr.readNBytes(size));
                } else {
                    values.add(readNumeric(pr, serialType));
                }
            }
            rows.add(new Row(rowId, values));
        }
        return rows;
    }

    private int usableSize() {
        return pageSize - (dbFile.get(20) & 0xFF);
    }

    private int maxLocal(PageType type) {
        int u = usableSize();
        return (type == PageType.LEAF_TABLE) ? (u - 35) : (((u - 12) * 64 / 255) - 23);
    }

    private int minLocal() {
        int u = usableSize();
        return ((u - 12) * 32 / 255) - 23;
    }

    private int localPayloadSize(long payloadSize, PageType type) {
        int x = maxLocal(type);
        if (payloadSize <= x) return (int) payloadSize;
        int m = minLocal();
        int u = usableSize();
        int k = m + (int) (((payloadSize - m) % (u - 4)));
        return (k <= x) ? k : m;
    }

    private void ensureNoAutoVacuum() {
        int largestRoot = dbFile.getInt(52);
        int incrementalVacuum = dbFile.getInt(64);
        if (largestRoot != 0 || incrementalVacuum != 0) {
            throw new UnsupportedOperationException(
                    "Auto-vacuum/incremental-vacuum databases are not supported (pointer-map pages cannot be read safely)");
        }
    }

    private int pageCount() {
        return dbFile.getInt(28);
    }

    private byte[] readPayload(SegmentReader reader, long payloadSize, PageType type, int pageNo, String context) {
        int local = localPayloadSize(payloadSize, type);
        byte[] out = new byte[(int) payloadSize];
        byte[] localBytes = reader.readNBytes(local);
        System.arraycopy(localBytes, 0, out, 0, local);
        if (local == payloadSize) {
            return out;
        }
        int nextOverflow = reader.readInt();
        int copied = local;
        Set<Integer> seen = new HashSet<>();
        int current = nextOverflow;
        int remaining = (int) payloadSize - copied;
        while (remaining > 0) {
            if (current <= 0 || current > pageCount()) {
                throw new IllegalStateException("Invalid overflow page number " + current
                        + " while reading " + context + " on page " + pageNo);
            }
            if (!seen.add(current)) {
                throw new IllegalStateException("Overflow page cycle detected at page " + current
                        + " while reading " + context + " on page " + pageNo);
            }
            ByteBuffer overflow = pageSlice(pageStart(current));
            int next = overflow.getInt(0);
            int canTake = Math.min(remaining, usableSize() - 4);
            overflow.position(4);
            overflow.get(out, copied, canTake);
            copied += canTake;
            remaining -= canTake;
            current = next;
        }
        if (current != 0) {
            throw new IllegalStateException("Overflow chain is longer than payload size while reading "
                    + context + " on page " + pageNo + " (next overflow page " + current + ")");
        }
        return out;
    }

    private PageType pageType(int pageNo) {
        return PageType.fromByte(dbFile.get((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo))));
    }

    private int numCells(int pageNo) {
        return dbFile.getShort((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 3)) & 0xFFFF;
    }

    private int rightMostChild(int pageNo) {
        return dbFile.getInt((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 8));
    }

    private int btreeHeaderOffset(int pageNo) {
        return pageNo == 1 ? 100 : 0;
    }

    private int headerLen(PageType pageType) {
        return (pageType == PageType.INTERIOR_TABLE || pageType == PageType.INTERIOR_INDEX) ? 12 : 8;
    }

    private long pageStart(int pageNo) {
        return (long) (pageNo - 1) * pageSize;
    }

    private List<Integer> cellPointers(int pageNo, int headerLen) {
        List<Integer> pointers = new ArrayList<>();
        int base = (int) pageStart(pageNo) + btreeHeaderOffset(pageNo) + headerLen;
        int n = numCells(pageNo);
        for (int i = 0; i < n; i++) {
            pointers.add(dbFile.getShort(base + i * 2) & 0xFFFF);
        }
        return pointers;
    }

    private static Object readNumeric(SegmentReader reader, int type) {
        return switch (type) {
            case 1 -> (long) reader.readByteSigned();
            case 2 -> (long) reader.readShortSigned();
            case 3 -> reader.readSignedIntN(3);
            case 4 -> (long) reader.readIntSigned();
            case 5 -> reader.readSignedIntN(6);
            case 6 -> reader.readLong();
            case 7 -> Double.longBitsToDouble(reader.readLong());
            case 8 -> 0L;
            case 9 -> 1L;
            default -> 0L;
        };
    }

    private final ByteOrder bigEndian = java.nio.ByteOrder.BIG_ENDIAN;

    private ByteBuffer pageSlice(long start) {
        ByteBuffer view = dbFile.duplicate();
        view.order(bigEndian);
        view.position((int) start).limit((int) (start + pageSize));
        return view.slice();
    }

    public record Row(long rowId, List<Object> columns) {}
}
