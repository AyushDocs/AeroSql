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

public class BenchmarkRunner {

    private static final int WARMUP = 1;
    private static final String PRAGMAS =
            "PRAGMA journal_mode=MEMORY;\n"
          + "PRAGMA synchronous=OFF;\n";

    private static final PrintStream sink = new PrintStream(OutputStream.nullOutputStream());

    private record Config(String dir, int runs, int[] rowCounts, int lookups, Path csvPath) {}

    public static void main(String[] args) throws Exception {
        Config config = parseArgs(args);
        requireSqlite3();

        Files.createDirectories(Path.of(config.dir()));
        if (config.csvPath() != null) {
            Files.createDirectories(config.csvPath().toAbsolutePath().getParent());
            Files.writeString(config.csvPath(),
                    "section,rows,lookups,sqlite_insert_ms,aerosql_insert_ms,insert_ratio,"
                            + "sqlite_select_ms,aerosql_select_ms,select_ratio,"
                            + "sqlite_lookup_ms,aerosql_lookup_ms,lookup_ratio\n");
        }

        System.out.println("AeroSQL vs classic SQLite");
        System.out.println("Workload: CREATE TABLE + bulk INSERT + SELECT *");
        System.out.println("SQLite: journal_mode=MEMORY, synchronous=OFF (matches AeroSQL's no-fsync writes)");
        System.out.printf("%-9s %-14s %-14s %-9s %-14s %-14s %-9s%n",
                "rows", "sqlite insert", "aerosql insert", "ratio",
                "sqlite select", "aerosql select", "ratio");
        System.out.flush();

        for (int rows : config.rowCounts()) {
            benchmark(config.dir(), rows, config.runs(), config.csvPath());
            System.out.flush();
        }

        System.out.println();
        System.out.println("Indexed point lookup: " + config.lookups()
                + " equality lookups on indexed column 'name' (keys spread over the table)");
        System.out.printf("%-9s %-14s %-14s %-9s %-14s%n",
                "rows", "sqlite lookup", "aerosql lookup", "ratio", "aero us/lookup");
        System.out.flush();
        for (int rows : config.rowCounts()) {
            benchmarkLookup(config.dir(), rows, config.runs(), config.lookups(), config.csvPath());
            System.out.flush();
        }

        if (config.csvPath() != null) {
            System.out.println("Results written to " + config.csvPath());
        }
    }

    private static Config parseArgs(String[] args) {
        String dir = "bench";
        int runs = 3;
        int[] rowCounts = {500, 1_000, 5_000};
        int lookups = 1_000;
        Path csvPath = null;
        for (String arg : args) {
            if (arg.startsWith("--runs=")) {
                runs = Integer.parseInt(arg.substring("--runs=".length()));
            } else if (arg.startsWith("--lookups=")) {
                lookups = Integer.parseInt(arg.substring("--lookups=".length()));
            } else if (arg.startsWith("--rows=")) {
                rowCounts = parseRowCounts(arg.substring("--rows=".length()));
            } else if (arg.startsWith("--csv=")) {
                csvPath = Path.of(arg.substring("--csv=".length()));
            } else if (arg.startsWith("--")) {
                System.err.println("Unknown option: " + arg);
                printUsage();
                System.exit(2);
            } else {
                dir = arg;
            }
        }
        if (runs < 1 || lookups < 1 || rowCounts.length == 0) {
            System.err.println("Invalid benchmark configuration");
            printUsage();
            System.exit(2);
        }
        return new Config(dir, runs, rowCounts, lookups, csvPath);
    }

