package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import personal.projects.sqlite.utils.SegmentReader;

public class BTreeReader {

    private final ByteBuffer dbFile;
    private final int pageSize;

    public BTreeReader(ByteBuffer dbFile, int pageSize) {
        this.dbFile = dbFile;
        this.pageSize = pageSize;
    }

    public List<Row> readTable(int rootPageNumber) {
        List<Row> rows = new ArrayList<>();
        parsePage(rootPageNumber, rows);
        return rows;
    }

    /**
     * Collects every page number in the tree rooted at {@code root}, including the
     * root page and all leaf/interior pages. Used by {@code DROP TABLE/INDEX} to
     * recycle the pages of a dropped tree.
     */
    public Set<Integer> allPageNumbers(int root) {
        Set<Integer> pages = new HashSet<>();
        collectPages(root, pages);
        return pages;
    }

    private void collectPages(int pageNo, Set<Integer> pages) {
        if (!pages.add(pageNo)) {
            return;   // already seen (guards against a cyclic tree)
        }
        PageType type = pageType(pageNo);
        if (type == PageType.INTERIOR_TABLE || type == PageType.INTERIOR_INDEX) {
            SegmentReader r = new SegmentReader(pageSlice(pageStart(pageNo)));
            for (int off : cellPointers(pageNo, headerLen(type))) {
                r.goTo(off);
                collectPages(r.readInt(), pages);   // first child pointer of the cell
            }
            // The right-most child (header offset + 8) is not covered by the cell loop.
            collectPages(rightMostChild(pageNo), pages);
        }
    }

    private void parsePage(int pageNumber, List<Row> rows) {
        // Page 1 is special: the B-Tree header starts at offset 100
        int btreeHeaderOffset = (pageNumber == 1) ? 100 : 0;
        long pageStart = (long) (pageNumber - 1) * pageSize;

        // Wrap the page slice in our high-performance reader
        SegmentReader reader = new SegmentReader(pageSlice(pageStart));
        reader.goTo(btreeHeaderOffset);

        PageType pageType = PageType.fromByte((byte) reader.readByte());
        reader.goTo(btreeHeaderOffset + 3); // Skip freeblock to reach numCells
        int numCells = reader.readShort();

        if (pageType == PageType.INTERIOR_TABLE || pageType == PageType.INTERIOR_INDEX) {
            // Interior page
            for (int i = 0; i < numCells; i++) {
                reader.goTo(btreeHeaderOffset + 12 + i * 2);
                int cellOffset = reader.readShort();
                reader.goTo(cellOffset);
                int childPage = reader.readInt();
                parsePage(childPage, rows);
            }
            // The right-most child pointer (offset header + 8) is not covered by the cell loop.
            reader.goTo(btreeHeaderOffset + 8);
            parsePage(reader.readInt(), rows);
        } else if (pageType == PageType.LEAF_TABLE) {
            // Table leaf page
            for (int i = 0; i < numCells; i++) {
                reader.goTo(btreeHeaderOffset + 8 + i * 2);
                int cellOffset = reader.readShort();
                reader.goTo(cellOffset);

                long payloadSize = reader.readVarInt();
                long rowId = reader.readVarInt();

                int payloadStart = (int) reader.getOffset();
                int headerSize = (int) reader.readVarInt();
                int headerEnd = payloadStart + headerSize;

                List<Integer> serialTypes = new ArrayList<>();
                while (reader.getOffset() < headerEnd) {
                    serialTypes.add((int) reader.readVarInt());
                }

                List<Object> values = new ArrayList<>();
                for (int serialType : serialTypes) {
                    int size = getSerialTypeSize(serialType);
                    if (serialType == 0) {
                        values.add(null);
                    } else if (serialType >= 13 && serialType % 2 != 0) {
                        values.add(new String(reader.readNBytes(size), StandardCharsets.UTF_8));
                    } else if (serialType >= 12 && serialType % 2 == 0) {
                byte[] blobData = reader.readNBytes(size);
                values.add(blobData);
                    } else {
                        // Numeric types
                        values.add(readNumeric(reader, serialType));
                    }
                }
                rows.add(new Row(rowId, values));
            }
        }
    }

    /**
     * Resolves the rowids of every index entry whose first {@code keyColumns} fields match
     * {@code keyRecord} under the given comparison operator. For {@code =} the index tree is
     * traversed with pruning (only subtrees that can contain the key are visited); for range
     * operators every live index entry is collected and filtered, so in both cases only the
     * compact index is scanned and never the whole table.
     */
    public List<Long> searchIndex(int rootPage, byte[] keyRecord, int keyColumns, String operator) {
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

    /**
     * Collects the rowids of every index entry equal to {@code key} on the first
     * {@code keyColumns}, descending only into subtrees that can physically contain
     * such an entry. Interior separators are real entries (stored once, promoted out of
     * the right child's leaf), so a separator equal to the key is itself a match, and the
     * child following it may hold further equal entries.
     */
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
            int payloadSize = (int) r.readVarInt();
            payloads.add(r.readNBytes(payloadSize));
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
            int sepLen = (int) r.readVarInt();
            cells.add(new IndexInteriorCell(childPage, r.readNBytes(sepLen)));
        }
        return cells;
    }

    /** Collects every live index entry reachable from {@code pageNo}: leaf records plus interior separators. */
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

    /** The rowid is the trailing field of every index record. */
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
            int size = getSerialTypeSize(t);
            if (t == 0 || t >= 12) {
                if (t >= 12) r.readNBytes(size);
                rowId = 0L;
            } else {
                rowId = (Number) readNumeric(r, t);
            }
        }
        return rowId.longValue();
    }

    /**
     * Fetches a single table row by rowid, descending the table b-tree the same way
     * the writer does on insert (table cells are keyed by rowid), or null when absent.
     */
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
            int payloadStart = (int) reader.getOffset();
            int headerSize = (int) reader.readVarInt();
            int headerEnd = payloadStart + headerSize;
            List<Integer> serialTypes = new ArrayList<>();
            while (reader.getOffset() < headerEnd) {
                serialTypes.add((int) reader.readVarInt());
            }
            List<Object> values = new ArrayList<>();
            for (int serialType : serialTypes) {
                int size = getSerialTypeSize(serialType);
                if (serialType == 0) {
                    values.add(null);
                } else if (serialType >= 13 && serialType % 2 != 0) {
                    values.add(new String(reader.readNBytes(size), StandardCharsets.UTF_8));
                } else if (serialType >= 12 && serialType % 2 == 0) {
                    values.add(reader.readNBytes(size));
                } else {
                    values.add(readNumeric(reader, serialType));
                }
            }
            rows.add(new Row(rowId, values));
        }
        return rows;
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

    private static int getSerialTypeSize(int type) {
        return switch (type) {
            case 0, 8, 9 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 3;
            case 4 -> 4;
            case 5 -> 6;
            case 6, 7 -> 8;
            default -> {
                if (type >= 12 && type % 2 == 0) yield (type - 12) / 2;
                if (type >= 13) yield (type - 13) / 2;
                throw new IllegalArgumentException("Unknown serial type: " + type);
            }
        };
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
            default -> 0L; // Reserved or unexpected; treat as zero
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
