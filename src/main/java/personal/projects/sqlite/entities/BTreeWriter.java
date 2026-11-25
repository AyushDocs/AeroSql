package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import personal.projects.sqlite.utils.SegmentReader;

/**
 * Handles writing rows to B-Tree pages.
 *
 * <p>Table b-trees are modified in place with a recursive insert that splits
 * full pages and allocates new pages from the database file. Index b-trees are
 * rebuilt from scratch on every insert so the key ordering always matches
 * SQLite's comparison rules exactly.</p>
 */
public class BTreeWriter {

    private final Database database;
    private final int pageSize;

    public BTreeWriter(Database database) {
        this.database = database;
        this.pageSize = database.pageSize;
    }

    /**
     * The buffer backing this writer. Resolved on every access so a file-growth
     * re-map performed by {@link Database#allocatePage()} is picked up mid-operation —
     * a cached buffer would silently write into the abandoned mapping.
     */
    private ByteBuffer buf() {
        return database.memoryMap;
    }

    /** Allocates a fresh page and initializes it as an empty table leaf. */
    public int createTableRoot() {
        int pageNo = database.allocatePage();
        rewriteTableLeaf(pageNo, List.of());
        return pageNo;
    }

    /** Allocates a fresh page and initializes it as an empty index leaf. */
    public int createIndexRoot() {
        int pageNo = database.allocatePage();
        rewriteIndexLeaf(pageNo, List.of());
        return pageNo;
    }

    /** Returns true when an index already contains the given column values (used for UNIQUE checks). */
    public synchronized boolean indexHasKeyPrefix(int rootPage, List<Object> keyValues) {
        byte[] key = encodeRecord(keyValues);
        int keyColumns = countSerialTypes(key);
        List<byte[]> records = new ArrayList<>();
        collectIndexRecords(rootPage, records);
        for (byte[] rec : records) {
            if (compareRecords(rec, key, keyColumns) == 0) return true;
        }
        return false;
    }

    private int countSerialTypes(byte[] record) {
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

    // ============================ TABLE b-tree ============================

    /** Inserts a row into the table rooted at {@code rootPage} and returns the assigned rowid. */
    public synchronized long insertRow(int rootPage, List<Object> values) {
        long rowId = nextRowId(rootPage);
        insertRowWithId(rootPage, rowId, values);
        return rowId;
    }

    public synchronized long nextRowId(int rootPage) {
        BTreeReader reader = new BTreeReader(buf(), pageSize);
        return reader.readTable(rootPage).stream().mapToLong(BTreeReader.Row::rowId).max().orElse(0) + 1;
    }

    public synchronized void insertRowWithId(int rootPage, long rowId, List<Object> values) {
        byte[] payload = encodeRecord(values);
        TableSplit split = insertTable(rootPage, rowId, payload);
        if (split != null) {
            splitRootAsInterior(rootPage, split);
        }
        database.bumpChangeCounter();
    }

    private record TableSplit(int newPage, long splitRowId) {}

    /** The parent-page state after folding in a child split: cells, new right-most child and the added cell. */
    private record TableInteriorUpdate(List<TableInteriorCell> cells, int rightMost, byte[] addedCell) {}

    /** Returns a split to propagate up the tree, or null when the cell was inserted without splitting. */
    private TableSplit insertTable(int pageNo, long rowId, byte[] payload) {
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_TABLE) {
            if (fitsTableLeaf(pageNo, rowId, payload)) {
                insertIntoTableLeaf(pageNo, rowId, payload);
                return null;
            }
            return splitTableLeaf(pageNo, rowId, payload);
        }
        if (type != PageType.INTERIOR_TABLE) {
            throw new IllegalStateException("Unexpected page type " + type + " on page " + pageNo);
        }
        int child = childForRowId(pageNo, rowId);
        TableSplit split = insertTable(child, rowId, payload);
        if (split == null) return null;
        TableInteriorUpdate update = tableInteriorUpdate(pageNo, child, split);
        if (fitsTableInterior(pageNo, update)) {
            applyTableInteriorUpdate(pageNo, update);
            return null;
        }
        return splitTableInterior(pageNo, update);
    }

