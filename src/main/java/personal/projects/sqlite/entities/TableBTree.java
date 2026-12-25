package personal.projects.sqlite.entities;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import personal.projects.sqlite.utils.SegmentReader;

/** Table B-tree writes: leaf/interior insert with splits, update, and delete. */
final class TableBTree {

    private final Database database;
    private final PageAccess pages;

    TableBTree(Database database, PageAccess pages) {
        this.database = database;
        this.pages = pages;
    }

    int createRoot() {
        int pageNo = database.allocatePage();
        rewriteTableLeaf(pageNo, List.of());
        return pageNo;
    }

    long nextRowId(int rootPage) {
        BTreeReader reader = new BTreeReader(pages.buf(), pages.pageSize());
        return reader.readTable(rootPage).stream().mapToLong(BTreeReader.Row::rowId).max().orElse(0) + 1;
    }

    void insertRowWithId(int rootPage, long rowId, List<Object> values) {
        byte[] payload = RecordCodec.encodeRecord(values);
        ensureTableLeafPayloadFits(payload);
        TableSplit split = insertTable(rootPage, rowId, payload);
        if (split != null) {
            splitRootAsInterior(rootPage, split);
        }
        database.bumpChangeCounter();
    }

    int deleteRows(int rootPage, Set<Long> rowIds) {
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

    void replaceRow(int rootPage, long rowId, List<Object> newValues) {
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

        byte[] newPayload = RecordCodec.encodeRecord(newValues);
        ensureTableLeafPayloadFits(newPayload);
        List<TableLeafCell> rewritten = new ArrayList<>(cells);
        rewritten.set(idx, new TableLeafCell(rowId, newPayload));
        if (fitsRewrittenLeaf(leaf, rewritten)) {
            rewriteTableLeaf(leaf, rewritten);
            database.bumpChangeCounter();
            return;
        }
        List<TableLeafCell> without = new ArrayList<>(cells);
        without.remove(idx);
        rewriteTableLeaf(leaf, without);
        TableSplit split = insertTable(rootPage, rowId, newPayload);
        if (split != null) {
            splitRootAsInterior(rootPage, split);
        }
        database.bumpChangeCounter();
    }

    void freeTree(int rootPage) {
        BTreeReader reader = new BTreeReader(pages.buf(), pages.pageSize());
        database.freePages().addAll(reader.allPageNumbers(rootPage));
        database.bumpChangeCounter();
    }

    private record TableSplit(int newPage, long splitRowId) {}

    private record TableInteriorUpdate(List<TableInteriorCell> cells, int rightMost, byte[] addedCell) {}

    private record TableLeafCell(long rowId, byte[] payload) {}

    private record TableInteriorCell(int childPage, long keyRowId) {}

    private TableSplit insertTable(int pageNo, long rowId, byte[] payload) {
        PageType type = pages.pageType(pageNo);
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

    private TableSplit splitTableLeaf(int pageNo, long newRowId, byte[] newPayload) {
        List<TableLeafCell> cells = readTableLeafCells(pageNo);
        cells.add(new TableLeafCell(newRowId, newPayload));
        cells.sort(Comparator.comparingLong(TableLeafCell::rowId));

        int mid = cells.size() / 2;
        while (mid > 1 && !cellsFitInLeafPage(pageNo, cells.subList(0, mid))) mid--;
        while (mid < cells.size() - 1 && !cellsFitInLeafPage(pageNo, cells.subList(mid, cells.size()))) mid++;
        if (mid <= 0) mid = 1;
        if (mid >= cells.size()) mid = cells.size() - 1;
        List<TableLeafCell> left = new ArrayList<>(cells.subList(0, mid));
        List<TableLeafCell> right = new ArrayList<>(cells.subList(mid, cells.size()));
        if (!cellsFitInLeafPage(pageNo, left) || !cellsFitInLeafPage(pageNo, right)) {
            throw new IllegalArgumentException(
                    "Record cannot be stored: table leaf page split would overflow (overflow pages are not supported)");
        }

        rewriteTableLeaf(pageNo, left);
        int newPage = database.allocatePage();
        rewriteTableLeaf(newPage, right);
        return new TableSplit(newPage, right.get(0).rowId());
    }

    private boolean cellsFitInLeafPage(int pageNo, List<TableLeafCell> cells) {
        long used = pages.headerLen(PageType.LEAF_TABLE) + 2L * cells.size();
        for (TableLeafCell cell : cells) {
            used += tableLeafCellBytes(cell.rowId(), cell.payload()).length;
        }
        return used <= pages.pageSize() - pages.btreeHeaderOffset(pageNo);
    }

    private TableInteriorUpdate tableInteriorUpdate(int pageNo, int oldChild, TableSplit split) {
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        long leftMax = split.splitRowId() - 1;
        if (oldChild == pages.rightMostChild(pageNo)) {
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
        return new TableInteriorUpdate(cells, pages.rightMostChild(pageNo), tableInteriorCellBytes(split.newPage(), oldKey));
    }

    private void applyTableInteriorUpdate(int pageNo, TableInteriorUpdate update) {
        rewriteTableInterior(pageNo, update.cells(), update.rightMost());
    }

    private TableSplit splitTableInterior(int pageNo, TableInteriorUpdate update) {
        List<TableInteriorCell> cells = update.cells();
        int mid = cells.size() / 2;
        List<TableInteriorCell> left = new ArrayList<>(cells.subList(0, mid));
        List<TableInteriorCell> right = new ArrayList<>(cells.subList(mid + 1, cells.size()));

        int leftRightMost = cells.get(mid).childPage();
        int rightRightMost = update.rightMost();

        rewriteTableInterior(pageNo, left, leftRightMost);
        int newPage = database.allocatePage();
        rewriteTableInterior(newPage, right, rightRightMost);
        return new TableSplit(newPage, cells.get(mid).keyRowId() + 1);
    }

    private void splitRootAsInterior(int rootPage, TableSplit split) {
        PageType type = pages.pageType(rootPage);
        int leftPage = database.allocatePage();
        if (type == PageType.LEAF_TABLE) {
            rewriteTableLeaf(leftPage, readTableLeafCells(rootPage));
        } else if (type == PageType.INTERIOR_TABLE) {
            int rm = pages.rightMostChild(rootPage);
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
        return pages.rightMostChild(pageNo);
    }

    private void insertIntoTableLeaf(int pageNo, long rowId, byte[] payload) {
        int pos = insertionPosTableLeaf(pageNo, rowId);
        byte[] cell = tableLeafCellBytes(rowId, payload);
        insertCellAt(pageNo, pos, cell);
    }

    private boolean fitsTableLeaf(int pageNo, long rowId, byte[] payload) {
        return fitsCell(pageNo, pages.headerLen(PageType.LEAF_TABLE), tableLeafCellBytes(rowId, payload).length);
    }

    private boolean fitsTableInterior(int pageNo, TableInteriorUpdate update) {
        return fitsCell(pageNo, pages.headerLen(PageType.INTERIOR_TABLE), update.addedCell().length);
    }

    private int leafPageForRow(int rootPage, long rowId) {
        int page = rootPage;
        while (pages.pageType(page) == PageType.INTERIOR_TABLE) {
            page = childForRowId(page, rowId);
        }
        if (pages.pageType(page) != PageType.LEAF_TABLE) {
            throw new IllegalStateException("Unexpected page type " + pages.pageType(page) + " on page " + page);
        }
        return page;
    }

    private boolean fitsRewrittenLeaf(int pageNo, List<TableLeafCell> cells) {
        long used = pages.btreeHeaderOffset(pageNo) + pages.headerLen(PageType.LEAF_TABLE) + 2L * cells.size();
        for (TableLeafCell cell : cells) {
            used += tableLeafCellBytes(cell.rowId(), cell.payload()).length;
        }
        return used <= pages.pageSize();
    }

    private List<TableLeafCell> readTableLeafCells(int pageNo) {
        List<TableLeafCell> cells = new ArrayList<>();
        for (int off : pages.cellPointers(pageNo, pages.headerLen(PageType.LEAF_TABLE))) {
            SegmentReader r = new SegmentReader(pages.pageSlice(pageNo));
            r.goTo(off);
            long payloadSize = r.readVarInt();
            long rowId = r.readVarInt();
            cells.add(new TableLeafCell(rowId, r.readNBytes((int) payloadSize)));
        }
        return cells;
    }

    private List<TableInteriorCell> readTableInteriorCells(int pageNo) {
        List<TableInteriorCell> cells = new ArrayList<>();
        for (int off : pages.cellPointers(pageNo, pages.headerLen(PageType.INTERIOR_TABLE))) {
            SegmentReader r = new SegmentReader(pages.pageSlice(pageNo));
            r.goTo(off);
            int childPage = r.readInt();
            long keyRowId = r.readVarInt();
            cells.add(new TableInteriorCell(childPage, keyRowId));
        }
        return cells;
    }

    private byte[] tableLeafCellBytes(long rowId, byte[] payload) {
        byte[] sizeVar = RecordCodec.encodeVarInt(payload.length);
        byte[] rowVar = RecordCodec.encodeVarInt(rowId);
        byte[] cell = new byte[sizeVar.length + rowVar.length + payload.length];
        int p = 0;
        for (byte b : sizeVar) cell[p++] = b;
        for (byte b : rowVar) cell[p++] = b;
        for (byte b : payload) cell[p++] = b;
        return cell;
    }

    private byte[] tableInteriorCellBytes(int childPage, long keyRowId) {
        byte[] keyVar = RecordCodec.encodeVarInt(keyRowId);
        byte[] cell = new byte[4 + keyVar.length];
        cell[0] = (byte) (childPage >>> 24);
        cell[1] = (byte) (childPage >>> 16);
        cell[2] = (byte) (childPage >>> 8);
        cell[3] = (byte) childPage;
        int p = 4;
        for (byte b : keyVar) cell[p++] = b;
        return cell;
    }

    private void ensureTableLeafPayloadFits(byte[] payload) {
        int usable = pages.pageSize() - (pages.buf().get(20) & 0xFF);
        int maxLocal = usable - 35;
        if (payload.length > maxLocal) {
            throw new IllegalArgumentException(
                    "Record payload is too large for this database page size (" + payload.length
                            + " bytes > " + maxLocal + " bytes max local for a table leaf page; "
                            + "overflow pages are not supported)");
        }
    }

    private boolean fitsCell(int pageNo, int headerLen, int cellSize) {
        int pointerEnd = pages.btreeHeaderOffset(pageNo) + headerLen + pages.numCells(pageNo) * 2;
        return pointerEnd + 2 + cellSize <= pages.contentStart(pageNo);
    }

    private int insertionPosTableLeaf(int pageNo, long rowId) {
        List<TableLeafCell> cells = readTableLeafCells(pageNo);
        int pos = 0;
        while (pos < cells.size() && cells.get(pos).rowId() < rowId) pos++;
        return pos;
    }

    private void insertCellAt(int pageNo, int pos, byte[] cell) {
        int hdr = pages.btreeHeaderOffset(pageNo);
        int pageStart = (int) pages.pageStart(pageNo);
        int n = pages.numCells(pageNo);
        int cs = pages.contentStart(pageNo);
        int newOff = cs - cell.length;
        int pointerBase = pages.headerLen(pages.pageType(pageNo));

        for (int i = 0; i < cell.length; i++) {
            pages.buf().put(pageStart + newOff + i, cell[i]);
        }

        for (int i = n; i > pos; i--) {
            int ptrIdx = pageStart + hdr + pointerBase + i * 2;
            pages.buf().putShort(ptrIdx, pages.buf().getShort(ptrIdx - 2));
        }
        pages.buf().putShort(pageStart + hdr + pointerBase + pos * 2, (short) newOff);

        pages.buf().putShort(pageStart + hdr + 3, (short) (n + 1));
        pages.buf().putShort(pageStart + hdr + 5, (short) newOff);
    }

    private void rewriteTableLeaf(int pageNo, List<TableLeafCell> cells) {
        pages.zeroPageContent(pageNo);
        int hdr = pages.btreeHeaderOffset(pageNo);
        int pageStart = (int) pages.pageStart(pageNo);
        pages.buf().put(pageStart + hdr, (byte) PageType.LEAF_TABLE.code);
        pages.buf().putShort(pageStart + hdr + 3, (short) cells.size());
        int cs = pages.pageSize();
        int base = pageStart + hdr + pages.headerLen(PageType.LEAF_TABLE);
        for (int i = 0; i < cells.size(); i++) {
            byte[] cell = tableLeafCellBytes(cells.get(i).rowId(), cells.get(i).payload());
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) pages.buf().put(pageStart + off + j, cell[j]);
            pages.buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        pages.buf().putShort(pageStart + hdr + 5, (short) cs);
    }

    private void rewriteTableInterior(int pageNo, List<TableInteriorCell> cells, int rightMost) {
        pages.zeroPageContent(pageNo);
        int hdr = pages.btreeHeaderOffset(pageNo);
        int pageStart = (int) pages.pageStart(pageNo);
        pages.buf().put(pageStart + hdr, (byte) PageType.INTERIOR_TABLE.code);
        pages.buf().putShort(pageStart + hdr + 3, (short) cells.size());
        pages.buf().putInt(pageStart + hdr + 8, rightMost);
        int cs = pages.pageSize();
        int base = pageStart + hdr + pages.headerLen(PageType.INTERIOR_TABLE);
        for (int i = 0; i < cells.size(); i++) {
            byte[] cell = tableInteriorCellBytes(cells.get(i).childPage(), cells.get(i).keyRowId());
            int off = cs - cell.length;
            for (int j = 0; j < cell.length; j++) pages.buf().put(pageStart + off + j, cell[j]);
            pages.buf().putShort(base + i * 2, (short) off);
            cs = off;
        }
        pages.buf().putShort(pageStart + hdr + 5, (short) cs);
    }
}
