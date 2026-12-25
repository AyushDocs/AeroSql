package personal.projects.sqlite.entities;

import java.util.List;
import java.util.Set;

/**
 * Facade over the table/index B-tree writers and the record codec.
 * All mutating operations are synchronized on this instance, as before;
 * the heavy lifting lives in {@link TableBTree}, {@link IndexBTree},
 * and {@link RecordCodec}.
 */
public class BTreeWriter {

    private final Database database;
    private final PageAccess pages;
    private final TableBTree tables;
    private final IndexBTree indexes;

    public BTreeWriter(Database database) {
        this.database = database;
        this.pages = new PageAccess(database);
        this.tables = new TableBTree(database, pages);
        this.indexes = new IndexBTree(database, pages);
    }

    /** Maximum record payload supported by this writer, in bytes. */
    public static final int MAX_PAYLOAD_BYTES = PageAccess.MAX_PAYLOAD_BYTES;

    /** Reject payloads above {@link #MAX_PAYLOAD_BYTES} before any mutation takes place. */
    public void checkPayloadLimit(byte[] payload) {
        pages.checkPayloadLimit(payload);
    }

    public int createTableRoot() {
        return tables.createRoot();
    }

    public int createIndexRoot() {
        return indexes.createRoot();
    }

    public synchronized boolean indexHasKeyPrefix(int rootPage, List<Object> keyValues) {
        return indexes.indexHasKeyPrefix(rootPage, keyValues);
    }

    public synchronized long insertRow(int rootPage, List<Object> values) {
        long rowId = tables.nextRowId(rootPage);
        tables.insertRowWithId(rootPage, rowId, values);
        return rowId;
    }

    public synchronized long nextRowId(int rootPage) {
        return tables.nextRowId(rootPage);
    }

    public synchronized void insertRowWithId(int rootPage, long rowId, List<Object> values) {
        tables.insertRowWithId(rootPage, rowId, values);
    }

    public synchronized int deleteRows(int rootPage, Set<Long> rowIds) {
        return tables.deleteRows(rootPage, rowIds);
    }

    public synchronized void replaceRow(int rootPage, long rowId, List<Object> newValues) {
        tables.replaceRow(rootPage, rowId, newValues);
    }

    public synchronized void freeTree(int rootPage) {
        // Release overflow chains of every cell in the tree, then the b-tree pages themselves.
        for (int head : pages.collectOverflowHeads(rootPage)) {
            pages.freeOverflowChain(head);
        }
        BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
        for (int page : reader.allPageNumbers(rootPage)) {
            database.freePage(page);
        }
        database.bumpChangeCounter();
    }

    public synchronized void rebuildIndexFromRows(int indexRootPage, List<BTreeReader.Row> rows,
                                                   List<String> indexColumns, List<String> tableColumns) {
        indexes.rebuildFromRows(indexRootPage, rows, indexColumns, tableColumns);
    }

    public synchronized void insertIndexKey(int rootPage, List<Object> keyValues, long rowId) {
        indexes.insertIndexKey(rootPage, keyValues, rowId);
    }

    public byte[] encodeRecord(List<Object> values) {
        return RecordCodec.encodeRecord(values);
    }

    public static int compareRecords(byte[] a, byte[] b) {
        return RecordCodec.compareRecords(a, b);
    }

    public static int compareRecords(byte[] a, byte[] b, int maxColumns) {
        return RecordCodec.compareRecords(a, b, maxColumns);
    }
}