    /** Splits a full leaf page in two, keeping the left half on the original page. */
    private TableSplit splitTableLeaf(int pageNo, long newRowId, byte[] newPayload) {
        List<TableLeafCell> cells = readTableLeafCells(pageNo);
        cells.add(new TableLeafCell(newRowId, newPayload));
        cells.sort(Comparator.comparingLong(TableLeafCell::rowId));

        int mid = cells.size() / 2;
        List<TableLeafCell> left = new ArrayList<>(cells.subList(0, mid));
        List<TableLeafCell> right = new ArrayList<>(cells.subList(mid, cells.size()));

        rewriteTableLeaf(pageNo, left);
        int newPage = database.allocatePage();
        rewriteTableLeaf(newPage, right);
        return new TableSplit(newPage, right.get(0).rowId());
    }

    /**
     * Computes how a child split is reflected in its parent. A table interior
     * cell holds the largest rowid of its left child's subtree, so the cell for
     * the splitted child keeps pointing at the left half with its key reduced to
     * {@code splitRowId - 1}, and the right half becomes a new cell inserted
     * immediately after it, keyed by the child's previous separator. When the
     * splitted child was the right-most child it is demoted to the final cell and
     * the new right half takes over the right-most pointer.
     */
    private TableInteriorUpdate tableInteriorUpdate(int pageNo, int oldChild, TableSplit split) {
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        long leftMax = split.splitRowId() - 1;
        if (oldChild == rightMostChild(pageNo)) {
            TableInteriorCell demoted = new TableInteriorCell(oldChild, leftMax);
            cells.add(demoted);
            return new TableInteriorUpdate(cells, split.newPage(), tableInteriorCellBytes(oldChild, leftMax));
        }
        int pos = 0;
        while (pos < cells.size() && cells.get(pos).childPage() != oldChild) pos++;
        if (pos == cells.size()) {
            throw new IllegalStateException("Split child page " + oldChild + " not found in interior page " + pageNo);
        }
        long oldKey = cells.get(pos).keyRowId();
        cells.set(pos, new TableInteriorCell(oldChild, leftMax));
        cells.add(pos + 1, new TableInteriorCell(split.newPage(), oldKey));
        return new TableInteriorUpdate(cells, rightMostChild(pageNo), tableInteriorCellBytes(split.newPage(), oldKey));
    }

    private void applyTableInteriorUpdate(int pageNo, TableInteriorUpdate update) {
        rewriteTableInterior(pageNo, update.cells(), update.rightMost());
    }

    /** Splits a full interior page that already includes the pending child-split update. */
    private TableSplit splitTableInterior(int pageNo, TableInteriorUpdate update) {
        List<TableInteriorCell> cells = update.cells();
        int mid = cells.size() / 2;
        List<TableInteriorCell> left = new ArrayList<>(cells.subList(0, mid));
        // cells[mid] is promoted to the left page's right-most pointer, so it must
        // NOT also be written as a cell on the right page (no duplicate child refs).
        List<TableInteriorCell> right = new ArrayList<>(cells.subList(mid + 1, cells.size()));

        int leftRightMost = cells.get(mid).childPage();
        int rightRightMost = update.rightMost();

        rewriteTableInterior(pageNo, left, leftRightMost);
        int newPage = database.allocatePage();
        rewriteTableInterior(newPage, right, rightRightMost);
        // Left page's largest rowid is held by its new right-most pointer.
        return new TableSplit(newPage, cells.get(mid).keyRowId() + 1);
    }

    /**
     * Turns the root page into an interior page after a root split. Both child
     * halves must live on fresh pages because the root page is reused for the
     * interior header/cells.
     */
    private void splitRootAsInterior(int rootPage, TableSplit split) {
        PageType type = pageType(rootPage);
        int leftPage = database.allocatePage();
        if (type == PageType.LEAF_TABLE) {
            rewriteTableLeaf(leftPage, readTableLeafCells(rootPage));
        } else if (type == PageType.INTERIOR_TABLE) {
            int rm = rightMostChild(rootPage);
            rewriteTableInterior(leftPage, readTableInteriorCells(rootPage), rm);
        } else {
            throw new IllegalStateException("Cannot split root of page type " + type);
        }
        rewriteTableInterior(rootPage, List.of(new TableInteriorCell(leftPage, split.splitRowId() - 1)), split.newPage());
    }

