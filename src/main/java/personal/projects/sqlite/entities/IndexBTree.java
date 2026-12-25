package personal.projects.sqlite.entities;

import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.utils.SegmentReader;

/** Index B-tree writes: key insert via collect-sort-rebuild, and root creation. */
final class IndexBTree {

    private final Database database;
    private final PageAccess pages;

    IndexBTree(Database database, PageAccess pages) {
        this.database = database;
        this.pages = pages;
    }

    int createRoot() {
        int pageNo = database.allocatePage();
        rewriteIndexLeaf(pageNo, List.of());
        return pageNo;
    }

    boolean indexHasKeyPrefix(int rootPage, List<Object> keyValues) {
        byte[] key = RecordCodec.encodeRecord(keyValues);
        int keyColumns = RecordCodec.countSerialTypes(key);
        List<byte[]> records = new ArrayList<>();
        collectIndexRecords(rootPage, records);
        for (byte[] rec : records) {
            if (RecordCodec.compareRecords(rec, key, keyColumns) == 0) return true;
        }
        return false;
    }

    void insertIndexKey(int rootPage, List<Object> keyValues, long rowId) {
        List<Object> fullKey = new ArrayList<>(keyValues);
        fullKey.add(rowId);
        byte[] newRecord = RecordCodec.encodeRecord(fullKey);
        ensureIndexPayloadFits(newRecord);

        List<byte[]> records = new ArrayList<>();
        collectIndexRecords(rootPage, records);
        records.add(newRecord);
        records.sort(RecordCodec::compareRecords);

        rebuildIndex(rootPage, records);
        database.bumpChangeCounter();
    }

    void rebuildFromRows(int indexRootPage, List<BTreeReader.Row> rows,
                         List<String> indexColumns, List<String> tableColumns) {
        List<byte[]> records = new ArrayList<>();
        for (BTreeReader.Row row : rows) {
            List<Object> fullKey = new ArrayList<>();
            for (String col : indexColumns) {
                if ("rowid".equalsIgnoreCase(col)) {
                    fullKey.add(row.rowId());
                    continue;
                }
                int idx = indexOfColumn(tableColumns, col);
                fullKey.add(idx >= 0 && idx < row.columns().size() ? row.columns().get(idx) : null);
            }
            fullKey.add(row.rowId());
            byte[] record = RecordCodec.encodeRecord(fullKey);
            ensureIndexPayloadFits(record);
            records.add(record);
        }
        records.sort(RecordCodec::compareRecords);
        rebuildIndex(indexRootPage, records);
        database.bumpChangeCounter();
    }

    private record IndexEntry(int page, byte[] separator) {}

    private void ensureIndexPayloadFits(byte[] payload) {
        int usable = pages.pageSize() - (pages.buf().get(20) & 0xFF);
        int maxLocal = ((usable - 12) * 64 / 255) - 23;
        if (payload.length > maxLocal) {
            throw new IllegalArgumentException(
                    "Index record payload is too large for this database page size (" + payload.length
                            + " bytes > " + maxLocal + " bytes max local for an index page; "
                            + "overflow pages are not supported)");
        }
    }