    private static int[] parseRowCounts(String value) {
        try {
            String[] parts = value.split(",");
            int[] counts = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                counts[i] = Integer.parseInt(parts[i].trim());
                if (counts[i] < 1) throw new NumberFormatException("row count must be positive");
            }
            return counts;
        } catch (NumberFormatException e) {
            System.err.println("Invalid --rows value: " + value);
            printUsage();
            System.exit(2);
            return new int[0];
        }
    }

    private static void printUsage() {
        System.err.println("Usage: BenchmarkRunner [dir] [--runs=N] [--rows=500,1000,5000] [--lookups=N] [--csv=path]");
    }

    private static void requireSqlite3() throws IOException, InterruptedException {
        try {
            Process check = new ProcessBuilder("sqlite3", "--version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (check.waitFor() != 0) {
                throw new IOException("sqlite3 exited with code " + check.exitValue());
            }
        } catch (IOException e) {
            System.err.println("sqlite3 CLI not found on PATH. Install SQLite (e.g. apt install sqlite3) to benchmark.");
            System.exit(1);
        }
    }

    private static void benchmark(String dir, int rows, int runs, Path csvPath) throws Exception {
        String sqliteDb = dir + "/classic.db";
        String aeroDb = dir + "/aerosql.db";

        List<Long> sqliteInsertMs = new ArrayList<>();
        List<Long> aeroInsertMs = new ArrayList<>();
        List<Long> sqliteSelectMs = new ArrayList<>();
        List<Long> aeroSelectMs = new ArrayList<>();

        for (int i = 0; i < WARMUP + runs; i++) {
            long t = System.nanoTime();
            Files.deleteIfExists(Path.of(sqliteDb));
            runSqlite(sqliteDb, sqliteInsertScript(rows));
            if (i >= WARMUP) sqliteInsertMs.add(System.nanoTime() - t);

            t = System.nanoTime();
            runSqlite(sqliteDb, sqliteSelectScript());
            if (i >= WARMUP) sqliteSelectMs.add(System.nanoTime() - t);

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

        if (csvPath != null) {
            Files.writeString(csvPath,
                    String.format("bulk,%d,0,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%s,%s,%s%n",
                            rows, si, ai, ai / si, ss, ase, ase / ss, "", "", ""),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }

    private static void benchmarkLookup(String dir, int rows, int runs, int lookups, Path csvPath)
            throws Exception {
        String sqliteDb = dir + "/classic-indexed.db";
        String aeroDb = dir + "/aerosql-indexed.db";
        List<Integer> keys = spreadKeys(rows, lookups);

        Files.deleteIfExists(Path.of(sqliteDb));
        runSqlite(sqliteDb, sqliteIndexedBuildScript(rows));
        Files.deleteIfExists(Path.of(aeroDb));
        aeroBuildIndexed(aeroDb, rows);

        String sqliteLookupScript = sqliteLookupScript(keys);
        List<Long> sqliteLookupMs = new ArrayList<>();
        List<Long> aeroLookupMs = new ArrayList<>();

        for (int i = 0; i < WARMUP + runs; i++) {
            long t = System.nanoTime();
            runSqlite(sqliteDb, sqliteLookupScript);
            if (i >= WARMUP) sqliteLookupMs.add(System.nanoTime() - t);

            t = System.nanoTime();
            aeroLookupBatch(aeroDb, keys);
            if (i >= WARMUP) aeroLookupMs.add(System.nanoTime() - t);
        }

        double sl = median(sqliteLookupMs) / 1e6;
        double al = median(aeroLookupMs) / 1e6;

        System.out.printf("%-9d %-14.2f %-14.2f %-9.2f %-14.1f%n",
                rows, sl, al, al / sl, al * 1000.0 / lookups);

        if (csvPath != null) {
            Files.writeString(csvPath,
                    String.format("indexed_lookup,%d,%d,%s,%s,%s,%s,%s,%s,%.2f,%.2f,%.2f%n",
                            rows, lookups, "", "", "", "", "", "", sl, al, al / sl),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }

    private static List<Integer> spreadKeys(int rows, int lookups) {
        List<Integer> keys = new ArrayList<>(lookups);
        for (int j = 0; j < lookups; j++) {
            keys.add(1 + (int) ((long) j * rows / lookups));
        }
        return keys;
    }

    private static String sqliteLookupScript(List<Integer> keys) {
        StringBuilder sb = new StringBuilder(PRAGMAS);
        for (int key : keys) {
            sb.append("SELECT * FROM bench WHERE name = 'row-").append(key).append("';\n");
        }
        return sb.toString();
    }

    private static String sqliteIndexedBuildScript(int rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(PRAGMAS);
        sb.append("DROP TABLE IF EXISTS bench;\n");
        sb.append("CREATE TABLE bench (id INTEGER, name TEXT);\n");
        for (int i = 1; i <= rows; i++) {
            sb.append("INSERT INTO bench VALUES (").append(i).append(", 'row-").append(i).append("');\n");
        }
        sb.append("CREATE INDEX idx_bench_name ON bench (name);\n");
        return sb.toString();
    }

    private static void aeroBuildIndexed(String aeroDb, int rows) throws Exception {
        try (AeroSQL app = new AeroSQL(aeroDb)) {
            quietRun(() -> app.runCommand("CREATE TABLE bench (id INTEGER, name TEXT)"));
            for (int i = 1; i <= rows; i++) {
                int r = i;
                quietRun(() -> app.runCommand("INSERT INTO bench VALUES (" + r + ", 'row-" + r + "')"));
            }
            quietRun(() -> app.runCommand("CREATE INDEX idx_bench_name ON bench (name)"));
        }
    }

    private static void aeroLookupBatch(String aeroDb, List<Integer> keys) throws Exception {
        try (AeroSQL app = new AeroSQL(aeroDb)) {
            for (int key : keys) {
                quietRun(() -> app.runCommand("SELECT * FROM bench WHERE name = 'row-" + key + "'"));
            }
        }
    }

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

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        return sorted.get(sorted.size() / 2);
    }
}
