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

    /**
     * Cached next-rowid per table root page.
     * <p>
     * {@link #nextRowId(int)} used to scan the whole table on every call, making bulk insert
     * O(n²).  The cache remembers the next rowid to hand out so each insert is O(1) amortised.
     * It is seeded lazily on first use and updated whenever a row is inserted with an explicit
     * id, so it never hands out a rowid that already exists.  All access happens through the
     * synchronized {@link BTreeWriter} methods, so the map itself need not be concurrent.
     */
    private final Map<Integer, Long> nextRowIdByRoot = new HashMap<>();

    TableBTree(Database database, PageAccess pages) {
        this.database = database;
        this.pages = pages;
    }

    int createRoot() {
        int pageNo = database.allocatePage();
        rewriteTableLeaf(pageNo, List.of());
        return pageNo;
    }

    /** Return the next unused rowid for the table rooted at {@code rootPage}, O(1) after the first call. */
    long nextRowId(int rootPage) {
        Long cached = nextRowIdByRoot.get(rootPage);
        if (cached != null) {
            nextRowIdByRoot.put(rootPage, cached + 1);
            return cached;
        }
        // First use for this table: scan once to seed the cache.
        BTreeReader reader = new BTreeReader(pages.buf(), pages.pageSize());
        long max = reader.readTable(rootPage).stream().mapToLong(BTreeReader.Row::rowId).max().orElse(0L);
        long next = max + 1;
        nextRowIdByRoot.put(rootPage, next + 1);
        return next;
    }

    void insertRowWithId(int rootPage, long rowId, List<Object> values) {
        byte[] payload = RecordCodec.encodeRecord(values);
        pages.checkPayloadLimit(payload);
        TableLeafCell cell = new TableLeafCell(rowId, payload, 0);
        List<TableSplit> splits = insertTable(rootPage, cell);
        if (!splits.isEmpty()) {
            splitRootAsInterior(rootPage, splits);
        }
        database.bumpChangeCounter();
        // Keep the nextRowId cache honest when a row is inserted with an explicit id
        // (e.g. a CREATE TABLE schema record or a user-supplied id larger than the cache).
        nextRowIdByRoot.merge(rootPage, rowId + 1, Math::max);
    }

    int deleteRows(int rootPage, Set<Long> rowIds) {
        if (rowIds.isEmpty()) return 0;
        Map<Integer, List<Long>> byLeaf = new HashMap<>();
        for (long rowId : rowIds) {
            byLeaf.computeIfAbsent(leafPageForRow(rootPage, rowId), k -> new ArrayList<>()).add(rowId);
        }
        int removed = 0;
        java.util.List<Integer> emptiedLeaves = new java.util.ArrayList<>();
        // Phase 1: remove cells from leaves (no structural changes yet, so the
        // upfront leaf grouping stays valid). Phase 2 below detaches emptied
        // leaves; detaching earlier could collapse/copy a leaf that a later
        // group still references, leaving a ghost copy of its rows behind.
        for (Map.Entry<Integer, List<Long>> entry : byLeaf.entrySet()) {
            int leaf = entry.getKey();
            Set<Long> ids = new HashSet<>(entry.getValue());
            List<TableLeafCell> cells = readTableLeafCells(leaf);
            int before = cells.size();
            java.util.List<TableLeafCell> removedCells = new java.util.ArrayList<>();
            cells.removeIf(cell -> {
                if (ids.contains(cell.rowId())) {
                    removedCells.add(cell);
                    return true;
                }
                return false;
            });
            removed += before - cells.size();
            rewriteTableLeaf(leaf, cells);
            for (TableLeafCell removedCell : removedCells) {
                if (removedCell.firstOverflowPage != 0) {
                    pages.freeOverflowChain(removedCell.firstOverflowPage);
                }
            }
            if (cells.isEmpty() && before > cells.size()) {
                emptiedLeaves.add(leaf);
            }
        }
        // Phase 2: detach leaves emptied above (paths are recomputed per leaf).
        for (int leaf : emptiedLeaves) {
            detachEmptyLeaf(rootPage, leaf);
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
        pages.checkPayloadLimit(newPayload);
        TableLeafCell oldCell = cells.get(idx);
        TableLeafCell newCell = new TableLeafCell(rowId, newPayload, 0);
        List<TableLeafCell> rewritten = new ArrayList<>(cells);
        rewritten.set(idx, newCell);
        if (fitsRewrittenLeaf(leaf, rewritten)) {
            rewriteTableLeaf(leaf, rewritten);
            if (oldCell.firstOverflowPage != 0) {
                pages.freeOverflowChain(oldCell.firstOverflowPage);
            }
            database.bumpChangeCounter();
            return;
        }
        List<TableLeafCell> without = new ArrayList<>(cells);
        without.remove(idx);
        rewriteTableLeaf(leaf, without);
        List<TableSplit> splits = insertTable(rootPage, newCell);
        if (!splits.isEmpty()) {
            splitRootAsInterior(rootPage, splits);
        }
        if (oldCell.firstOverflowPage != 0) {
            pages.freeOverflowChain(oldCell.firstOverflowPage);
        }
        detachEmptyLeaf(rootPage, leaf);
        database.bumpChangeCounter();
    }

    /**
     * Detach an effectively-empty page (empty leaf, or interior with no cells) from its parent.
     * SQLite cannot seek through an interior page that points to an empty leaf, so emptied
     * leaves must be unlinked (collapsing single-child interiors upward) rather than left behind.
     */
    private void detachEmptyLeaf(int rootPage, int leafPage) {
        if (leafPage == rootPage || !effectivelyEmpty(leafPage)) {
            return;
        }
        int current = leafPage;
        while (current != rootPage) {
            Integer parentBox = findParentPage(rootPage, current);
            if (parentBox == null) {
                return; // already detached (e.g. by an earlier collapse)
            }
            int parent = parentBox;
            List<TableInteriorCell> cells = readTableInteriorCells(parent);
            int rm = pages.rightMostChild(parent);
            int soleChild = -1;
            if (rm == current) {
                if (cells.isEmpty()) {
                    soleChild = -1;
                } else {
                    TableInteriorCell last = cells.remove(cells.size() - 1);
                    soleChild = last.childPage();
                    rm = soleChild;
                }
            } else {
                int idx = -1;
                for (int i = 0; i < cells.size(); i++) {
                    if (cells.get(i).childPage() == current) {
                        idx = i;
                        break;
                    }
                }
                if (idx < 0) {
                    return;
                }
                cells.remove(idx);
                soleChild = cells.isEmpty() ? rm : -1;
            }

            if (parent == rootPage) {
                database.freePage(current);
                if (!cells.isEmpty()) {
                    rewriteTableInterior(parent, cells, rm);
                    return;
                }
                if (soleChild == -1) {
                    rewriteTableLeaf(rootPage, List.of());
                    return;
                }
                collapseRoot(rootPage, soleChild);
                return;
            }

            if (!cells.isEmpty()) {
                rewriteTableInterior(parent, cells, rm);
                database.freePage(current);
                return;
            }

            // Parent (non-root) is now single-child (soleChild) or childless (-1): splice it out.
            rewriteTableInterior(parent, cells, soleChild == -1 ? current : rm);
            if (soleChild != -1) {
                Integer grandBox = findParentPage(rootPage, parent);
                if (grandBox != null) {
                    replaceChildPage(grandBox, parent, soleChild);
                }
                database.freePage(parent);
                database.freePage(current);
                if (!effectivelyEmpty(soleChild)) {
                    return;
                }
                current = soleChild;
            } else {
                database.freePage(current);
                current = parent;
            }
        }
    }

    private boolean effectivelyEmpty(int pageNo) {
        PageType type = pages.pageType(pageNo);
        return (type == PageType.LEAF_TABLE || type == PageType.INTERIOR_TABLE) && pages.numCells(pageNo) == 0;
    }

    private Integer findParentPage(int rootPage, int targetPage) {
        return findParentPage(rootPage, targetPage, new HashSet<>());
    }

    private Integer findParentPage(int pageNo, int targetPage, Set<Integer> seen) {
        if (pageNo < 1 || pageNo > database.pageCount() || !seen.add(pageNo)) {
            return null;
        }
        if (pages.pageType(pageNo) != PageType.INTERIOR_TABLE) {
            return null;
        }
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        int rm = pages.rightMostChild(pageNo);
        for (TableInteriorCell cell : cells) {
            if (cell.childPage() == targetPage) {
                return pageNo;
            }
        }
        if (rm == targetPage) {
            return pageNo;
        }
        for (TableInteriorCell cell : cells) {
            Integer found = findParentPage(cell.childPage(), targetPage, seen);
            if (found != null) {
                return found;
            }
        }
        return findParentPage(rm, targetPage, seen);
    }

    private void replaceChildPage(int parentPage, int oldChild, int newChild) {
        List<TableInteriorCell> cells = readTableInteriorCells(parentPage);
        int rm = pages.rightMostChild(parentPage);
        if (rm == oldChild) {
            rm = newChild;
        } else {
            for (int i = 0; i < cells.size(); i++) {
                if (cells.get(i).childPage() == oldChild) {
                    cells.set(i, new TableInteriorCell(newChild, cells.get(i).keyRowId()));
                    break;
                }
            }
        }
        rewriteTableInterior(parentPage, cells, rm);
    }

    private void collapseRoot(int rootPage, int soleChild) {
        if (effectivelyEmpty(soleChild)) {
            BTreeReader reader = new BTreeReader(pages.buf(), pages.pageSize());
            for (int page : reader.allPageNumbers(soleChild)) {
                database.freePage(page);
            }
            rewriteTableLeaf(rootPage, List.of());
            return;
        }
        PageType type = pages.pageType(soleChild);
        if (type == PageType.LEAF_TABLE) {
            rewriteTableLeaf(rootPage, readTableLeafCells(soleChild));
        } else if (type == PageType.INTERIOR_TABLE) {
            int rm = pages.rightMostChild(soleChild);
            rewriteTableInterior(rootPage, readTableInteriorCells(soleChild), rm);
        } else {
            rewriteTableLeaf(rootPage, List.of());
        }
        database.freePage(soleChild);
    }

    void freeTree(int rootPage) {
        nextRowIdByRoot.remove(rootPage);
        for (int head : pages.collectOverflowHeads(rootPage)) {
            pages.freeOverflowChain(head);
        }
        BTreeReader reader = new BTreeReader(pages.buf(), pages.pageSize());
        for (int page : reader.allPageNumbers(rootPage)) {
            database.freePage(page);
        }
        database.bumpChangeCounter();
    }

    private record TableSplit(int newPage, long splitRowId) {}

    private record TableInteriorUpdate(List<TableInteriorCell> cells, int rightMost, int addedBytes) {}

    private static final class TableLeafCell {
        final long rowId;
        final byte[] payload;
        int firstOverflowPage;

        TableLeafCell(long rowId, byte[] payload, int firstOverflowPage) {
            this.rowId = rowId;
            this.payload = payload;
            this.firstOverflowPage = firstOverflowPage;
        }

        long rowId() {
            return rowId;
        }

        byte[] payload() {
            return payload;
        }
    }

    private record TableInteriorCell(int childPage, long keyRowId) {}

    private List<TableSplit> insertTable(int pageNo, TableLeafCell cell) {
        PageType type = pages.pageType(pageNo);
        if (type == PageType.LEAF_TABLE) {
            if (fitsTableLeaf(pageNo, cell)) {
                insertIntoTableLeaf(pageNo, cell);
                return List.of();
            }
            return splitTableLeaf(pageNo, cell);
        }
        if (type != PageType.INTERIOR_TABLE) {
            throw new IllegalStateException("Unexpected page type " + type + " on page " + pageNo);
        }
        int child = childForRowId(pageNo, cell.rowId());
        List<TableSplit> splits = insertTable(child, cell);
        if (splits.isEmpty()) return List.of();
        TableInteriorUpdate update = tableInteriorUpdate(pageNo, child, splits);
        if (fitsTableInterior(pageNo, update)) {
            applyTableInteriorUpdate(pageNo, update);
            return List.of();
        }
        return List.of(splitTableInterior(pageNo, update));
    }

    private List<TableSplit> splitTableLeaf(int pageNo, TableLeafCell newCell) {
        List<TableLeafCell> cells = readTableLeafCells(pageNo);
        cells.add(newCell);
        cells.sort(Comparator.comparingLong(TableLeafCell::rowId));

        for (TableLeafCell cell : cells) {
            if (!cellsFitWithOffset(List.of(cell), 0)) {
                throw new IllegalArgumentException(
                        "Record cannot be stored: a single table leaf cell does not fit on an empty page");
            }
        }

        // Greedily pack contiguous rowid-ordered groups that each fit on one page.
        // The first group stays on pageNo; every later group gets a fresh page.
        // (Two groups do not always suffice when a large cell lands between two
        //  existing large cells, so splitting may produce more than two pages.)
        List<List<TableLeafCell>> groups = new ArrayList<>();
        List<TableLeafCell> group = new ArrayList<>();
        int groupOffset = pages.btreeHeaderOffset(pageNo);
        for (TableLeafCell cell : cells) {
            if (!group.isEmpty() && !cellsFitWithOffset(appended(group, cell), groupOffset)) {
                groups.add(group);
                group = new ArrayList<>();
                groupOffset = 0;
            }
            group.add(cell);
        }
        if (!group.isEmpty()) {
            groups.add(group);
        }
        if (groups.size() < 2) {
            // Fragmentation made fitsTableLeaf fail although a from-scratch packing fits:
            // fall back to a balanced two-way split at the best midpoint.
            int bestMid = -1;
            int bestScore = Integer.MAX_VALUE;
            for (int mid = 1; mid < cells.size(); mid++) {
                if (cellsFitWithOffset(cells.subList(0, mid), pages.btreeHeaderOffset(pageNo))
                        && cellsFitWithOffset(cells.subList(mid, cells.size()), 0)) {
                    int score = Math.abs(cells.size() - 2 * mid);
                    if (score < bestScore) {
                        bestScore = score;
                        bestMid = mid;
                    }
                }
            }
            if (bestMid < 0) {
                throw new IllegalArgumentException(
                        "Record cannot be stored: table leaf page split would overflow");
            }
            groups = List.of(new ArrayList<>(cells.subList(0, bestMid)),
                    new ArrayList<>(cells.subList(bestMid, cells.size())));
        }

        rewriteTableLeaf(pageNo, groups.get(0));
        List<TableSplit> splits = new ArrayList<>();
        for (int i = 1; i < groups.size(); i++) {
            int newPage = database.allocatePage();
            rewriteTableLeaf(newPage, groups.get(i));
            splits.add(new TableSplit(newPage, groups.get(i).get(0).rowId()));
        }
        return splits;
    }

    private static List<TableLeafCell> appended(List<TableLeafCell> group, TableLeafCell cell) {
        List<TableLeafCell> trial = new ArrayList<>(group);
        trial.add(cell);
        return trial;
    }

    private boolean cellsFitInLeafPage(int pageNo, List<TableLeafCell> cells) {
        return cellsFitWithOffset(cells, pages.btreeHeaderOffset(pageNo));
    }

    private boolean cellsFitWithOffset(List<TableLeafCell> cells, int headerOffset) {
        long used = pages.headerLen(PageType.LEAF_TABLE) + 2L * cells.size();
        for (TableLeafCell cell : cells) {
            used += tableLeafCellLength(cell);
        }
        return used <= pages.pageSize() - headerOffset;
    }

    /** Length of a table-leaf cell as stored locally (local payload bytes plus overflow pointer when present). */
    private int tableLeafCellLength(long rowId, int payloadLength) {
        int local = pages.localPayloadSize(payloadLength, false);
        return RecordCodec.varintLen(payloadLength) + RecordCodec.varintLen(rowId) + local
                + (payloadLength > local ? 4 : 0);
    }

    private int tableLeafCellLength(TableLeafCell cell) {
        return tableLeafCellLength(cell.rowId(), cell.payload().length);
    }

    private TableInteriorUpdate tableInteriorUpdate(int pageNo, int oldChild, List<TableSplit> splits) {
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        int added = 0;
        if (oldChild == pages.rightMostChild(pageNo)) {
            long leftMax = splits.get(0).splitRowId() - 1;
            cells.add(new TableInteriorCell(oldChild, leftMax));
            added += tableInteriorCellBytes(oldChild, leftMax).length + 2;
            int rightMost = pages.rightMostChild(pageNo);
            for (int i = 0; i < splits.size(); i++) {
                TableSplit split = splits.get(i);
                if (i < splits.size() - 1) {
                    long key = splits.get(i + 1).splitRowId() - 1;
                    cells.add(new TableInteriorCell(split.newPage(), key));
                    added += tableInteriorCellBytes(split.newPage(), key).length + 2;
                } else {
                    rightMost = split.newPage();
                }
            }
            return new TableInteriorUpdate(cells, rightMost, added);
        }
        int pos = 0;
        while (pos < cells.size() && cells.get(pos).childPage() != oldChild) pos++;
        if (pos == cells.size()) {
            throw new IllegalStateException("Split child page " + oldChild + " not found in interior page " + pageNo);
        }
        long oldKey = cells.get(pos).keyRowId();
        long leftMax = splits.get(0).splitRowId() - 1;
        cells.set(pos, new TableInteriorCell(oldChild, leftMax));
        for (int i = 0; i < splits.size(); i++) {
            TableSplit split = splits.get(i);
            long key = (i < splits.size() - 1) ? splits.get(i + 1).splitRowId() - 1 : oldKey;
            cells.add(pos + 1 + i, new TableInteriorCell(split.newPage(), key));
            added += tableInteriorCellBytes(split.newPage(), key).length + 2;
        }
        return new TableInteriorUpdate(cells, pages.rightMostChild(pageNo), added);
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

    private void splitRootAsInterior(int rootPage, List<TableSplit> splits) {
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
        List<TableInteriorCell> cells = new ArrayList<>();
        cells.add(new TableInteriorCell(leftPage, splits.get(0).splitRowId() - 1));
        int rightMost = leftPage;
        for (int i = 0; i < splits.size(); i++) {
            TableSplit split = splits.get(i);
            if (i < splits.size() - 1) {
                cells.add(new TableInteriorCell(split.newPage(), splits.get(i + 1).splitRowId() - 1));
            } else {
                rightMost = split.newPage();
            }
        }
        rewriteTableInterior(rootPage, cells, rightMost);
    }

    private int childForRowId(int pageNo, long rowId) {
        List<TableInteriorCell> cells = readTableInteriorCells(pageNo);
        for (TableInteriorCell cell : cells) {
            if (rowId <= cell.keyRowId()) return cell.childPage();
        }
        return pages.rightMostChild(pageNo);
    }

    private void insertIntoTableLeaf(int pageNo, TableLeafCell cell) {
        int pos = insertionPosTableLeaf(pageNo, cell.rowId());
        byte[] cellBytes = tableLeafCellBytes(cell);
        insertCellAt(pageNo, pos, cellBytes);
    }

    private boolean fitsTableLeaf(int pageNo, TableLeafCell cell) {
        return fitsCell(pageNo, pages.headerLen(PageType.LEAF_TABLE), tableLeafCellLength(cell));
    }

    private boolean fitsTableInterior(int pageNo, TableInteriorUpdate update) {
        return fitsCell(pageNo, pages.headerLen(PageType.INTERIOR_TABLE), update.addedBytes());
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
            used += tableLeafCellLength(cell);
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
            PageAccess.PayloadRead read = pages.readPayload(r, payloadSize, false, pageNo,
                    "table leaf rowid " + rowId);
            cells.add(new TableLeafCell(rowId, read.payload(), read.firstOverflowPage()));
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

    private byte[] tableLeafCellBytes(TableLeafCell cell) {
        byte[] payload = cell.payload();
        int local = pages.localPayloadSize(payload.length, false);
        if (payload.length > local && cell.firstOverflowPage == 0) {
            cell.firstOverflowPage = pages.writeOverflowChain(payload, local);
        }
        byte[] sizeVar = RecordCodec.encodeVarInt(payload.length);
        byte[] rowVar = RecordCodec.encodeVarInt(cell.rowId());
        int cellLength = sizeVar.length + rowVar.length + local + (payload.length > local ? 4 : 0);
        byte[] out = new byte[cellLength];
        int p = 0;
        for (byte b : sizeVar) out[p++] = b;
        for (byte b : rowVar) out[p++] = b;
        System.arraycopy(payload, 0, out, p, local);
        p += local;
        if (payload.length > local) {
            int first = cell.firstOverflowPage;
            out[p++] = (byte) (first >>> 24);
            out[p++] = (byte) (first >>> 16);
            out[p++] = (byte) (first >>> 8);
            out[p++] = (byte) first;
        }
        return out;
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
            byte[] cell = tableLeafCellBytes(cells.get(i));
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
