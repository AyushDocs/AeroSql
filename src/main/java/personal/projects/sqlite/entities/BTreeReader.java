package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import lombok.RequiredArgsConstructor;
import personal.projects.sqlite.exceptions.DatabaseCorruptionException;
import personal.projects.sqlite.utils.SegmentReader;

@RequiredArgsConstructor
public class BTreeReader {

    private final ByteBuffer dbFile;
    private final int pageSize;

    public List<Row> readTable(int rootPageNumber) {
        ensureNoAutoVacuum();
        PageType rootType = pageType(rootPageNumber);
        if (rootType == PageType.LEAF_INDEX || rootType == PageType.INTERIOR_INDEX) {
            throw new personal.projects.sqlite.exceptions.UnsupportedFeatureException(
                    "WITHOUT ROWID tables are not supported (root page " + rootPageNumber + " is an index b-tree)");
        }
        List<Row> rows = new ArrayList<>();
        parsePage(rootPageNumber, rows, new HashSet<>(), row -> true, new int[]{Integer.MAX_VALUE});
        return rows;
    }

    /**
     * Scan a table in rowid order, collecting only rows accepted by {@code keep},
     * stopping early once {@code maxMatches} rows are collected. Used to push
     * LIMIT/OFFSET windows into the scan when no sorting is required, instead of
     * materialising the whole table.
     */
    public List<Row> readTableMatching(int rootPageNumber, java.util.function.Predicate<Row> keep, int maxMatches) {
        ensureNoAutoVacuum();
        PageType rootType = pageType(rootPageNumber);
        if (rootType == PageType.LEAF_INDEX || rootType == PageType.INTERIOR_INDEX) {
            throw new personal.projects.sqlite.exceptions.UnsupportedFeatureException(
                    "WITHOUT ROWID tables are not supported (root page " + rootPageNumber + " is an index b-tree)");
        }
        List<Row> rows = new ArrayList<>();
        if (maxMatches > 0) {
            parsePage(rootPageNumber, rows, new HashSet<>(), keep, new int[]{maxMatches});
        }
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
                int child = checkedInt(r, off, pageNo, "interior table cell");
                long keyRowId = checkedVarInt(r, pageSize, pageNo, "interior table cell");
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
                collectPages(checkedInt(r, off, pageNo, "interior cell"), pages);
            }
            collectPages(rightMostChild(pageNo), pages);
        }
    }

    private void parsePage(int pageNumber, List<Row> rows, Set<Integer> seen,
                           java.util.function.Predicate<Row> keep, int[] remaining) {
        if (remaining[0] <= 0) return;
        if (!seen.add(pageNumber)) {
            throw new DatabaseCorruptionException(pageNumber, "cycle in table b-tree");
        }
        int btreeHeaderOffset = (pageNumber == 1) ? 100 : 0;
        long pageStart = pageStart(pageNumber);

        SegmentReader reader = new SegmentReader(pageSlice(pageStart));
        reader.goTo(btreeHeaderOffset);

        PageType pageType = PageType.fromByte((byte) reader.readByte());
        reader.goTo(btreeHeaderOffset + 3);
        int numCells = reader.readShort();

        if (pageType == PageType.INTERIOR_TABLE || pageType == PageType.INTERIOR_INDEX) {
            if (btreeHeaderOffset + 12 + numCells * 2 > pageSize) {
                throw new DatabaseCorruptionException(pageNumber, "cell pointer array out of bounds");
            }
            for (int i = 0; i < numCells; i++) {
                if (remaining[0] <= 0) return;
                reader.goTo(btreeHeaderOffset + 12 + i * 2);
                int cellOffset = reader.readShort();
                int childPage = checkedInt(reader, cellOffset, pageNumber, "interior cell");
                parsePage(childPage, rows, seen, keep, remaining);
            }
            if (remaining[0] <= 0) return;
            reader.goTo(btreeHeaderOffset + 8);
            parsePage(reader.readInt(), rows, seen, keep, remaining);
        } else if (pageType == PageType.LEAF_TABLE) {
            for (Row row : readTableLeafRows(pageNumber)) {
                if (remaining[0] <= 0) break;
                if (keep.test(row)) {
                    rows.add(row);
                    remaining[0]--;
                }
            }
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
        prunedExact(pageNo, key, keyColumns, out, new HashSet<>());
    }

    private void prunedExact(int pageNo, byte[] key, int keyColumns, List<Long> out, Set<Integer> seen) {
        if (!seen.add(pageNo)) {
            throw new DatabaseCorruptionException(pageNo, "cycle in index b-tree");
        }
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
                    prunedExact(cells.get(i).childPage(), key, keyColumns, out, seen);
                    if (c == 0) {
                        out.add(decodeRowId(sep));
                        int nextChild = i + 1 < cells.size() ? cells.get(i + 1).childPage() : rightMostChild(pageNo);
                        prunedExact(nextChild, key, keyColumns, out, seen);
                    }
                    return;
                }
            }
            prunedExact(rightMostChild(pageNo), key, keyColumns, out, seen);
            return;
        }
        throw new DatabaseCorruptionException(pageNo, "unexpected page type " + type + " on index page");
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
        SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
        for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_INDEX))) {
            if (off < 0 || off >= pageSize) {
                throw new DatabaseCorruptionException(pageNo, "index leaf cell offset out of bounds: " + off);
            }
            r.goTo(off);
            long payloadSize = checkedVarInt(r, pageSize, pageNo, "index leaf cell");
            byte[] payload = readPayload(r, payloadSize, PageType.LEAF_INDEX, pageNo, "index leaf cell");
            validateRecord(payload, pageNo, "index leaf cell");
            payloads.add(payload);
        }
        return payloads;
    }

    private record IndexInteriorCell(int childPage, byte[] separator) {}

    private List<IndexInteriorCell> indexInteriorCells(int pageNo) {
        List<IndexInteriorCell> cells = new ArrayList<>();
        SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
        for (int off : cellPointers(pageNo, headerLen(PageType.INTERIOR_INDEX))) {
            int childPage = checkedInt(r, off, pageNo, "index interior cell");
            long sepLen = checkedVarInt(r, pageSize, pageNo, "index interior cell");
            byte[] sep = readPayload(r, sepLen, PageType.INTERIOR_INDEX, pageNo, "index interior cell");
            validateRecord(sep, pageNo, "index interior cell");
            cells.add(new IndexInteriorCell(childPage, sep));
        }
        return cells;
    }

    private void collectIndexRecords(int pageNo, List<byte[]> out) {
        collectIndexRecords(pageNo, out, new HashSet<>());
    }

    private void collectIndexRecords(int pageNo, List<byte[]> out, Set<Integer> seen) {
        if (!seen.add(pageNo)) {
            throw new DatabaseCorruptionException(pageNo, "cycle in index b-tree");
        }
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_INDEX) {
            out.addAll(indexLeafPayloads(pageNo));
            return;
        }
        if (type == PageType.INTERIOR_INDEX) {
            for (IndexInteriorCell cell : indexInteriorCells(pageNo)) {
                out.add(cell.separator());
                collectIndexRecords(cell.childPage(), out, seen);
            }
            collectIndexRecords(rightMostChild(pageNo), out, seen);
            return;
        }
        throw new DatabaseCorruptionException(pageNo, "unexpected page type " + type + " on index page");
    }

    private static long decodeRowId(byte[] payload) {
        SegmentReader r = new SegmentReader(payload);
        long headerSize;
        try {
            headerSize = r.readVarInt();
        } catch (RuntimeException e) {
            throw new DatabaseCorruptionException(-1, "corrupt index record while decoding rowid");
        }
        if (headerSize < 1 || headerSize > payload.length) {
            throw new DatabaseCorruptionException(-1, "corrupt index record header size " + headerSize);
        }
        long headerEnd = headerSize;
        List<Integer> types = new ArrayList<>();
        while (r.getOffset() < headerEnd) {
            if (r.getOffset() >= headerEnd) break;
            long t;
            try {
                t = r.readVarInt();
            } catch (RuntimeException e) {
                throw new DatabaseCorruptionException(-1, "corrupt index record serial type");
            }
            types.add((int) t);
        }
        Number rowId = 0L;
        for (int t : types) {
            int size = RecordCodec.getSerialTypeSize(t);
            if (size < 0 || r.getOffset() + size > payload.length) {
                throw new DatabaseCorruptionException(-1, "corrupt index record body");
            }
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
        return readRowById(rootPage, rowId, new HashSet<>());
    }

    private Row readRowById(int rootPage, long rowId, Set<Integer> seen) {
        if (!seen.add(rootPage)) {
            throw new DatabaseCorruptionException(rootPage, "cycle in table b-tree");
        }
        PageType type = pageType(rootPage);
        if (type == PageType.LEAF_TABLE) {
            // Cells are in rowid order: scan only the rowid varints to find the
            // target cell, then decode just that cell (instead of decoding every
            // row on the leaf page).
            SegmentReader reader = new SegmentReader(pageSlice(pageStart(rootPage)));
            for (int off : cellPointers(rootPage, headerLen(PageType.LEAF_TABLE))) {
                if (off < 0 || off >= pageSize) {
                    throw new DatabaseCorruptionException(rootPage, "table leaf cell offset out of bounds: " + off);
                }
                reader.goTo(off);
                checkedVarInt(reader, pageSize, rootPage, "table leaf cell"); // payload size
                long cellRowId = checkedVarInt(reader, pageSize, rootPage, "table leaf cell");
                if (cellRowId == rowId) {
                    return decodeTableLeafCell(reader, off, rootPage);
                }
                if (cellRowId > rowId) {
                    return null;
                }
            }
            return null;
        }
        if (type == PageType.INTERIOR_TABLE) {
            int child = rightMostChild(rootPage);
            SegmentReader r = new SegmentReader(pageSlice(pageStart(rootPage)));
            for (int off : cellPointers(rootPage, headerLen(PageType.INTERIOR_TABLE))) {
                int childPage = checkedInt(r, off, rootPage, "interior table cell");
                long keyRowId = checkedVarInt(r, pageSize, rootPage, "interior table cell");
                if (rowId <= keyRowId) {
                    child = childPage;
                    break;
                }
            }
            return readRowById(child, rowId, seen);
        }
        throw new DatabaseCorruptionException(rootPage, "unexpected page type " + type + " on table page");
    }

    private List<Row> readTableLeafRows(int pageNo) {
        List<Row> rows = new ArrayList<>();
        // Reuse a single SegmentReader for the whole page instead of allocating a new one
        // (with a fresh pageSlice().duplicate()) per cell.  For a 1M-row table this avoids
        // ~1M duplicate() allocations.
        SegmentReader reader = new SegmentReader(pageSlice(pageStart(pageNo)));
        int headerLen = headerLen(PageType.LEAF_TABLE);
        for (int off : cellPointers(pageNo, headerLen)) {
            if (off < 0 || off >= pageSize) {
                throw new DatabaseCorruptionException(pageNo, "table leaf cell offset out of bounds: " + off);
            }
            rows.add(decodeTableLeafCell(reader, off, pageNo));
        }
        return rows;
    }

    private Row decodeTableLeafCell(SegmentReader reader, int off, int pageNo) {
            reader.goTo(off);
            long payloadSize = checkedVarInt(reader, pageSize, pageNo, "table leaf cell");
            long rowId = checkedVarInt(reader, pageSize, pageNo, "table leaf cell");
            byte[] payload = readPayload(reader, payloadSize, PageType.LEAF_TABLE, pageNo,
                    "table leaf rowid " + rowId);

            SegmentReader pr = new SegmentReader(payload);
            long headerSize = checkedVarInt(pr, payload.length, pageNo, "table leaf record");
            if (headerSize < 1 || headerSize > payload.length) {
                throw new DatabaseCorruptionException(pageNo,
                        "table leaf record header size out of bounds for rowid " + rowId);
            }
            long headerEnd = headerSize;
            List<Integer> serialTypes = new ArrayList<>();
            while (pr.getOffset() < headerEnd) {
                serialTypes.add((int) checkedVarInt(pr, headerEnd, pageNo, "table leaf record"));
            }
            List<Object> values = new ArrayList<>();
            for (int serialType : serialTypes) {
                int size = RecordCodec.getSerialTypeSize(serialType);
                if (size < 0 || pr.getOffset() + size > payload.length) {
                    throw new DatabaseCorruptionException(pageNo,
                            "table leaf record body out of bounds for rowid " + rowId);
                }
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
            return new Row(rowId, values);
    }

    /** Bounds-checked int read at a page-relative offset. */
    private int checkedInt(SegmentReader reader, int offset, int pageNo, String ctx) {
        if (offset < 0 || offset + 4 > pageSize) {
            throw new DatabaseCorruptionException(pageNo, ctx + " out of bounds at offset " + offset);
        }
        reader.goTo(offset);
        return reader.readInt();
    }

    private long checkedVarInt(SegmentReader reader, long limit, int pageNo, String ctx) {
        long result = 0;
        for (int i = 0; i < 8; i++) {
            if (reader.getOffset() >= limit) {
                throw new DatabaseCorruptionException(pageNo, ctx + ": varint out of bounds");
            }
            int b = reader.readByte();
            result = (result << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) return result;
        }
        if (reader.getOffset() >= limit) {
            throw new DatabaseCorruptionException(pageNo, ctx + ": varint out of bounds");
        }
        return (result << 8) | reader.readByte();
    }

    private void validateRecord(byte[] payload, int pageNo, String ctx) {
        if (payload.length == 0) {
            throw new DatabaseCorruptionException(pageNo, ctx + ": empty record");
        }
        SegmentReader r = new SegmentReader(payload);
        long headerSize = checkedVarInt(r, payload.length, pageNo, ctx);
        if (headerSize < 1 || headerSize > payload.length) {
            throw new DatabaseCorruptionException(pageNo, ctx + ": record header size out of bounds");
        }
        long headerEnd = headerSize;
        long body = 0;
        while (r.getOffset() < headerEnd) {
            int t = (int) checkedVarInt(r, headerEnd, pageNo, ctx);
            int sz = RecordCodec.getSerialTypeSize(t);
            if (sz < 0) {
                throw new DatabaseCorruptionException(pageNo, ctx + ": invalid serial type " + t);
            }
            body += sz;
        }
        if (headerEnd + body > payload.length) {
            throw new DatabaseCorruptionException(pageNo, ctx + ": record body out of bounds");
        }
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
            throw new DatabaseCorruptionException(1,
                    "auto-vacuum/incremental-vacuum databases are not supported (pointer-map pages cannot be read safely)");
        }
    }

    private int pageCount() {
        return dbFile.getInt(28);
    }

    private byte[] readPayload(SegmentReader reader, long payloadSize, PageType type, int pageNo, String context) {
        if (payloadSize < 0 || payloadSize > dbFile.capacity()) {
            throw new DatabaseCorruptionException(pageNo,
                    context + ": invalid payload size " + payloadSize);
        }
        int local = localPayloadSize(payloadSize, type);
        long localEnd = reader.getOffset() + local + (payloadSize > local ? 4 : 0);
        if (localEnd > pageSize) {
            throw new DatabaseCorruptionException(pageNo,
                    context + ": local payload overflows page");
        }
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
                throw new DatabaseCorruptionException(pageNo,
                        context + ": invalid overflow page number " + current);
            }
            if (!seen.add(current)) {
                throw new DatabaseCorruptionException(current,
                        context + ": overflow page cycle");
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
            throw new DatabaseCorruptionException(pageNo,
                    context + ": overflow chain longer than payload size (next overflow page " + current + ")");
        }
        return out;
    }

    private int checkedPageBase(int pageNo) {
        long start = pageStart(pageNo);
        if (pageNo < 1 || start < 0 || start + pageSize > dbFile.capacity()) {
            throw new DatabaseCorruptionException(pageNo, "page number out of range");
        }
        return (int) start;
    }

    private PageType pageType(int pageNo) {
        return PageType.fromByte(dbFile.get(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo)));
    }

    private int numCells(int pageNo) {
        return dbFile.getShort(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo) + 3) & 0xFFFF;
    }

    private int rightMostChild(int pageNo) {
        return dbFile.getInt(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo) + 8);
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
        int hdrOff = btreeHeaderOffset(pageNo);
        int n = numCells(pageNo);
        if (hdrOff + headerLen + n * 2 > pageSize) {
            throw new DatabaseCorruptionException(pageNo, "cell pointer array out of bounds");
        }
        List<Integer> pointers = new ArrayList<>();
        int base = checkedPageBase(pageNo) + hdrOff + headerLen;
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
        if (start < 0 || start + pageSize > dbFile.capacity()) {
            long pg = start < 0 ? -1 : start / Math.max(1, pageSize) + 1;
            throw new DatabaseCorruptionException(pg, "page offset out of range");
        }
        ByteBuffer view = dbFile.duplicate();
        view.order(bigEndian);
        view.position((int) start).limit((int) (start + pageSize));
        return view.slice();
    }

    public record Row(long rowId, List<Object> columns) {}
}
