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

    private final TableBTree tables;
    private final IndexBTree indexes;

    public BTreeWriter(Database database) {
        PageAccess pages = new PageAccess(database);
        this.tables = new TableBTree(database, pages);
        this.indexes = new IndexBTree(database, pages);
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
        tables.freeTree(rootPage);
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
