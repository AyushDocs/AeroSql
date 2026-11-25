package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.MappedByteBuffer;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

/**
 * End-to-end tests: parsed statements executed through
 * {@link Database#execute(Statement)} against a fresh database file.
 */
class ParserIntegrationTest {

    @TempDir
    java.nio.file.Path dbDir;

    private Database openDb() throws IOException {
        return Database.open(Files.createTempFile(dbDir, "aerosql-it", ".db").toString());
    }

    private CommandResult exec(Database db, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        assertEquals(1, statements.size(), "expected one statement in: " + sql);
        CommandResult result = db.execute(statements.get(0));
        assertTrue(result.isSuccess(), () -> sql + " -> " + result.output());
        return result;
    }

    /** Strips ANSI color escapes so digit-position assertions see only table content. */
    private static String plain(String s) {
        return s.replaceAll("\\[[0-9;]*m", "");
    }

    @Test
    void createInsertAndSelectAll() throws IOException {
        try (Database db = openDb()) {
            assertTrue(exec(db, "CREATE TABLE t (a INTEGER, b TEXT)").isSuccess());
            exec(db, "INSERT INTO t VALUES (1, 'hello')");
            exec(db, "INSERT INTO t VALUES (2, 'world')");

            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("hello"), result.output());
            assertTrue(result.output().contains("world"), result.output());
        }
    }

    @Test
    void selectProjectionAndWhere() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t (a, b) VALUES (10, 'x')");
            exec(db, "INSERT INTO t (a, b) VALUES (20, 'y')");

            CommandResult result = exec(db, "SELECT b FROM t WHERE a = 10");
            assertTrue(result.output().contains("x"), result.output());
            assertFalse(result.output().contains("y"), result.output());
        }
    }

    @Test
    void createIndexAndSelectThroughIndex() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (7, 'seven')");

            CommandResult indexResult = exec(db, "CREATE INDEX idx_a ON t (a)");
            assertTrue(indexResult.output().contains("idx_a"), indexResult.output());

            // The index is registered in the schema b-tree.
            BTreeReader reader = new BTreeReader(db.memoryMap, db.pageSize);
            var indexEntry = reader.readTable(1).stream()
                    .filter(row -> "index".equals(row.columns().get(0)))
                    .findFirst().orElseThrow();
            assertEquals("idx_a", indexEntry.columns().get(1));

            CommandResult result = exec(db, "SELECT * FROM t WHERE a = 7");
            assertTrue(result.output().contains("seven"), result.output());

            // The index entry itself resolves the row id (the index-driven read path).
            BTreeWriter writer = new BTreeWriter(db);
            int indexRoot = (int) (long) indexEntry.columns().get(3);
            byte[] key = writer.encodeRecord(List.of(7L));
            List<Long> rowIds = reader.searchIndex(indexRoot, key, 1, "=");
            assertFalse(rowIds.isEmpty(), "expected the index to resolve the row for a = 7");
            var tableEntry = reader.readTable(1).stream()
                    .filter(r -> "table".equals(r.columns().get(0)) && "t".equalsIgnoreCase((String) r.columns().get(1)))
                    .findFirst().orElseThrow();
            BTreeReader.Row row = reader.readRowById((int) (long) tableEntry.columns().get(3), rowIds.get(0));
            assertTrue(row != null, "expected the index-resolved row to exist in the table");
        }
    }

    @Test
    void parseSemicolonSeparatedStatements() throws IOException {
        try (Database db = openDb()) {
            List<Statement> statements = SqlParser.parse("CREATE TABLE t (a); INSERT INTO t VALUES (1)");
            assertEquals(2, statements.size());
            for (Statement statement : statements) {
                assertTrue(db.execute(statement).isSuccess());
            }
            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("1"), result.output());
        }
    }

    @Test
    void insertIntoWithoutColumnListPadsMissingValues() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (5)");
            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("5"), result.output());
        }
    }

    @Test
    void multiRowInsert() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            CommandResult result = exec(db, "INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            assertTrue(result.output().contains("3 rows inserted"), result.output());

            CommandResult all = exec(db, "SELECT * FROM t");
            assertTrue(all.output().contains("a"), all.output());
            assertTrue(all.output().contains("b"), all.output());
            assertTrue(all.output().contains("c"), all.output());

            // Rowids are assigned sequentially across the batch.
            CommandResult rows = exec(db, "SELECT rowid, a FROM t WHERE a = 3");
            assertTrue(rows.output().contains("3"), rows.output());
        }
    }

    @Test
    void orderByAscDescLimitAndOffset() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (3, 'c'), (1, 'a'), (2, 'b'), (4, 'd')");

            CommandResult desc = exec(db, "SELECT a FROM t ORDER BY a DESC");
            String out = plain(desc.output());
            assertTrue(out.contains("4") && out.contains("3") && out.contains("2") && out.contains("1"), out);
            assertTrue(out.indexOf('4') < out.indexOf('3')
                    && out.indexOf('3') < out.indexOf('2')
                    && out.indexOf('2') < out.indexOf('1'), out);

            CommandResult asc = exec(db, "SELECT a FROM t ORDER BY a ASC LIMIT 2");
            out = plain(asc.output());
            assertTrue(out.indexOf('1') < out.indexOf('2'), out);
            assertFalse(out.contains("3"), out);
            assertFalse(out.contains("4"), out);

            CommandResult window = exec(db, "SELECT a FROM t ORDER BY a LIMIT 2 OFFSET 1");
            out = plain(window.output());
            assertTrue(out.indexOf('2') < out.indexOf('3'), out);
            assertFalse(out.contains("1"), out);
            assertFalse(out.contains("4"), out);

            CommandResult byText = exec(db, "SELECT b FROM t ORDER BY b LIMIT 1");
            assertTrue(plain(byText.output()).contains("a"), byText.output());
        }
    }

    @Test
    void distinctInAndBetween() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (1, 'x'), (2, 'x'), (3, 'y'), (4, 'z'), (5, NULL)");

            // DISTINCT collapses the two 'x' rows to one.
            CommandResult distinct = exec(db, "SELECT DISTINCT b FROM t");
            String out = plain(distinct.output());
            assertEquals(1, countOccurrences(out, "x"), out);
            assertTrue(out.contains("y") && out.contains("z"), out);

            // IN / NOT IN on the projected column.
            out = plain(exec(db, "SELECT a FROM t WHERE a IN (2, 4)").output());
            assertTrue(out.contains("2") && out.contains("4"), out);
            assertFalse(out.contains("1") && out.contains("3"), out);

            out = plain(exec(db, "SELECT a FROM t WHERE a NOT IN (2, 4)").output());
            assertTrue(out.contains("1") && out.contains("3") && out.contains("5"), out);
            assertFalse(out.contains("2") || out.contains("4"), out);

            // A NULL in the IN list never matches rows outside the list (SQL three-valued logic).
            out = plain(exec(db, "SELECT a FROM t WHERE a IN (2, NULL)").output());
            assertTrue(out.contains("2"), out);
            assertFalse(out.contains("1"), out);

            // BETWEEN / NOT BETWEEN.
            out = plain(exec(db, "SELECT a FROM t WHERE a BETWEEN 2 AND 4").output());
            assertTrue(out.contains("2") && out.contains("3") && out.contains("4"), out);
            assertFalse(out.contains("1") || out.contains("5"), out);

            out = plain(exec(db, "SELECT a FROM t WHERE a NOT BETWEEN 2 AND 4").output());
            assertTrue(out.contains("1") && out.contains("5"), out);
            assertFalse(out.contains("2") || out.contains("3") || out.contains("4"), out);
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @Test
    void updateRowsWithWhere() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (1, 'one')");
            exec(db, "INSERT INTO t VALUES (2, 'two')");
            exec(db, "INSERT INTO t VALUES (3, 'three')");

            CommandResult result = exec(db, "UPDATE t SET b = 'changed' WHERE a >= 2");
            assertTrue(result.output().contains("2 rows updated"), result.output());

            CommandResult selected = exec(db, "SELECT b FROM t WHERE a = 1");
            assertTrue(selected.output().contains("one"), selected.output());
            assertFalse(selected.output().contains("changed"), selected.output());
            CommandResult changed = exec(db, "SELECT b FROM t WHERE a = 3");
            assertTrue(changed.output().contains("changed"), changed.output());
        }
    }

    @Test
    void updateWithColumnOperandAndNull() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b INTEGER)");
            exec(db, "INSERT INTO t VALUES (7, 1)");
            exec(db, "INSERT INTO t VALUES (8, 2)");

            // b = a copies the column value; a = NULL writes SQL NULL.
            exec(db, "UPDATE t SET b = a WHERE a = 7");
            exec(db, "UPDATE t SET a = NULL WHERE a = 8");

            CommandResult copy = exec(db, "SELECT b FROM t WHERE a = 7");
            assertTrue(copy.output().contains("7"), copy.output());
            CommandResult nulled = exec(db, "SELECT a FROM t WHERE b = 2");
            assertTrue(nulled.output().contains("Empty set") || !nulled.output().contains("8"), nulled.output());
        }
    }

    @Test
    void updateMaintainsIndex() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (1, 'old')");
            exec(db, "CREATE INDEX idx_a ON t (a)");

            exec(db, "UPDATE t SET a = 42 WHERE b = 'old'");

            // The rebuilt index resolves the NEW key to the row (index-driven read).
            CommandResult viaIndex = exec(db, "SELECT b FROM t WHERE a = 42");
            assertTrue(viaIndex.output().contains("old"), viaIndex.output());

            // And the OLD key no longer resolves anything.
            CommandResult stale = exec(db, "SELECT b FROM t WHERE a = 1");
            assertTrue(stale.output().contains("Empty set"), stale.output());
        }
    }

    @Test
    void deleteRowsWithAndWithoutWhere() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (1, 'keep')");
            exec(db, "INSERT INTO t VALUES (2, 'drop')");
            exec(db, "INSERT INTO t VALUES (3, 'drop')");

            CommandResult result = exec(db, "DELETE FROM t WHERE b = 'drop'");
            assertTrue(result.output().contains("2 rows deleted"), result.output());

            CommandResult remaining = exec(db, "SELECT b FROM t");
            assertTrue(remaining.output().contains("keep"), remaining.output());
            assertFalse(remaining.output().contains("drop"), remaining.output());

            CommandResult rest = exec(db, "DELETE FROM t");
            assertTrue(rest.output().contains("1 row deleted"), rest.output());
            CommandResult empty = exec(db, "SELECT * FROM t");
            assertTrue(empty.output().contains("Empty set"), empty.output());
        }
    }

    @Test
    void deleteMaintainsIndex() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (5, 'five')");
            exec(db, "INSERT INTO t VALUES (6, 'six')");
            exec(db, "CREATE INDEX idx_a ON t (a)");

            exec(db, "DELETE FROM t WHERE a = 5");

            // The index no longer resolves the deleted key.
            CommandResult gone = exec(db, "SELECT b FROM t WHERE a = 5");
            assertTrue(gone.output().contains("Empty set"), gone.output());
            // The surviving key still does.
            CommandResult alive = exec(db, "SELECT b FROM t WHERE a = 6");
            assertTrue(alive.output().contains("six"), alive.output());
        }
    }

    @Test
    void dropIndexRemovesSchemaEntry() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER)");
            exec(db, "INSERT INTO t VALUES (1)");
            exec(db, "CREATE INDEX idx_a ON t (a)");

            exec(db, "DROP INDEX idx_a");

            BTreeReader reader = new BTreeReader(db.memoryMap, db.pageSize);
            boolean indexGone = reader.readTable(1).stream()
                    .noneMatch(row -> "index".equals(row.columns().get(0)));
            assertTrue(indexGone, "expected no index entries left in sqlite_master");

            // The table itself is untouched and still queryable.
            CommandResult result = exec(db, "SELECT * FROM t WHERE a = 1");
            assertTrue(result.output().contains("1"), result.output());
        }
    }

    @Test
    void growsMappingBeyondHeadroomAndPersistsData() throws IOException {
        String path = Files.createTempFile(dbDir, "aerosql-grow", ".db").toString();
        try (Database db = Database.open(path)) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (1, 'before')");

            // Advance to the edge of the mapped headroom: the next allocation must re-map.
            while ((long) (db.pageCount + 1) * db.pageSize <= db.memoryMap.capacity()) {
                db.allocatePage();
            }
            long capacityBefore = db.memoryMap.capacity();
            MappedByteBuffer mapBefore = db.memoryMap;

            // CREATE TABLE allocates its root page mid-statement -> triggers the re-map
            // while the writer/reader of that very statement are live.
            exec(db, "CREATE TABLE t2 (x INTEGER)");
            exec(db, "INSERT INTO t2 VALUES (9)");

            assertNotSame(mapBefore, db.memoryMap, "expected the database to be re-mapped");
            assertTrue(db.memoryMap.capacity() > capacityBefore, "mapping should have grown");

            // Pre-growth data and post-growth schema writes are both visible.
            CommandResult before = exec(db, "SELECT b FROM t WHERE a = 1");
            assertTrue(before.output().contains("before"), before.output());
            CommandResult after = exec(db, "SELECT x FROM t2");
            assertTrue(after.output().contains("9"), after.output());
        }

        // Re-open: everything written through the grown mapping persisted to the file.
        try (Database db = Database.open(path)) {
            CommandResult result = exec(db, "SELECT b FROM t");
            assertTrue(result.output().contains("before"), result.output());
            CommandResult t2 = exec(db, "SELECT x FROM t2");
            assertTrue(t2.output().contains("9"), t2.output());
        }
    }

    @Test
    void dropFreesTreePagesForReuseByNewTables() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER)");
            exec(db, "INSERT INTO t VALUES (1), (2), (3)");
            for (long i = 4; i <= 200; i++) {
                exec(db, "INSERT INTO t VALUES (" + i + ")");
            }
            assertTrue(db.freePages().isEmpty());
            int pagesBefore = db.pageCount;

            exec(db, "DROP TABLE t");
            assertFalse(db.freePages().isEmpty(), "DROP must put the dropped tree on the free set");

            // A new table of the same size must not force the file to grow past pagesBefore.
            exec(db, "CREATE TABLE t2 (a INTEGER)");
            for (long i = 1; i <= 200; i++) {
                exec(db, "INSERT INTO t2 VALUES (" + i + ")");
            }
            assertTrue(db.pageCount <= pagesBefore + 1,
                    "expected pages to be reused after DROP, pageCount=" + db.pageCount);
            CommandResult check = exec(db, "SELECT a FROM t2 WHERE a = 200");
            assertTrue(check.output().contains("200"), check.output());
        }
    }

    @Test
    void dropTableRemovesTableAndItsIndexes() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER)");
            exec(db, "INSERT INTO t VALUES (1)");
            exec(db, "CREATE INDEX idx_a ON t (a)");

            exec(db, "DROP TABLE t");

            BTreeReader reader = new BTreeReader(db.memoryMap, db.pageSize);
            assertTrue(reader.readTable(1).isEmpty(), "expected sqlite_master to be empty");

            // Selecting from a dropped table fails with "no such table".
            List<Statement> statements = SqlParser.parse("SELECT * FROM t");
            assertThrows(Exception.class, () -> db.execute(statements.get(0)));

            // DROP IF EXISTS on a missing table is a no-op success.
            assertTrue(exec(db, "DROP TABLE IF EXISTS t").isSuccess());
            // Without IF EXISTS it fails.
            List<Statement> again = SqlParser.parse("DROP TABLE t");
            assertFalse(db.execute(again.get(0)).isSuccess(), "expected failure for missing table");
        }
    }
}
