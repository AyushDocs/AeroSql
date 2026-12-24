import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;

/**
 * Benchmark / verification harness. Not part of the engine (lives outside src/).
 * Modes:
 *   verify  <db> <keysFile> <nLookups>
 *   measure <sizeLabel> <indexedDb> <noidxDb> <keysFile> <csvOut>
 *   prove   <indexedDb> <noidxDb> <keysFile> <nLookups>   (reads optional counters via reflection)
 *
 * AeroSQL path per lookup: SqlParser.parse(sql) + Database.execute(statement)
 * (same parse+execute as AeroSQL.runCommand, minus stdout printing; the
 *  CommandResult output string is consumed into a sink checksum).
 * SQLite path per lookup: JDBC PreparedStatement reused, all rows consumed.
 */
public class BenchHarness {
    static long sink = 0;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) { System.err.println("usage: verify|measure|prove ..."); System.exit(2); }
        switch (args[0]) {
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]), Integer.parseInt(args[3]));
            case "prove" -> prove(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Integer.parseInt(args[4]));
            case "measure" -> measure(args[1], Path.of(args[2]), Path.of(args[3]), Path.of(args[4]), Path.of(args[5]));
            default -> { System.err.println("unknown mode " + args[0]); System.exit(2); }
        }
    }

    static List<Long> readKeys(Path f) throws IOException {
        List<Long> ks = new ArrayList<>();
        for (String line : Files.readAllLines(f)) if (!line.isBlank()) ks.add(Long.parseLong(line.trim()));
        return ks;
    }

    // Parse AeroSQL ConsoleTable output into "rowid|k|payload" strings (id col is NULL for INTEGER PRIMARY KEY).
    static List<String> parseAeroRows(String output) {
        List<String> rows = new ArrayList<>();
        if (output.equals("Empty set.")) return rows;
        for (String line : output.split("\n")) {
            if (!line.contains("│")) continue;
            String[] parts = line.split("│");
            // parts: "", rowid, id, k, payload, ""  (header line also matches; skip by header names)
            if (parts.length < 5) continue;
            String rowid = parts[1].trim(), k = parts[3].trim(), payload = parts[4].trim();
            if (rowid.equals("rowid")) continue;
            rows.add(rowid + "|" + k + "|" + payload);
        }
        rows.sort(java.util.Comparator.comparingLong(s -> Long.parseLong(s.split("\\|")[0])));
        return rows;
    }

    static List<String> sqliteRows(Connection c, long key) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM t WHERE k = ? ORDER BY id")) {
            ps.setLong(1, key);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(rs.getLong(1) + "|" + rs.getLong(2) + "|" + rs.getString(3));
            }
            return rows;
        }
    }

    static void verify(Path db, Path keysFile, int n) throws Exception {
        List<Long> keys = readKeys(keysFile).subList(0, n);
        String url = "jdbc:sqlite:file:" + db.toAbsolutePath() + "?mode=ro";
        int mismatches = 0;
        try (Connection c = DriverManager.getConnection(url);
             Database aero = Database.open(db.toString())) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT sqlite_version()")) {
                rs.next(); System.out.println("sqlite_jdbc_version=" + rs.getString(1));
            }
            for (long key : keys) {
                var stmts = SqlParser.parse("SELECT * FROM t WHERE k = " + key);
                CommandResult r = aero.execute(stmts.get(0));
                if (!r.success()) { System.out.println("AEROSQL_ERROR key=" + key + " " + r.output()); mismatches++; continue; }
                List<String> a = parseAeroRows(r.output());
                List<String> s = sqliteRows(c, key);
                if (!a.equals(s)) {
                    mismatches++;
                    System.out.println("MISMATCH key=" + key + "\n  aero=" + a + "\n  sqlite=" + s);
                }
            }
        }
        System.out.println("verify db=" + db + " lookups=" + n + " mismatches=" + mismatches + (mismatches == 0 ? " PASS" : " FAIL"));
        if (mismatches > 0) System.exit(1);
    }

    static long counter(String className, String fieldName) {
        try {
            Field f = Class.forName(className).getField(fieldName);
            Object v = f.get(null);
            if (v instanceof AtomicLong a) return a.get();
            if (f.getType() == long.class) return f.getLong(null);
            return -1;
        } catch (Exception e) {
            return -999;
        }
    }

    static void prove(Path indexedDb, Path noidxDb, Path keysFile, int n) throws Exception {
        List<Long> keys = readKeys(keysFile).subList(0, n);
        System.out.println("counters before: SelectCommand.INDEX_PLAN_USED=" + counter("personal.projects.sqlite.commands.SelectCommand", "INDEX_PLAN_USED")
                + " FULL_SCAN_USED=" + counter("personal.projects.sqlite.commands.SelectCommand", "FULL_SCAN_USED")
                + " BTreeReader.PRUNED_EXACT_CALLS=" + counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_EXACT_CALLS")
                + " BTreeReader.PRUNED_PAGES_VISITED=" + counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_PAGES_VISITED")
                + " (-999/-1 = counter not present in this build)");
        for (Path db : new Path[]{indexedDb, noidxDb}) {
            long ip0 = counter("personal.projects.sqlite.commands.SelectCommand", "INDEX_PLAN_USED");
            long fs0 = counter("personal.projects.sqlite.commands.SelectCommand", "FULL_SCAN_USED");
            long pe0 = counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_EXACT_CALLS");
            long pp0 = counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_PAGES_VISITED");
            long used = 0;
            try (Database aero = Database.open(db.toString())) {
                for (long key : keys) {
                    CommandResult r = aero.execute(SqlParser.parse("SELECT * FROM t WHERE k = " + key).get(0));
                    if (!r.success()) throw new IllegalStateException("lookup failed key=" + key + ": " + r.output());
                    sink += r.output().hashCode();
                }
            }
            System.out.printf("prove db=%s lookups=%d INDEX_PLAN_USED_delta=%d FULL_SCAN_USED_delta=%d PRUNED_EXACT_CALLS_delta=%d PRUNED_PAGES_VISITED_delta=%d%n",
                    db, n,
                    counter("personal.projects.sqlite.commands.SelectCommand", "INDEX_PLAN_USED") - ip0,
                    counter("personal.projects.sqlite.commands.SelectCommand", "FULL_SCAN_USED") - fs0,
                    counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_EXACT_CALLS") - pe0,
                    counter("personal.projects.sqlite.entities.BTreeReader", "PRUNED_PAGES_VISITED") - pp0);
        }
        System.out.println("sink=" + sink);
    }

    // ---- timing ----

    static double median(List<Double> v) {
        List<Double> s = new ArrayList<>(v); Collections.sort(s);
        return s.get(s.size() / 2);
    }

    static void aeroBatch(Database db, List<String> sqls) {
        for (String sql : sqls) {
            CommandResult r = db.execute(SqlParser.parse(sql).get(0));
            if (!r.success()) throw new IllegalStateException("lookup failed: " + r.output());
            sink += r.output().hashCode();
        }
    }

    static void sqliteBatch(PreparedStatement ps, List<Long> keys) throws Exception {
        for (long key : keys) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) sink += rs.getLong(1) * 31L + rs.getLong(2) + rs.getString(3).hashCode();
            }
        }
    }

    static final int WARMUP = 2, TIMED = 7;

    static void runCell(StringBuilder csv, String size, String cell, int lookupsPerBatch,
                        Runnable batch) {
        List<Double> us = new ArrayList<>();
        for (int i = 0; i < WARMUP; i++) batch.run();
        for (int i = 0; i < TIMED; i++) {
            long t0 = System.nanoTime();
            batch.run();
            long elapsedNs = System.nanoTime() - t0;
            double perLookupUs = elapsedNs / 1000.0 / lookupsPerBatch;
            us.add(perLookupUs);
            csv.append(String.format("%s,%s,%d,%d,timed,%d,%d,%.3f%n", size, cell, lookupsPerBatch, i + 1, lookupsPerBatch, elapsedNs, perLookupUs));
            System.out.printf("  %s batch%d: %.1f us/lookup (%d ns total)%n", cell, i + 1, perLookupUs, elapsedNs);
        }
        List<Double> sorted = new ArrayList<>(us); Collections.sort(sorted);
        System.out.printf("CELL size=%s cell=%s lookups=%d median_us=%.3f min_us=%.3f max_us=%.3f%n",
                size, cell, lookupsPerBatch, median(us), sorted.get(0), sorted.get(sorted.size() - 1));
    }

    static void measure(String size, Path indexedDb, Path noidxDb, Path keysFile, Path csvOut) throws Exception {
        List<Long> keys = readKeys(keysFile);
        List<Long> scanKeys = keys.subList(0, 20);
        List<String> indexedSql = new ArrayList<>(), scanSql = new ArrayList<>();
        for (long k : keys) indexedSql.add("SELECT * FROM t WHERE k = " + k);
        for (long k : scanKeys) scanSql.add("SELECT * FROM t WHERE k = " + k);

        StringBuilder csv = new StringBuilder("size,cell,lookups_per_batch,batch_index,phase,lookups,elapsed_ns,us_per_lookup\n");

        System.out.println("== AeroSQL indexed (" + size + ", db open once) ==");
        try (Database db = Database.open(indexedDb.toString())) {
            runCell(csv, size, "aerosql_indexed", 1000, () -> aeroBatch(db, indexedSql));
        }
        System.out.println("== SQLite indexed via JDBC PreparedStatement (" + size + ") ==");
        String url = "jdbc:sqlite:file:" + indexedDb.toAbsolutePath() + "?mode=ro";
        try (Connection c = DriverManager.getConnection(url);
             PreparedStatement ps = c.prepareStatement("SELECT * FROM t WHERE k = ?")) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT sqlite_version()")) {
                rs.next(); System.out.println("sqlite_jdbc_version=" + rs.getString(1));
            }
            runCell(csv, size, "sqlite_indexed", 1000, () -> {
                try { sqliteBatch(ps, keys); } catch (Exception e) { throw new RuntimeException(e); }
            });
        }
        System.out.println("== AeroSQL full scan, no-index copy (" + size + ", 20 lookups/batch) ==");
        try (Database db = Database.open(noidxDb.toString())) {
            runCell(csv, size, "aerosql_fullscan", 20, () -> aeroBatch(db, scanSql));
        }
        Files.writeString(csvOut, csv);
        System.out.println("wrote " + csvOut + " sink=" + sink);
    }
}