    private int childForRowId(int pageNo, long rowId) {
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        for (TableInteriorCell cell : cells) {
            if (rowId <= cell.keyRowId()) return cell.childPage();
        }
        return rightMostChild(pageNo);
    }

    private void insertIntoTableLeaf(int pageNo, long rowId, byte[] payload) {
        int pos = insertionPosTableLeaf(pageNo, rowId);
        byte[] cell = tableLeafCellBytes(rowId, payload);
        insertCellAt(pageNo, pos, cell);
    }

    private boolean fitsTableLeaf(int pageNo, long rowId, byte[] payload) {
        return fitsCell(pageNo, headerLen(PageType.LEAF_TABLE), tableLeafCellBytes(rowId, payload).length);
    }

    private boolean fitsTableInterior(int pageNo, TableInteriorUpdate update) {
        return fitsCell(pageNo, headerLen(PageType.INTERIOR_TABLE), update.addedCell().length);
    }

    // ============================ Row deletion and replacement ============================

    /**
     * Removes the rows with the given rowids from the table b-tree, in place: each row's
     * leaf drops its cell and is rewritten. Interior separator keys may reference a removed
     * rowid; they remain valid conservative bounds (left-child rowids stay &le; key, and
     * right-child rowids stay &gt; key), so search routing is unaffected.
     *
     * @return how many rows were actually found and removed
     */
    public synchronized int deleteRows(int rootPage, Set<Long> rowIds) {
        if (rowIds.isEmpty()) return 0;
        Map<Integer, List<Long>> byLeaf = new HashMap<>();
        for (long rowId : rowIds) {
            byLeaf.computeIfAbsent(leafPageForRow(rootPage, rowId), k -> new ArrayList<>()).add(rowId);
        }
        int removed = 0;
        for (Map.Entry<Integer, List<Long>> entry : byLeaf.entrySet()) {
            int leaf = entry.getKey();
            Set<Long> ids = new HashSet<>(entry.getValue());
            List<TableLeafCell> cells = readTableLeafCells(leaf);
            int before = cells.size();
            cells.removeIf(cell -> ids.contains(cell.rowId()));
            removed += before - cells.size();
            rewriteTableLeaf(leaf, cells);
        }
        if (removed > 0) database.bumpChangeCounter();
        return removed;
    }

    /**
     * Replaces an existing row's values under the same rowid. The new payload is rewritten
     * into the row's leaf when it still fits; otherwise the old cell is dropped and the row
     * is re-inserted through the normal path, which splits pages as needed.
     *
     * @throws IllegalStateException if the rowid is not present in the table
     */
    public synchronized void replaceRow(int rootPage, long rowId, List<Object> newValues) {
        int leaf = leafPageForRow(rootPage, rowId);
        List<TableLeafCell> cells = readTableLeafCells(leaf);
        int idx = -1;
        for (int i = 0; i < cells.size(); i++) {
            if (cells.get(i).rowId() == rowId) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            throw new IllegalStateException("Row " + rowId + " not found under root page " + rootPage);
        }

        byte[] newPayload = encodeRecord(newValues);
        List<TableLeafCell> rewritten = new ArrayList<>(cells);
        rewritten.set(idx, new TableLeafCell(rowId, newPayload));
        if (fitsRewrittenLeaf(leaf, rewritten)) {
            rewriteTableLeaf(leaf, rewritten);
            database.bumpChangeCounter();
            return;
        }
        // The new payload does not fit this leaf: drop the old cell first, then re-insert
        // through the split path so the b-tree stays balanced.
        List<TableLeafCell> without = new ArrayList<>(cells);
        without.remove(idx);
        rewriteTableLeaf(leaf, without);
        TableSplit split = insertTable(rootPage, rowId, newPayload);
        if (split != null) {
            splitRootAsInterior(rootPage, split);
        }
        database.bumpChangeCounter();
    }

    /**
     * Puts the tree rooted at {@code rootPage} on the database's free-page set so
     * {@link Database#allocatePage()} reuses those pages instead of growing the file.
     * Only {@code DROP TABLE/INDEX} uses this today.
     */
    public synchronized void freeTree(int rootPage) {
        BTreeReader reader = new BTreeReader(buf(), pageSize);
        database.freePages().addAll(reader.allPageNumbers(rootPage));
        database.bumpChangeCounter();
    }

