package personal.projects.sqlite.benchmark;

import personal.projects.sqlite.AeroSQL;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Performance benchmark comparing classic SQLite (the {@code sqlite3} CLI) against AeroSQL.
 *
 * <p>Both engines run the same workload: {@code CREATE TABLE}, a bulk multi-row insert,
 * and a full {@code SELECT *}. SQLite runs with {@code journal_mode=MEMORY} and
 * {@code synchronous=OFF} to mirror AeroSQL's in-memory, no-fsync write path.
 *
 * <p>Run with: {@code java -cp target/classes personal.projects.sqlite.benchmark.BenchmarkRunner [dir]}
 */
public class BenchmarkRunner {

    private static final int WARMUP = 1;
    private static final int RUNS = 3;
    private static final String PRAGMAS =
            "PRAGMA journal_mode=MEMORY;\n"
          + "PRAGMA synchronous=OFF;\n";

    private static final PrintStream sink = new PrintStream(OutputStream.nullOutputStream());

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "bench";
        Files.createDirectories(Path.of(dir));

        System.out.println("AeroSQL vs classic SQLite");
        System.out.println("Workload: CREATE TABLE + bulk INSERT + SELECT *");
        System.out.println("SQLite: journal_mode=MEMORY, synchronous=OFF (matches AeroSQL's no-fsync writes)");
        System.out.printf("%-9s %-14s %-14s %-9s %-14s %-14s %-9s%n",
                "rows", "sqlite insert", "aerosql insert", "ratio",
                "sqlite select", "aerosql select", "ratio");
        System.out.flush();

        for (int rows : new int[]{500, 1_000, 5_000}) {
            benchmark(dir, rows);
            System.out.flush();
        }
    }

    private static void benchmark(String dir, int rows) throws Exception {
        String sqliteDb = dir + "/classic.db";
        String aeroDb = dir + "/aerosql.db";

        List<Long> sqliteInsertMs = new ArrayList<>();
        List<Long> aeroInsertMs = new ArrayList<>();
        List<Long> sqliteSelectMs = new ArrayList<>();
        List<Long> aeroSelectMs = new ArrayList<>();

        for (int i = 0; i < WARMUP + RUNS; i++) {
            // --- classic SQLite ---
            long t = System.nanoTime();
            Files.deleteIfExists(Path.of(sqliteDb));
            runSqlite(sqliteDb, sqliteInsertScript(rows));
            if (i >= WARMUP) sqliteInsertMs.add(System.nanoTime() - t);

            t = System.nanoTime();
            runSqlite(sqliteDb, sqliteSelectScript());
            if (i >= WARMUP) sqliteSelectMs.add(System.nanoTime() - t);

            // --- AeroSQL ---
            Files.deleteIfExists(Path.of(aeroDb));
            t = System.nanoTime();
            aeroInsert(aeroDb, rows);
            if (i >= WARMUP) aeroInsertMs.add(System.nanoTime() - t);

            t = System.nanoTime();
            aeroSelect(aeroDb);
            if (i >= WARMUP) aeroSelectMs.add(System.nanoTime() - t);
        }

        double si = median(sqliteInsertMs) / 1e6;
        double ai = median(aeroInsertMs) / 1e6;
        double ss = median(sqliteSelectMs) / 1e6;
        double ase = median(aeroSelectMs) / 1e6;

        System.out.printf("%-9d %-14.2f %-14.2f %-9.2f %-14.2f %-14.2f %-9.2f%n",
                rows, si, ai, ai / si, ss, ase, ase / ss);
    }

    // ===================== AeroSQL workload =====================

    private static void aeroInsert(String aeroDb, int rows) throws Exception {
        try (AeroSQL app = new AeroSQL(aeroDb)) {
            quietRun(() -> app.runCommand("CREATE TABLE bench (id INTEGER, name TEXT)"));
            for (int i = 1; i <= rows; i++) {
                int r = i;
                quietRun(() -> app.runCommand("INSERT INTO bench VALUES (" + r + ", 'row-" + r + "')"));
            }
        }
    }

    private static void aeroSelect(String aeroDb) throws Exception {
        try (AeroSQL app = new AeroSQL(aeroDb)) {
            quietRun(() -> app.runCommand("SELECT * FROM bench"));
        }
    }

    private static void quietRun(Runnable r) {
        PrintStream original = System.out;
        System.setOut(sink);
        try {
            r.run();
        } finally {
            System.setOut(original);
        }
    }

    // ===================== classic SQLite workload =====================

    private static String sqliteInsertScript(int rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(PRAGMAS);
        sb.append("DROP TABLE IF EXISTS bench;\n");
        sb.append("CREATE TABLE bench (id INTEGER, name TEXT);\n");
        for (int i = 1; i <= rows; i++) {
            sb.append("INSERT INTO bench VALUES (").append(i).append(", 'row-").append(i).append("');\n");
        }
        return sb.toString();
    }

    private static String sqliteSelectScript() {
        return PRAGMAS + "SELECT * FROM bench;\n";
    }

    private static void runSqlite(String sqliteDb, String script) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", sqliteDb);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = pb.start();
        try (OutputStream out = process.getOutputStream()) {
            out.write(script.getBytes(StandardCharsets.UTF_8));
        }
        if (process.waitFor() != 0) {
            throw new IOException("sqlite3 exited with code " + process.exitValue());
        }
    }

    // ===================== helpers =====================

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        return sorted.get(sorted.size() / 2);
    }
}