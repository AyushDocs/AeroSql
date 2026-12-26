package personal.projects.sqlite.recovery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

class DatabaseRecoveryTest {

    @TempDir
    Path dir;

    private Path createDatabase() throws IOException {
        Path db = Files.createTempFile(dir, "recover", ".db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(database, "INSERT INTO t VALUES (1, 'one')");
            exec(database, "INSERT INTO t VALUES (2, 'two')");
        }
        return db;
    }

    private static void exec(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), result.output());
    }

    private static String selectAll(Database database) {
        return database.execute(SqlParser.parse("SELECT * FROM t").get(0)).output();
    }

    @Test
    void repairsMissingHeaderMagic() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        System.arraycopy(new byte[16], 0, bytes, 0, 16);
        Files.write(source, bytes);

        assertThrows(IOException.class, () -> Database.open(source.toString()));

        Path target = dir.resolve("magic-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertTrue(report.headerRepaired());
        assertArrayEquals("SQLite format 3\0".getBytes(StandardCharsets.US_ASCII),
                Arrays.copyOf(Files.readAllBytes(target), 16));
        try (Database database = Database.open(target.toString())) {
            String output = selectAll(database);
            assertTrue(output.contains("one"), output);
            assertTrue(output.contains("two"), output);
        }
    }

    @Test
    void repairsInvalidPageSizeInHeader() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        bytes[16] = 0x12;
        bytes[17] = 0x34;
        Files.write(source, bytes);

        assertThrows(IOException.class, () -> Database.open(source.toString()));

        Path target = dir.resolve("pagesize-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertEquals(4096, report.pageSize());
        try (Database database = Database.open(target.toString())) {
            assertEquals(4096, database.pageSize());
            assertTrue(selectAll(database).contains("one"));
        }
    }

    @Test
    void repairsWrongHeaderPageCountWithoutTrustingPageSize() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        // Corrupt only the header page-count field (offset 28): the page-size
        // field stays 4096, but length/page-count agreement no longer holds, so
        // detection must fall back to scoring and still recover.
        bytes[28] = 0x00;
        bytes[29] = 0x00;
        bytes[30] = 0x03;
        bytes[31] = (byte) 0xE7; // 999
        Files.write(source, bytes);

        Path target = dir.resolve("pagecount-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertEquals(4096, report.pageSize());
        try (Database database = Database.open(target.toString())) {
            String output = selectAll(database);
            assertTrue(output.contains("one"), output);
            assertTrue(output.contains("two"), output);
        }
    }

    @Test
    void rebuildsDamagedSchemaPageFromScannedCells() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        bytes[100] = 0;
        Files.write(source, bytes);

        Path target = dir.resolve("schema-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertTrue(report.schemaRebuilt(), report.summary());
        assertEquals(1, report.tables(), report.summary());
        try (Database database = Database.open(target.toString())) {
            String output = selectAll(database);
            assertTrue(output.contains("one"), output);
            assertTrue(output.contains("two"), output);
        }
    }

    @Test
    void repairsZeroedPageSizeInHeader() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        bytes[16] = 0;
        bytes[17] = 0;
        Files.write(source, bytes);

        Path target = dir.resolve("pagesize-zero-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertEquals(4096, report.pageSize());
        try (Database database = Database.open(target.toString())) {
            String output = selectAll(database);
            assertTrue(output.contains("one"), output);
            assertTrue(output.contains("two"), output);
        }
    }

    @Test
    void repairsFullyZeroedHeader() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        java.util.Arrays.fill(bytes, 0, 100, (byte) 0);
        Files.write(source, bytes);

        Path target = dir.resolve("header-zero-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertEquals(4096, report.pageSize());
        assertEquals(1, report.tables(), report.summary());
        assertEquals(2, report.rows(), report.summary());
        try (Database database = Database.open(target.toString())) {
            String output = selectAll(database);
            assertTrue(output.contains("one"), output);
            assertTrue(output.contains("two"), output);
        }
    }

    @Test
    void truncatedFileKeepsHeaderPageSizeAndSchema() throws Exception {
        Path source = dir.resolve("truncated.db");
        try (Database database = Database.open(source.toString())) {
            exec(database, "CREATE TABLE t (a INTEGER, b TEXT)");
            String filler = "v".repeat(200);
            for (int i = 1; i <= 800; i++) {
                exec(database, "INSERT INTO t VALUES (" + i + ", '" + filler + i + "')");
            }
        }
        byte[] bytes = Files.readAllBytes(source);
        int pages = bytes.length / 4096;
        assertTrue(pages > 4, "expected a multi-page database, got " + pages + " pages");
        Files.write(source, java.util.Arrays.copyOf(bytes, (pages / 2) * 4096));

        Path target = dir.resolve("truncated-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        // Header is intact in a truncated file, so its page size must be trusted
        // (scoring-based inference previously mis-detected 1024 here).
        assertEquals(4096, report.pageSize(), report.summary());
        assertEquals(1, report.tables(), report.summary());
        assertTrue(report.rows() > 0 && report.rows() < 800, report.summary());
    }

    @Test
    void refusesToOverwriteTheSourceDatabase() throws Exception {
        Path source = createDatabase();
        assertThrows(IOException.class, () -> DatabaseRecovery.recover(source, source));
    }

    @Test
    void ignoresTrailingPagesBeyondHeaderPageCount() throws Exception {
        Path source = createDatabase();
        byte[] bytes = Files.readAllBytes(source);
        Files.write(source, Arrays.copyOf(bytes, bytes.length + 256 * 4096));

        Path target = dir.resolve("padded-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertEquals(2, report.pageCount());
        assertEquals(2 * 4096, Files.size(target));
        try (Database database = Database.open(target.toString())) {
            assertTrue(selectAll(database).contains("one"));
        }
    }

    @Test
    void initializesSchemaForEmptyFile() throws Exception {
        Path source = dir.resolve("empty.db");
        Files.write(source, new byte[0]);

        Path target = dir.resolve("empty-recovered.db");
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);

        assertTrue(report.schemaInitialized(), report.summary());
        assertEquals(0, report.tables());
        try (Database database = Database.open(target.toString())) {
            assertEquals(1, database.pageCount());
        }
    }
}