    /**
     * Rebuilds an index b-tree from index entries derived from {@code rows} — the maintenance
     * path used after UPDATE/DELETE so an index never goes stale. Reuses the pages the index
     * already owns and allocates more only when the rebuilt tree needs them.
     *
     * @param indexRootPage root page of the index b-tree (from sqlite_master)
     * @param rows          the table's rows after the modification
     * @param indexColumns  the indexed column names, in key order
     * @param tableColumns  the table's declared column names, for resolving {@code indexColumns}
     */
    public synchronized void rebuildIndexFromRows(int indexRootPage, List<BTreeReader.Row> rows,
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
            fullKey.add(row.rowId());   // the rowid is always the index key's trailing field
            records.add(encodeRecord(fullKey));
        }
        records.sort(BTreeWriter::compareRecords);
        rebuildIndex(indexRootPage, records);
        database.bumpChangeCounter();
    }

    private int leafPageForRow(int rootPage, long rowId) {
        int page = rootPage;
        while (pageType(page) == PageType.INTERIOR_TABLE) {
            page = childForRowId(page, rowId);
        }
        if (pageType(page) != PageType.LEAF_TABLE) {
            throw new IllegalStateException("Unexpected page type " + pageType(page) + " on page " + page);
        }
        return page;
    }

    /** True when rewriting {@code cells} into the leaf would pack them without overlapping the pointer array. */
    private boolean fitsRewrittenLeaf(int pageNo, List<TableLeafCell> cells) {
        long used = btreeHeaderOffset(pageNo) + headerLen(PageType.LEAF_TABLE) + 2L * cells.size();
        for (TableLeafCell cell : cells) {
            used += tableLeafCellBytes(cell.rowId(), cell.payload()).length;
        }
        return used <= pageSize;
    }

    private static int indexOfColumn(List<String> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    // ============================ INDEX b-tree ============================

    /** Inserts an entry into a table index: the indexed column values plus the rowid as the last key field. */
    public synchronized void insertIndexKey(int rootPage, List<Object> keyValues, long rowId) {
        List<Object> fullKey = new ArrayList<>(keyValues);
        fullKey.add(rowId);
        byte[] newRecord = encodeRecord(fullKey);

        List<byte[]> records = new ArrayList<>();
        collectIndexRecords(rootPage, records);
        records.add(newRecord);
        records.sort(BTreeWriter::compareRecords);

        rebuildIndex(rootPage, records);
        database.bumpChangeCounter();
    }

    /**
     * Collects every index entry reachable from {@code pageNo}: leaf records and the boundary
     * separator records stored in interior cells (each is a real entry, stored exactly once).
     */
    private void collectIndexRecords(int pageNo, List<byte[]> out) {
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_INDEX) {
            List<Integer> pointers = cellPointers(pageNo, headerLen(PageType.LEAF_INDEX));
            for (int off : pointers) {
                SegmentReader r = new SegmentReader(pageSlice(pageNo));
                r.goTo(off);
                int payloadSize = (int) r.readVarInt();
                out.add(r.readNBytes(payloadSize));
            }
            return;
        }
        if (type == PageType.INTERIOR_INDEX) {
            List<Integer> pointers = cellPointers(pageNo, headerLen(PageType.INTERIOR_INDEX));
            for (int off : pointers) {
                SegmentReader r = new SegmentReader(pageSlice(pageNo));
                r.goTo(off);
                int childPage = r.readInt();
                int keyLen = (int) r.readVarInt();
                out.add(r.readNBytes(keyLen));
                collectIndexRecords(childPage, out);
            }
            collectIndexRecords(rightMostChild(pageNo), out);
            return;
        }
        throw new IllegalStateException("Unexpected page type " + type + " on index page " + pageNo);
    }

    /** Rebuilds the entire index b-tree so its keys stay perfectly ordered. Reuses existing page numbers. */
    private void rebuildIndex(int rootPage, List<byte[]> records) {
        List<Integer> pool = new ArrayList<>();
        collectIndexPages(rootPage, pool);
        int buildRoot = buildNode(pool, records);
        if (buildRoot != rootPage) {
            // The pool was empty (no reusable page); the built root must live at rootPage.
            throw new IllegalStateException("Index rebuild lost its root page");
        }
    }

    /**
     * Rebuilds an index subtree over {@code records} (sorted), storing each record exactly once.
     * SQLite's index b-trees store every key exactly once across the whole tree: leaf nodes hold
     * records, and interior cells hold the boundary ("separator") record between consecutive
     * children, which is removed from its child's leaf so it is never duplicated. Mirrors the
     * way SQLite promotes a cell out of a full page during a split.
     */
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

    /** Builds interior levels above {@code children}; the topmost node is written to {@code topPage}. */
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

    /**
     * Partitions sorted {@code records} into leaf groups. Between consecutive groups the record
     * immediately following the group's last cell is promoted out of the leaves to become the
     * interior separator, so it is stored exactly once and never duplicated in a leaf.
     */
    private void partitionLeafGroups(List<byte[]> records, List<List<byte[]>> groups, List<byte[]> seps) {
        int i = 0;
        int n = records.size();
        while (i < n) {
            List<byte[]> group = new ArrayList<>();
            long used = headerLen(PageType.LEAF_INDEX);
            while (i < n) {
                byte[] r = records.get(i);
                long cellSize = varintLen(r.length) + r.length;
                if (cellSize + 2 + used > pageSize && !group.isEmpty()) {
                    if (i == n - 1) {
                        // The overflowing record is the final one, so it cannot be promoted as a
                        // separator (there would be no following leaf). Instead promote the group's
                        // own last cell and let the final record form its own trailing leaf.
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
        long used = headerLen(PageType.LEAF_INDEX);
        for (byte[] r : records) {
            long cellSize = varintLen(r.length) + r.length;
            if (used > headerLen(PageType.LEAF_INDEX) && cellSize + 2 + used > pageSize) return false;
            used += cellSize + 2;
        }
        return true;
    }

    /** Partitions children into interior-node groups; the last child of each group holds the promoted separator. */
    private List<List<IndexEntry>> partitionIntoInteriors(List<IndexEntry> children) {
        List<List<IndexEntry>> groups = new ArrayList<>();
        List<IndexEntry> current = new ArrayList<>();
        long used = headerLen(PageType.INTERIOR_INDEX);
        for (int k = 0; k < children.size(); k++) {
            IndexEntry child = children.get(k);
            boolean isLast = k == children.size() - 1;
            long cellSize = isLast ? 0 : 4 + varintLen(child.separator().length) + child.separator().length;
            long add = isLast ? 0 : cellSize + 2;
            if (!current.isEmpty() && used + add > pageSize) {
                groups.add(current);
                current = new ArrayList<>();
                used = headerLen(PageType.INTERIOR_INDEX);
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
        PageType type = pageType(pageNo);
        if (type == PageType.LEAF_INDEX) return;
        if (type != PageType.INTERIOR_INDEX) throw new IllegalStateException("Unexpected index page type " + type);
        List<Integer> pointers = cellPointers(pageNo, headerLen(PageType.INTERIOR_INDEX));
        for (int off : pointers) {
            SegmentReader r = new SegmentReader(pageSlice(pageNo));
            r.goTo(off);
            collectIndexPages(r.readInt(), out);
        }
        collectIndexPages(rightMostChild(pageNo), out);
    }

    private int takePage(List<Integer> pool) {
        if (!pool.isEmpty()) return pool.remove(0);
        return database.allocatePage();
    }

    // ============================ Record encoding ============================

    /**
     * Encodes a list of values as a SQLite record: a varint header-size prefix,
     * one varint serial type per column, then the raw column bodies.
     */
    public byte[] encodeRecord(List<Object> values) {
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
                // Store raw blob
                header.addAll(toList(encodeVarInt(blob.length * 2 + 12))); // blob serial type
                body.addAll(toList(blob));
            } else {
                throw new IllegalArgumentException("Unsupported value type: " + val.getClass().getName());
            }
        }

        int headerSize = header.size() + 1; // assumes the header-size varint fits in a single byte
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

    /** Returns {serialType, byteCount} for the smallest encoding of the given integer. */
    private int[] minimalIntegerSerialType(long v) {
        if (v >= -128 && v <= 127) return new int[]{1, 1};
        if (v >= -32768 && v <= 32767) return new int[]{2, 2};
        if (v >= -8388608 && v <= 8388607) return new int[]{3, 3};
        if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return new int[]{4, 4};
        if (v >= -140737488355328L && v <= 140737488355327L) return new int[]{5, 6};
        return new int[]{6, 8};
    }

    private byte[] encodeInteger(long v, int serialType) {
        int bytes = serialType <= 3 ? serialType : (serialType == 5 ? 6 : 8);
        byte[] out = new byte[bytes];
        for (int i = bytes - 1; i >= 0; i--) {
            out[i] = (byte) v;
            v >>= 8;
        }
        return out;
    }

    private byte[] longToBytesBE(long v) {
        byte[] out = new byte[8];
        for (int i = 7; i >= 0; i--) {
            out[i] = (byte) v;
            v >>= 8;
        }
        return out;
    }

    private List<Byte> toList(byte[] arr) {
        List<Byte> list = new ArrayList<>();
        for (byte b : arr) list.add(b);
        return list;
    }

    // ============================ Page primitives ============================

    private record TableLeafCell(long rowId, byte[] payload) {}
    private record TableInteriorCell(int childPage, long keyRowId) {}
    private record IndexEntry(int page, byte[] separator) {}

    private PageType pageType(int pageNo) {
        return PageType.fromByte(buf().get((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo))));
    }

    private int numCells(int pageNo) {
        return buf().getShort((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 3)) & 0xFFFF;
    }

    private int contentStart(int pageNo) {
        int cs = buf().getShort((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 5)) & 0xFFFF;
        return cs == 0 ? 65536 : cs;
    }

    private int rightMostChild(int pageNo) {
        return buf().getInt((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 8));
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

    private ByteBuffer pageSlice(int pageNo) {
        long start = pageStart(pageNo);
        return buf().duplicate().order(java.nio.ByteOrder.BIG_ENDIAN)
                .position((int) start).limit((int) (start + pageSize)).slice();
    }

    private List<Integer> cellPointers(int pageNo, int headerLen) {
        List<Integer> pointers = new ArrayList<>();
        int base = (int) pageStart(pageNo) + btreeHeaderOffset(pageNo) + headerLen;
        int n = numCells(pageNo);
        for (int i = 0; i < n; i++) {
            pointers.add(buf().getShort(base + i * 2) & 0xFFFF);
        }
        return pointers;
    }

    private List<TableLeafCell> readTableLeafCells(int pageNo) {
        List<TableLeafCell> cells = new ArrayList<>();
        for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_TABLE))) {
            SegmentReader r = new SegmentReader(pageSlice(pageNo));
            r.goTo(off);
            long payloadSize = r.readVarInt();
            long rowId = r.readVarInt();
            cells.add(new TableLeafCell(rowId, r.readNBytes((int) payloadSize)));
        }
        return cells;
    }

    private List<TableInteriorCell> readTableInteriorCells(int pageNo) {
        List<TableInteriorCell> cells = new ArrayList<>();
        for (int off : cellPointers(pageNo, headerLen(PageType.INTERIOR_TABLE))) {
            SegmentReader r = new SegmentReader(pageSlice(pageNo));
            r.goTo(off);
            int childPage = r.readInt();
            long keyRowId = r.readVarInt();
            cells.add(new TableInteriorCell(childPage, keyRowId));
        }
        return cells;
    }

    private byte[] tableLeafCellBytes(long rowId, byte[] payload) {
        byte[] sizeVar = encodeVarInt(payload.length);
        byte[] rowVar = encodeVarInt(rowId);
        byte[] cell = new byte[sizeVar.length + rowVar.length + payload.length];
        int p = 0;
        for (byte b : sizeVar) cell[p++] = b;
        for (byte b : rowVar) cell[p++] = b;
        for (byte b : payload) cell[p++] = b;
        return cell;
    }

    private byte[] tableInteriorCellBytes(int childPage, long keyRowId) {
        byte[] keyVar = encodeVarInt(keyRowId);
        byte[] cell = new byte[4 + keyVar.length];
        cell[0] = (byte) (childPage >>> 24);
        cell[1] = (byte) (childPage >>> 16);
        cell[2] = (byte) (childPage >>> 8);
        cell[3] = (byte) childPage;
        int p = 4;
        for (byte b : keyVar) cell[p++] = b;
        return cell;
    }

    private boolean fitsCell(int pageNo, int headerLen, int cellSize) {
        int pointerEnd = btreeHeaderOffset(pageNo) + headerLen + numCells(pageNo) * 2;
        return pointerEnd + 2 + cellSize <= contentStart(pageNo);
    }

    private int insertionPosTableLeaf(int pageNo, long rowId) {
        List<TableLeafCell> cells = readTableLeafCells(pageNo);
        int pos = 0;
        while (pos < cells.size() && cells.get(pos).rowId() < rowId) pos++;
        return pos;
    }

    /** Writes a cell into the page's content area and inserts its pointer at the given position. */
    private void insertCellAt(int pageNo, int pos, byte[] cell) {
        int hdr = btreeHeaderOffset(pageNo);
        int pageStart = (int) pageStart(pageNo);
        int n = numCells(pageNo);
        int cs = contentStart(pageNo);
        int newOff = cs - cell.length;

        for (int i = 0; i < cell.length; i++) {
            buf().put(pageStart + newOff + i, cell[i]);
        }

        // Shift the pointer array to make room at position `pos`, then insert the new pointer.
        for (int i = n; i > pos; i--) {
            int ptrIdx = pageStart + hdr + pointerBase(pageNo) + i * 2;
            buf().putShort(ptrIdx, buf().getShort(ptrIdx - 2));
        }
        buf().putShort(pageStart + hdr + pointerBase(pageNo) + pos * 2, (short) newOff);

        buf().putShort(pageStart + hdr + 3, (short) (n + 1));
        buf().putShort(pageStart + hdr + 5, (short) newOff);
    }

    private int pointerBase(int pageNo) {
        return headerLenOfPage(pageNo);
    }

    private int headerLenOfPage(int pageNo) {
        return headerLen(pageType(pageNo));
    }

    private void zeroPageContent(int pageNo) {
        long start = pageStart(pageNo) + btreeHeaderOffset(pageNo);
        for (long i = start; i < pageStart(pageNo) + pageSize; i++) {
            buf().put((int) i, (byte) 0);
        }
    }

    private void rewriteTableLeaf(int pageNo, List<TableLeafCell> cells) {
        zeroPageContent(pageNo);
        int hdr = btreeHeaderOffset(pageNo);
        int pageStart = (int) pageStart(pageNo);
        buf().put(pageStart + hdr, (byte) PageType.LEAF_TABLE.code);
        buf().putShort(pageStart + hdr + 3, (short) cells.size());
        int cs = pageSize;
        int base = pageStart + hdr + headerLen(PageType.LEAF_TABLE);
        for (int i = 0; i < cells.size(); i++) {
            byte[] cell = tableLeafCellBytes(cells.get(i).rowId(), cells.get(i).payload());
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) buf().put(pageStart + off + j, cell[j]);
            buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    private void rewriteTableInterior(int pageNo, List<TableInteriorCell> cells, int rightMost) {
        zeroPageContent(pageNo);
        int hdr = btreeHeaderOffset(pageNo);
        int pageStart = (int) pageStart(pageNo);
        buf().put(pageStart + hdr, (byte) PageType.INTERIOR_TABLE.code);
        buf().putShort(pageStart + hdr + 3, (short) cells.size());
        buf().putInt(pageStart + hdr + 8, rightMost);
        int cs = pageSize;
        int base = pageStart + hdr + headerLen(PageType.INTERIOR_TABLE);
        for (int i = 0; i < cells.size(); i++) {
            byte[] cell = tableInteriorCellBytes(cells.get(i).childPage(), cells.get(i).keyRowId());
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) buf().put(pageStart + off + j, cell[j]);
            buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    private void rewriteIndexLeaf(int pageNo, List<byte[]> records) {
        zeroPageContent(pageNo);
        int hdr = btreeHeaderOffset(pageNo);
        int pageStart = (int) pageStart(pageNo);
        buf().put(pageStart + hdr, (byte) PageType.LEAF_INDEX.code);
        buf().putShort(pageStart + hdr + 3, (short) records.size());
        int cs = pageSize;
        int base = pageStart + hdr + headerLen(PageType.LEAF_INDEX);
        for (int i = 0; i < records.size(); i++) {
            byte[] rec = records.get(i);
            byte[] sizeVar = encodeVarInt(rec.length);
            byte[] cell = new byte[sizeVar.length + rec.length];
            int p = 0;
            for (byte b : sizeVar) cell[p++] = b;
            for (byte b : rec) cell[p++] = b;
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) buf().put(pageStart + off + j, cell[j]);
            buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    /**
     * Writes an interior index page. Each cell pairs the left child page number with that child's
     * separator: the boundary record that comes immediately after the child's subtree in sort order
     * (and immediately before the next child's subtree). The separator is a real index entry that is
     * stored ONLY here, never duplicated in a child leaf. The last child is the right-most pointer.
     */
    private void rewriteIndexInterior(int pageNo, List<IndexEntry> children) {
        zeroPageContent(pageNo);
        int hdr = btreeHeaderOffset(pageNo);
        int numCells = children.size() - 1;
        int pageStart = (int) pageStart(pageNo);
        buf().put(pageStart + hdr, (byte) PageType.INTERIOR_INDEX.code);
        buf().putShort(pageStart + hdr + 3, (short) numCells);
        buf().putInt(pageStart + hdr + 8, children.get(children.size() - 1).page());
        int cs = pageSize;
        int base = pageStart + hdr + headerLen(PageType.INTERIOR_INDEX);
        for (int i = 0; i < numCells; i++) {
            IndexEntry child = children.get(i);
            byte[] sep = child.separator();
            byte[] keyVar = encodeVarInt(sep.length);
            byte[] cell = new byte[4 + keyVar.length + sep.length];
            int p = 0;
            cell[p++] = (byte) (child.page() >>> 24);
            cell[p++] = (byte) (child.page() >>> 16);
            cell[p++] = (byte) (child.page() >>> 8);
            cell[p++] = (byte) child.page();
            for (byte b : keyVar) cell[p++] = b;
            for (byte b : sep) cell[p++] = b;
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) buf().put(pageStart + off + j, cell[j]);
            buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    // ============================ Key comparison ============================

    /**
     * Compares two SQLite records using SQLite's default (binary) sort order:
     * NULL &lt; INTEGER/REAL &lt; TEXT &lt; BLOB, column by column.
     */
    public static int compareRecords(byte[] a, byte[] b) {
        return compareRecords(a, b, Integer.MAX_VALUE);
    }

    /**
     * Compares two SQLite records using SQLite's default (binary) sort order:
     * NULL &lt; INTEGER/REAL &lt; TEXT &lt; BLOB, column by column, limited to {@code maxColumns}.
     */
    public static int compareRecords(byte[] a, byte[] b, int maxColumns) {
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

    private static List<Integer> readSerialTypes(SegmentReader r, int headerSize) {
        List<Integer> types = new ArrayList<>();
        long headerEnd = r.getOffset() + (headerSize - 1); // minus the header-size varint itself
        while (r.getOffset() < headerEnd) {
            types.add((int) r.readVarInt());
        }
        return types;
    }

    private static int compareValue(int ta, int tb, SegmentReader ra, SegmentReader rb) {
        int ca = typeClass(ta);
        int cb = typeClass(tb);
        if (ca != cb) return Integer.compare(ca, cb);
        if (ca == 0) return 0; // both NULL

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
        return type % 2 == 0 ? 3 : 2; // even = BLOB, odd = TEXT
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

    private static int getSerialTypeSize(int type) {
        return switch (type) {
            case 0, 8, 9 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 3;
            case 4 -> 4;
            case 5 -> 6;
            case 6, 7 -> 8;
            default -> type % 2 == 0 ? (type - 12) / 2 : (type - 13) / 2;
        };
    }

    // ============================ Varints ============================

    private byte[] encodeVarInt(long value) {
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

    private int varintLen(long value) {
        int len = 0;
        do {
            value >>>= 7;
            len++;
        } while (value > 0);
        return len;
    }
}
