package personal.projects.sqlite.entities;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Writer-level tests that exercise the table/index b-trees directly —
 * leaf splits, in-place deletes, row rewrites and index maintenance —
 * without going through SQL parsing.
 */
class BTreeWriterTest {

    private Path dbDir;
    private Database db;
    private BTreeWriter writer;
    private BTreeReader reader;

    @BeforeEach
    void setUp() throws IOException {
        dbDir = Files.createTempDirectory("aerosql-btree");
        db = Database.open(dbDir.resolve("btree.db").toString());
        writer = new BTreeWriter(db);
        reader = new BTreeReader(db.memoryMap, db.pageSize);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (db != null) {
            db.close();
        }
        try (var paths = Files.walk(dbDir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private List<BTreeReader.Row> read(int root) {
        return new BTreeReader(db.memoryMap, db.pageSize).readTable(root);
    }

    @Test
    void insertsAcrossLeafSplitsAndReadsBackAllRows() {
        int root = writer.createTableRoot();

        int count = 400;   // far beyond one leaf page -> interior pages + splits
        for (int i = 1; i <= count; i++) {
            writer.insertRowWithId(root, i, List.of((long) i, "row-" + i));
        }

        List<BTreeReader.Row> rows = read(root);
        assertEquals(count, rows.size());
        for (int i = 0; i < count; i++) {
            assertEquals(i + 1, rows.get(i).rowId());
            assertEquals(List.of((long) (i + 1), "row-" + (i + 1)), rows.get(i).columns());
        }
        assertTrue(db.pageCount > 2, "expected the tree to have grown past the root page");
    }

    @Test
    void nextRowIdIsMonotonicEvenAfterDeletes() {
        int root = writer.createTableRoot();
        writer.insertRowWithId(root, 1, List.of(1L));
        writer.insertRowWithId(root, 2, List.of(2L));
        assertEquals(3, writer.nextRowId(root));

        writer.deleteRows(root, Set.of(1L));
        long next = writer.nextRowId(root);
        assertTrue(next > 2, "rowids must not be reused after a delete, got " + next);
    }

    @Test
    void deleteRowsRemovesOnlyRequestedRows() {
        int root = writer.createTableRoot();
        for (long i = 1; i <= 300; i++) {
            writer.insertRowWithId(root, i, List.of(i));
        }

        Set<Long> doomed = new HashSet<>(List.of(1L, 2L, 150L, 151L, 299L, 300L));
        int removed = writer.deleteRows(root, doomed);
        assertEquals(doomed.size(), removed);

        List<BTreeReader.Row> rows = read(root);
        assertEquals(300 - doomed.size(), rows.size());
        for (BTreeReader.Row row : rows) {
            assertFalse(doomed.contains(row.rowId()), "deleted row survived: " + row.rowId());
        }

        // Rows fetched by id reflect the deletion too.
        assertNull(reader.readRowById(root, 1L));
        assertNotNull(reader.readRowById(root, 3L));
    }

    @Test
    void deleteAllRowsEmptiesTheTable() {
        int root = writer.createTableRoot();
        for (long i = 1; i <= 50; i++) {
            writer.insertRowWithId(root, i, List.of(i));
        }
        Set<Long> all = new HashSet<>();
        for (long i = 1; i <= 50; i++) {
            all.add(i);
        }
        assertEquals(50, writer.deleteRows(root, all));
        assertEquals(0, read(root).size());
    }

    @Test
    void replaceRowRewritesInPlaceAndThroughSplitPath() {
        int root = writer.createTableRoot();
        for (long i = 1; i <= 200; i++) {
            writer.insertRowWithId(root, i, List.of(i, "value-" + i));
        }

        // Shorter value: fits the existing cell, rewritten in place.
        writer.replaceRow(root, 50, List.of(50L, "x"));
        assertEquals(List.of(50L, "x"), reader.readRowById(root, 50L).columns());

        // Much longer value: does not fit the old cell (and would not fit in place in
        // the packed leaf), so the row is removed and re-inserted, possibly landing
        // on a different leaf. 800 bytes stays well within a 4096-byte page.
        String huge = "z".repeat(800);
        writer.replaceRow(root, 50, List.of(50L, huge));
        BTreeReader.Row rewritten = reader.readRowById(root, 50L);
        assertNotNull(rewritten);
        assertEquals(List.of(50L, huge), rewritten.columns());

        // Everything else is untouched.
        List<BTreeReader.Row> rows = read(root);
        assertEquals(200, rows.size());
        assertEquals(List.of(51L, "value-51"), reader.readRowById(root, 51L).columns());
    }

    @Test
    void indexAnswersRangeAndEqualitySearches() {
        int tableRoot = writer.createTableRoot();
        int indexRoot = writer.createIndexRoot();

        for (long i = 1; i <= 250; i++) {
            long key = i % 25;   // many duplicate index keys, each with its own rowid
            writer.insertIndexKey(indexRoot, List.of(key), i);
            writer.insertRowWithId(tableRoot, i, List.of(key));
        }

        byte[] exact = writer.encodeRecord(List.of(7L));
        List<Long> hits = reader.searchIndex(indexRoot, exact, 1, "=");
        assertEquals(10, hits.size(), "keys 7, 32, 57, ... should hit 10 times");
        for (long rowId : hits) {
            assertEquals(List.of(7L), reader.readRowById(tableRoot, rowId).columns());
        }

        byte[] bound = writer.encodeRecord(List.of(7L));
        List<Long> atMost = reader.searchIndex(indexRoot, bound, 1, "<=");
        // keys 1..7 appear 10x each (i%25) plus key 0 10x -> 80 entries at most 7.
        assertEquals(80, atMost.size());
        assertTrue(atMost.containsAll(hits));
    }

    @Test
    void uniquePrefixCheckSeesEarlierInserts() {
        int indexRoot = writer.createIndexRoot();
        assertFalse(writer.indexHasKeyPrefix(indexRoot, List.of(1L)));

        writer.insertIndexKey(indexRoot, List.of(1L), 1L);
        assertTrue(writer.indexHasKeyPrefix(indexRoot, List.of(1L)));
        assertFalse(writer.indexHasKeyPrefix(indexRoot, List.of(2L)));

        writer.insertIndexKey(indexRoot, List.of(2L), 2L);
        assertTrue(writer.indexHasKeyPrefix(indexRoot, List.of(2L)));
    }

    @Test
    void rebuiltIndexMatchesDirectlyBuiltIndex() {
        int tableRoot = writer.createTableRoot();
        List<BTreeReader.Row> rows = new ArrayList<>();
        for (long i = 1; i <= 300; i++) {
            long key = (i * 7) % 41;
            writer.insertRowWithId(tableRoot, i, List.of(key));
            rows.add(new BTreeReader.Row(i, List.of(key)));
        }

        // One index built key-by-key as rows arrive, one rebuilt from the row set.
        int directRoot = writer.createIndexRoot();
        for (BTreeReader.Row row : rows) {
            writer.insertIndexKey(directRoot, row.columns(), row.rowId());
        }
        int rebuiltRoot = writer.createIndexRoot();
        writer.rebuildIndexFromRows(rebuiltRoot, rows, List.of("k"), List.of("k"));

        for (long probe = 0; probe < 41; probe++) {
            byte[] key = writer.encodeRecord(List.of(probe));
            List<Long> fromDirect = reader.searchIndex(directRoot, key, 1, "=");
            List<Long> fromRebuilt = reader.searchIndex(rebuiltRoot, key, 1, "=");
            fromDirect.sort(Long::compare);
            fromRebuilt.sort(Long::compare);
            assertEquals(fromDirect, fromRebuilt, "probe key " + probe);
            assertFalse(fromDirect.isEmpty(), "probe key " + probe + " should have matches");
        }
    }

    @Test
    void freeTreeAddsTreePagesForAllocatePageReuse() {
        int root = writer.createTableRoot();
        for (long i = 1; i <= 3000; i++) {   // large enough to force interior pages
            writer.insertRowWithId(root, i, List.of(i));
        }

        int freeBefore = db.freePages().size();
        int pagesBefore = db.pageCount;
        writer.freeTree(root);
        int freed = db.freePages().size();
        assertTrue(freed > freeBefore + 10,
                "a 3000-row tree should free multiple pages, got " + freed);
        assertTrue(db.freePages().contains(root), "the root page itself is in the set");

        // allocatePage prefers freed pages instead of growing the file.
        int reused = db.allocatePage();
        assertEquals(pagesBefore, db.pageCount, "pageCount must not grow when reusing free pages");
        assertEquals(freed - 1, db.freePages().size());
        assertTrue(reused > 0);
    }

    @Test
    void standaloneReaderViewsTheDatabaseMappingDirectly() {
        // A BTreeReader built straight from the mapped buffer (no Database wrapper,
        // as used by tests and tools) sees exactly what the writer produced.
        int root = writer.createTableRoot();
        writer.insertRowWithId(root, 1, List.of("hello"));

        BTreeReader direct = new BTreeReader(db.memoryMap, db.pageSize);
        assertEquals(List.of("hello"), direct.readRowById(root, 1L).columns());
        assertEquals(1, direct.readTable(root).size());
    }
}