    private static int indexOfColumn(List<String> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    private void collectIndexRecords(int pageNo, List<byte[]> out) {
        PageType type = pages.pageType(pageNo);
        if (type == PageType.LEAF_INDEX) {
            List<Integer> pointers = pages.cellPointers(pageNo, pages.headerLen(PageType.LEAF_INDEX));
            for (int off : pointers) {
                SegmentReader r = new SegmentReader(pages.pageSlice(pageNo));
                r.goTo(off);
                int payloadSize = (int) r.readVarInt();
                out.add(r.readNBytes(payloadSize));
            }
            return;
        }
        if (type == PageType.INTERIOR_INDEX) {
            List<Integer> pointers = pages.cellPointers(pageNo, pages.headerLen(PageType.INTERIOR_INDEX));
            for (int off : pointers) {
                SegmentReader r = new SegmentReader(pages.pageSlice(pageNo));
                r.goTo(off);
                int childPage = r.readInt();
                int keyLen = (int) r.readVarInt();
                out.add(r.readNBytes(keyLen));
                collectIndexRecords(childPage, out);
            }
            collectIndexRecords(pages.rightMostChild(pageNo), out);
            return;
        }
        throw new IllegalStateException("Unexpected page type " + type + " on index page " + pageNo);
    }

    private void rebuildIndex(int rootPage, List<byte[]> records) {
        List<Integer> pool = new ArrayList<>();
        collectIndexPages(rootPage, pool);
        int buildRoot = buildNode(pool, records);
        if (buildRoot != rootPage) {
            throw new IllegalStateException("Index rebuild lost its root page");
        }
    }

    private int buildNode(List<Integer> pool, List<byte[]> records) {
        int myPage = takePage(pool);
        if (recordsFitOneLeaf(records)) {
            rewriteIndexLeaf(myPage, records);
            return myPage;
        }
        List<List<byte[]>> leafGroups = new ArrayList<>();
        List<byte[]> seps = new ArrayList<>();
        partitionLeafGroups(records, leafGroups, seps);
        List<IndexEntry> children = new ArrayList<>();
        for (int i = 0; i < leafGroups.size(); i++) {
            int leafPage = buildNode(pool, leafGroups.get(i));
            byte[] sep = i < seps.size() ? seps.get(i) : null;
            children.add(new IndexEntry(leafPage, sep));
        }
        return buildInteriorLevel(pool, children, myPage);
    }

    private int buildInteriorLevel(List<Integer> pool, List<IndexEntry> children, int topPage) {
        if (partitionIntoInteriors(children).size() == 1) {
            rewriteIndexInterior(topPage, children);
            return topPage;
        }
        List<List<IndexEntry>> groups = partitionIntoInteriors(children);
        List<IndexEntry> next = new ArrayList<>();
        for (List<IndexEntry> group : groups) {
            int nodePage = takePage(pool);
            rewriteIndexInterior(nodePage, group);
            next.add(new IndexEntry(nodePage, group.get(group.size() - 1).separator()));
        }
        return buildInteriorLevel(pool, next, topPage);
    }

    private void partitionLeafGroups(List<byte[]> records, List<List<byte[]>> groups, List<byte[]> seps) {
        int i = 0;
        int n = records.size();
        while (i < n) {
            List<byte[]> group = new ArrayList<>();
            long used = pages.headerLen(PageType.LEAF_INDEX);
            while (i < n) {
                byte[] r = records.get(i);
                long cellSize = RecordCodec.varintLen(r.length) + r.length;
                if (cellSize + 2 + used > pages.pageSize() && !group.isEmpty()) {
                    if (i == n - 1) {
                        byte[] lastCell = group.remove(group.size() - 1);
                        seps.add(lastCell);
                    } else {
                        seps.add(records.get(i));
                        i++;
                    }
                    break;
                }
                group.add(r);
                used += cellSize + 2;
                i++;
            }
            groups.add(group);
        }
    }

    private boolean recordsFitOneLeaf(List<byte[]> records) {
        long used = pages.headerLen(PageType.LEAF_INDEX);
        for (byte[] r : records) {
            long cellSize = RecordCodec.varintLen(r.length) + r.length;
            if (used > pages.headerLen(PageType.LEAF_INDEX) && cellSize + 2 + used > pages.pageSize()) return false;
            used += cellSize + 2;
        }
        return true;
    }

    private List<List<IndexEntry>> partitionIntoInteriors(List<IndexEntry> children) {
        List<List<IndexEntry>> groups = new ArrayList<>();
        List<IndexEntry> current = new ArrayList<>();
        long used = pages.headerLen(PageType.INTERIOR_INDEX);
        for (int k = 0; k < children.size(); k++) {
            IndexEntry child = children.get(k);
            boolean isLast = k == children.size() - 1;
            long cellSize = isLast ? 0 : 4 + RecordCodec.varintLen(child.separator().length) + child.separator().length;
            long add = isLast ? 0 : cellSize + 2;
            if (!current.isEmpty() && used + add > pages.pageSize()) {
                groups.add(current);
                current = new ArrayList<>();
                used = pages.headerLen(PageType.INTERIOR_INDEX);
            }
            current.add(child);
            used += add;
        }
        if (!current.isEmpty()) groups.add(current);
        if (groups.isEmpty()) groups.add(new ArrayList<>());
        return groups;
    }

    private void collectIndexPages(int pageNo, List<Integer> out) {
        out.add(pageNo);
        PageType type = pages.pageType(pageNo);
        if (type == PageType.LEAF_INDEX) return;
        if (type != PageType.INTERIOR_INDEX) throw new IllegalStateException("Unexpected index page type " + type);
        List<Integer> pointers = pages.cellPointers(pageNo, pages.headerLen(PageType.INTERIOR_INDEX));
        for (int off : pointers) {
            SegmentReader r = new SegmentReader(pages.pageSlice(pageNo));
            r.goTo(off);
            collectIndexPages(r.readInt(), out);
        }
        collectIndexPages(pages.rightMostChild(pageNo), out);
    }

    private int takePage(List<Integer> pool) {
        if (!pool.isEmpty()) return pool.remove(0);
        return database.allocatePage();
    }

    private void rewriteIndexLeaf(int pageNo, List<byte[]> records) {
        pages.zeroPageContent(pageNo);
        int hdr = pages.btreeHeaderOffset(pageNo);
        int pageStart = (int) pages.pageStart(pageNo);
        pages.buf().put(pageStart + hdr, (byte) PageType.LEAF_INDEX.code);
        pages.buf().putShort(pageStart + hdr + 3, (short) records.size());
        int cs = pages.pageSize();
        int base = pageStart + hdr + pages.headerLen(PageType.LEAF_INDEX);
        for (int i = 0; i < records.size(); i++) {
            byte[] rec = records.get(i);
            byte[] sizeVar = RecordCodec.encodeVarInt(rec.length);
            byte[] cell = new byte[sizeVar.length + rec.length];
            int p = 0;
            for (byte b : sizeVar) cell[p++] = b;
            for (byte b : rec) cell[p++] = b;
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) pages.buf().put(pageStart + off + j, cell[j]);
            pages.buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        pages.buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    private void rewriteIndexInterior(int pageNo, List<IndexEntry> children) {
        pages.zeroPageContent(pageNo);
        int hdr = pages.btreeHeaderOffset(pageNo);
        int numCells = children.size() - 1;
        int pageStart = (int) pages.pageStart(pageNo);
        pages.buf().put(pageStart + hdr, (byte) PageType.INTERIOR_INDEX.code);
        pages.buf().putShort(pageStart + hdr + 3, (short) numCells);
        pages.buf().putInt(pageStart + hdr + 8, children.get(children.size() - 1).page());
        int cs = pages.pageSize();
        int base = pageStart + hdr + pages.headerLen(PageType.INTERIOR_INDEX);
        for (int i = 0; i < numCells; i++) {
            IndexEntry child = children.get(i);
            byte[] sep = child.separator();
            byte[] keyVar = RecordCodec.encodeVarInt(sep.length);
            byte[] cell = new byte[4 + keyVar.length + sep.length];
            int p = 0;
            cell[p++] = (byte) (child.page() >>> 24);
            cell[p++] = (byte) (child.page() >>> 16);
            cell[p++] = (byte) (child.page() >>> 8);
            cell[p++] = (byte) child.page();
            for (byte b : keyVar) cell[p++] = b;
            for (byte b : sep) cell[p++] = b;
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) pages.buf().put(pageStart + off + j, cell[j]);
            pages.buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        pages.buf().putShort(pageStart + hdr + 5, (short) cs);
    }
}
