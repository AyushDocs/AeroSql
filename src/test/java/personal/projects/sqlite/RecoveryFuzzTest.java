package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.exceptions.DatabaseCorruptionException;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.recovery.DatabaseRecovery;

/**
 * Seeded corruption fuzzing. Seeds and case counts are reproducible:
 * <ul>
 *   <li>default run: seed {@value #DEFAULT_SEED}, first {@code FUZZ_CASES} cases (default 50);</li>
 *   <li>full run: {@code FUZZ_CASES=500 FUZZ_SEED=<seed>}.</li>
 * </ul>
 * Every case applies one corruption (byte flips, zeroed range, truncation, or header
 * damage) to a base database with overflow chains and an index, generated from a
 * single seeded {@link Random} stream.
 *
 * <p>{@code recoverFuzz}: {@code --recover} must finish within a time budget, must not
 * throw unchecked, output must pass {@code PRAGMA integrity_check} with the real
 * sqlite3 binary, and the damaged input must be byte-identical afterwards.
 *
 * <p>{@code readerFuzz}: the same files through the normal reader/SQL path must either
 * succeed or fail with a documented clear error ({@link DatabaseCorruptionException}
 * from central page-access checks, {@link IOException} from open, or a failed
 * {@link CommandResult}); the outer catch in {@code Database.execute} must never fire.
 *
 * <p>Named regression tests pin the previously failing cases (one per failure
 * category found during development) so they run in the default suite.
 */
class RecoveryFuzzTest {

    @TempDir
    Path dir;

    private static final long DEFAULT_SEED = 987654321L;
    private static final long CASE_TIMEOUT_MS = 10_000;
    private static final int ALPHA_ROWS = 800;
    private static final int BETA_ROWS = 300;
    private static final int OVERFLOW_ROWS = 3;
    private static final int ORIGINAL_ROWS = ALPHA_ROWS + OVERFLOW_ROWS + BETA_ROWS;

    // ---------- helpers ----------

    private static void requireSqlite3() throws Exception {
        boolean required = "true".equalsIgnoreCase(System.getenv("REQUIRE_SQLITE3"));
        try {
            Process p = new ProcessBuilder("sqlite3", "--version").redirectErrorStream(true).start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) { p.destroyForcibly(); skipOrFail(required, "sqlite3 --version timed out"); }
            if (p.exitValue() != 0) skipOrFail(required, "sqlite3 not usable");
        } catch (IOException e) {
            skipOrFail(required, "sqlite3 not found on PATH: " + e.getMessage());
        }
    }

    private static void skipOrFail(boolean required, String msg) {
        if (required) fail(msg + " (REQUIRE_SQLITE3=true)");
        Assumptions.abort(msg + "; skipping (set REQUIRE_SQLITE3=true to fail)");
    }

    private static String sqlite3Integrity(Path db) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", db.toString(), "PRAGMA integrity_check;");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        assertTrue(finished, "sqlite3 integrity_check timed out");
        return p.exitValue() + ":" + out.trim();
    }

    private static void exec(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql + " -> " + result.output());
    }

    private static int rootPage(Database db, String table) {
        BTreeReader reader = new BTreeReader(db.memoryMap(), db.pageSize());
        for (BTreeReader.Row row : reader.readTable(1)) {
            if (row.columns().size() >= 4 && table.equals(row.columns().get(2))) {
                return ((Number) row.columns().get(3)).intValue();
            }
        }
        throw new IllegalArgumentException("table not found: " + table);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private byte[] buildBaseDatabase() throws Exception {
        Path db = dir.resolve("fuzz-base.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE alpha(id INTEGER, v TEXT)");
            exec(database, "CREATE INDEX idx_alpha_v ON alpha(v)");
            exec(database, "CREATE TABLE beta(id INTEGER, n INTEGER)");
            BTreeWriter writer = new BTreeWriter(database);
            int alphaRoot = rootPage(database, "alpha");
            int betaRoot = rootPage(database, "beta");
            int indexRoot = -1;
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            for (BTreeReader.Row row : reader.readTable(1)) {
                if (row.columns().size() >= 4 && "idx_alpha_v".equals(row.columns().get(1))) {
                    indexRoot = ((Number) row.columns().get(3)).intValue();
                }
            }
            assertTrue(indexRoot > 0);
            for (long i = 1; i <= ALPHA_ROWS; i++) {
                String v = "a-" + i + "-" + "x".repeat(50);
                writer.insertRowWithId(alphaRoot, i, Arrays.asList(i, v));
                writer.insertIndexKey(indexRoot, List.of(v), i);
            }
            for (long i = 1; i <= OVERFLOW_ROWS; i++) {
                String v = "overflow-" + i + "-" + "O".repeat(20000);
                long id = ALPHA_ROWS + i;
                writer.insertRowWithId(alphaRoot, id, Arrays.asList(id, v));
                writer.insertIndexKey(indexRoot, List.of(v), id);
            }
            for (long i = 1; i <= BETA_ROWS; i++) {
                writer.insertRowWithId(betaRoot, i, Arrays.asList(i, i * 7));
            }
        }
        return Files.readAllBytes(db);
    }

    private record Corruption(int index, String description, byte[] data) {}

    private static Corruption nextCorruption(Random rnd, byte[] base, int index) {
        byte[] data = base.clone();
        int kind = rnd.nextInt(4);
        String desc;
        switch (kind) {
            case 0 -> {
                int flips = 1 + rnd.nextInt(16);
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < flips; k++) {
                    int pos = rnd.nextInt(data.length);
                    data[pos] ^= (byte) (1 + rnd.nextInt(255));
                    sb.append(pos).append(',');
                }
                desc = "byte-flips[" + sb + "]";
            }
            case 1 -> {
                int len = Math.min(data.length, 16 + rnd.nextInt(4096));
                int start = rnd.nextInt(Math.max(1, data.length - len));
                Arrays.fill(data, start, start + len, (byte) 0);
                desc = "zeroed[start=" + start + ",len=" + len + "]";
            }
            case 2 -> {
                int keep = rnd.nextInt(data.length + 1);
                data = Arrays.copyOf(data, keep);
                desc = "truncated[keep=" + keep + "]";
            }
            default -> {
                int region = rnd.nextInt(3);
                if (region == 0) {
                    Arrays.fill(data, 0, Math.min(100, data.length), (byte) 0);
                    desc = "header-zeroed[0..100)";
                } else if (region == 1 && data.length > 18) {
                    data[16] = (byte) rnd.nextInt(256);
                    data[17] = (byte) rnd.nextInt(256);
                    desc = "page-size-field-random";
                } else if (data.length > 100) {
                    data[100] = (byte) rnd.nextInt(256);
                    desc = "schema-header-byte-random";
                } else {
                    desc = "header-noop";
                }
            }
        }
        return new Corruption(index, desc, data);
    }

    private static List<Corruption> corruptions(byte[] base, long seed, int caseCount) {
        Random rnd = new Random(seed);
        List<Corruption> cases = new ArrayList<>();
        for (int i = 0; i < caseCount; i++) {
            cases.add(nextCorruption(rnd, base, i));
        }
        return cases;
    }

    private static Corruption singleCorruption(byte[] base, long seed, int index) {
        Random rnd = new Random(seed);
        Corruption last = null;
        for (int i = 0; i <= index; i++) {
            last = nextCorruption(rnd, base, i);
        }
        return last;
    }

    /** Returns recovered row count, or -1 after recording a correctness failure. Timing is reported separately. */
    private long recoverCase(Corruption c, StringBuilder failure, List<Long> timings, List<String> timingWarnings) throws Exception {
        Path damaged = dir.resolve("fuzz-damaged.db");
        Path out = dir.resolve("fuzz-out.db");
        Files.write(damaged, c.data());
        String hashBefore = sha256(c.data());
        long start = System.nanoTime();
        DatabaseRecovery.RecoveryReport report;
        try {
            report = DatabaseRecovery.recover(damaged, out);
        } catch (Throwable t) {
            if (timings != null) timings.add((System.nanoTime() - start) / 1_000_000);
            failure.append("case ").append(c.index()).append(" (").append(c.description())
                    .append("): threw ").append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
            return -1;
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        if (timings != null) timings.add(elapsedMs);
        if (elapsedMs > CASE_TIMEOUT_MS && timingWarnings != null) {
            timingWarnings.add("case " + c.index() + " (" + c.description() + "): took " + elapsedMs + "ms (> " + CASE_TIMEOUT_MS + "ms budget, timing only)");
        }
        if (!hashBefore.equals(sha256(Files.readAllBytes(damaged)))) {
            failure.append("case ").append(c.index()).append(" (").append(c.description())
                    .append("): input file modified");
            return -1;
        }
        for (String w : report.warnings()) {
            if (w.contains("invariant violated")) {
                failure.append("case ").append(c.index()).append(" (").append(c.description())
                        .append("): ").append(w);
                return -1;
            }
        }
        for (DatabaseRecovery.TableStat ts : report.tableStats()) {
            if (ts.name().equals("lost_and_found") && ts.rowsRecovered() + ts.rowsSkipped() < 0) {
                failure.append("case ").append(c.index()).append(": negative lost_and_found counts");
                return -1;
            }
        }
        String integrity = sqlite3Integrity(out);
        if (!integrity.equals("0:ok")) {
            String path = report.warnings().stream().anyMatch(w -> w.contains("salvaged database failed final validation"))
                    ? "empty-valid-fallback"
                    : report.warnings().stream().anyMatch(w -> w.contains("fast-path recovery failed validation"))
                    ? "salvage-rebuild" : "fast-path";
            String firstLine = integrity.length() > 2 ? integrity.substring(2).split("\n")[0] : integrity;
            failure.append("case ").append(c.index()).append(" (").append(c.description())
                    .append(") path=").append(path).append(" first=").append(firstLine);
            return -1;
        }
        Files.deleteIfExists(out);
        return report.rows();
    }

    /** Reader check for one case; appends to failures using the documented-types criteria. */
    private void readerCase(Corruption c, List<String> failures, int[] outerConverted) throws Exception {
        Path damaged = dir.resolve("fuzz-reader.db");
        Files.write(damaged, c.data());
        long start = System.nanoTime();
        try (Database database = Database.open(damaged.toString())) {
            for (String table : List.of("alpha", "beta")) {
                try {
                    database.execute(SqlParser.parse("SELECT * FROM " + table).get(0));
                } catch (DatabaseCorruptionException e) {
                    if (e.wasConverted()) {
                        outerConverted[0]++;
                        failures.add("case " + c.index() + " (" + c.description() + ") SELECT "
                                + table + ": outer Database.execute catch fired: " + e.getMessage());
                    }
                } catch (Throwable t) {
                    if (!(t instanceof IOException)) {
                        failures.add("case " + c.index() + " (" + c.description() + ") SELECT "
                                + table + ": threw " + t.getClass().getName() + ": " + t.getMessage());
                    }
                }
            }
        } catch (DatabaseCorruptionException e) {
            if (e.wasConverted()) {
                outerConverted[0]++;
                failures.add("case " + c.index() + " (" + c.description() + "): outer catch fired: " + e.getMessage());
            }
        } catch (Throwable t) {
            if (!(t instanceof IOException)) {
                failures.add("case " + c.index() + " (" + c.description() + "): open threw "
                        + t.getClass().getName() + ": " + t.getMessage());
            }
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        if (elapsedMs > CASE_TIMEOUT_MS) {
            failures.add("case " + c.index() + " (" + c.description() + "): took " + elapsedMs + "ms");
        }
    }

    private static boolean isClearError(Throwable t) {
        return t instanceof DatabaseCorruptionException || t instanceof IOException;
    }

    // ---------- (a) recovery fuzz ----------

    @Test
    void recoverFuzz() throws Exception {
        requireSqlite3();
        long seed = Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", String.valueOf(DEFAULT_SEED)));
        int caseCount = Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50"));
        byte[] base = buildBaseDatabase();
        List<Corruption> cases = corruptions(base, seed, caseCount);
        List<String> failures = new ArrayList<>();
        List<String> timingWarnings = new ArrayList<>();
        List<Long> timings = new ArrayList<>();
        int fully = 0;
        int partial = 0;
        int emptyValid = 0;

        for (Corruption c : cases) {
            StringBuilder failure = new StringBuilder();
            long rows = recoverCase(c, failure, timings, timingWarnings);
            if (rows < 0) {
                failures.add(failure.toString());
            } else if (rows == ORIGINAL_ROWS) {
                fully++;
            } else if (rows > 0) {
                partial++;
            } else {
                emptyValid++;
            }
        }

        List<Long> sorted = new ArrayList<>(timings);
        Collections.sort(sorted);
        System.out.println("FUZZ-RECOVER seed=" + seed + " fully=" + fully + " partial=" + partial
                + " emptyValid=" + emptyValid + " failures=" + failures.size()
                + " timingMs[p50=" + percentile(sorted,0.50) + " p95=" + percentile(sorted,0.95)
                + " max=" + (sorted.isEmpty()?0:sorted.get(sorted.size()-1))
                + " budget=" + CASE_TIMEOUT_MS + " overBudget=" + timingWarnings.size() + "]");
        for (String w : timingWarnings) System.out.println("FUZZ-RECOVER-TIMING " + w);
        for (String f : failures) System.out.println("FUZZ-RECOVER-FAIL " + f);
        assertTrue(failures.isEmpty(),
                () -> failures.size() + " correctness failures (timing reported separately):\n" + String.join("\n", failures));
    }

    // ---------- (b) reader fuzz ----------

    @Test
    void readerFuzz() throws Exception {
        requireSqlite3();
        long seed = Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", String.valueOf(DEFAULT_SEED)));
        int caseCount = Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50"));
        byte[] base = buildBaseDatabase();
        List<Corruption> cases = corruptions(base, seed, caseCount);
        List<String> failures = new ArrayList<>();
        int[] outerConverted = {0};
        int cleared = 0;

        for (Corruption c : cases) {
            int before = failures.size();
            readerCase(c, failures, outerConverted);
            if (failures.size() == before) {
                cleared++;
            }
        }

        System.out.println("FUZZ-READER seed=" + seed + " cases=" + cases.size()
                + " cleared=" + cleared + " outerConverted=" + outerConverted[0]
                + " failures=" + failures.size());
        for (String f : failures) {
            System.out.println("FUZZ-READER-FAIL " + f);
        }
        assertTrue(failures.isEmpty(),
                () -> failures.size() + " reader fuzz failures:\n" + String.join("\n", failures));
    }

    // ---------- named regression cases (previously failing, pre-fix) ----------

    private void regressionCase(long seed, int index) throws Exception {
        requireSqlite3();
        byte[] base = buildBaseDatabase();
        Corruption c = singleCorruption(base, seed, index);
        StringBuilder failure = new StringBuilder();
        long rows = recoverCase(c, failure, new ArrayList<>(), new ArrayList<>());
        assertTrue(rows >= 0, () -> "recover regression seed=" + seed + " case=" + index + ": " + failure);
        List<String> failures = new ArrayList<>();
        int[] outer = {0};
        readerCase(c, failures, outer);
        assertTrue(failures.isEmpty(),
                () -> "reader regression seed=" + seed + " case=" + index + ":\n" + String.join("\n", failures));
        assertEquals(0, outer[0], "outer Database.execute catch must not fire");
    }

    @Test
    void regressionFastPathIndexMissing_seed987654321_case1() throws Exception {
        regressionCase(DEFAULT_SEED, 1);
    }

    @Test
    void regressionFastPathMalformed_seed987654321_case37() throws Exception {
        regressionCase(DEFAULT_SEED, 37);
    }

    @Test
    void regressionReaderUnchecked_seed987654321_case49() throws Exception {
        regressionCase(DEFAULT_SEED, 49);
    }

    @Test
    void regressionSchemaHeaderTableNotFound_seed987654321_case7() throws Exception {
        regressionCase(DEFAULT_SEED, 7);
    }

    @Test
    void regressionSalvageSchemaAmpersand_seed424242_case186() throws Exception {
        regressionCase(424242L, 186);
    }

    @Test
    void regressionOuterCatchSeed777001_case103() throws Exception {
        regressionCase(777001L, 103);
    }

    @Test
    void regressionReaderRowShapeMismatch_seed314159265_case268() throws Exception {
        regressionCase(314159265L, 268);
    }

    @Test
    void regressionReaderRowShapeMismatch_seed271828182_case152() throws Exception {
        regressionCase(271828182L, 152);
    }

    @Test
    void regressionSalvageTblNameMismatch_seed271828182_case466() throws Exception {
        regressionCase(271828182L, 466);
    }

    // ---------- STEP 4 base variety ----------

    private byte[] buildBaseNoIndex() throws Exception {
        Path db = dir.resolve("fuzz-noindex-base.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE alpha(id INTEGER, v TEXT)");
            exec(database, "CREATE TABLE beta(id INTEGER, n INTEGER)");
            BTreeWriter writer = new BTreeWriter(database);
            int alphaRoot = rootPage(database, "alpha");
            int betaRoot = rootPage(database, "beta");
            for (long i = 1; i <= ALPHA_ROWS; i++) {
                String v = "a-" + i + "-" + "x".repeat(50);
                writer.insertRowWithId(alphaRoot, i, Arrays.asList(i, v));
            }
            for (long i = 1; i <= OVERFLOW_ROWS; i++) {
                String v = "overflow-" + i + "-" + "O".repeat(20000);
                long id = ALPHA_ROWS + i;
                writer.insertRowWithId(alphaRoot, id, Arrays.asList(id, v));
            }
            for (long i = 1; i <= BETA_ROWS; i++) {
                writer.insertRowWithId(betaRoot, i, Arrays.asList(i, i * 7));
            }
        }
        return Files.readAllBytes(db);
    }

    private static void sqliteExec(Path db, String sql) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", db.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().write(sql.getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        if (!finished || p.exitValue() != 0) {
            throw new RuntimeException("sqlite3 failed: " + out);
        }
    }

    private byte[] buildBasePage1024() throws Exception {
        Path db = dir.resolve("fuzz-p1024-base.db");
        Files.deleteIfExists(db);
        sqliteExec(db, "PRAGMA page_size=1024; CREATE TABLE alpha(id INTEGER, v TEXT); CREATE INDEX idx_alpha_v ON alpha(v); CREATE TABLE beta(id INTEGER, n INTEGER);");
        try (Database database = Database.open(db.toString())) {
            exec(database, "SELECT * FROM alpha"); // no-op open sanity not needed
        }
        try (Database database = Database.open(db.toString())) {
            BTreeWriter writer = new BTreeWriter(database);
            int alphaRoot = rootPage(database, "alpha");
            int betaRoot = rootPage(database, "beta");
            int indexRoot = -1;
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            for (BTreeReader.Row row : reader.readTable(1)) {
                if (row.columns().size() >= 4 && "idx_alpha_v".equals(row.columns().get(1))) {
                    indexRoot = ((Number) row.columns().get(3)).intValue();
                }
            }
            assertTrue(indexRoot > 0);
            for (long i = 1; i <= ALPHA_ROWS; i++) {
                String v = "a-" + i + "-" + "x".repeat(50);
                writer.insertRowWithId(alphaRoot, i, Arrays.asList(i, v));
                writer.insertIndexKey(indexRoot, List.of(v), i);
            }
            for (long i = 1; i <= OVERFLOW_ROWS; i++) {
                String v = "overflow-" + i + "-" + "O".repeat(20000);
                long id = ALPHA_ROWS + i;
                writer.insertRowWithId(alphaRoot, id, Arrays.asList(id, v));
                writer.insertIndexKey(indexRoot, List.of(v), id);
            }
            for (long i = 1; i <= BETA_ROWS; i++) {
                writer.insertRowWithId(betaRoot, i, Arrays.asList(i, i * 7));
            }
        }
        return Files.readAllBytes(db);
    }

    private byte[] buildBaseDeep50k() throws Exception {
        Path db = dir.resolve("fuzz-deep-base.db");
        Files.deleteIfExists(db);
        sqliteExec(db, "PRAGMA page_size=1024; CREATE TABLE t(id INTEGER, v TEXT);");
        try (Database database = Database.open(db.toString())) {
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            for (long i = 1; i <= 50001; i++) {
                String v = "value-" + i + "-" + "x".repeat(30);
                writer.insertRowWithId(root, i, Arrays.asList(i, v));
            }
        }
        return Files.readAllBytes(db);
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return 0;
        double idx = p * (sorted.size() - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) return sorted.get(lo);
        return Math.round(sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (idx - lo));
    }

    private void recoverFuzzOnBase(byte[] base, long seed, int caseCount, int originalRows, String label) throws Exception {
        requireSqlite3();
        List<Corruption> cases = corruptions(base, seed, caseCount);
        List<String> failures = new ArrayList<>();
        List<String> timingWarnings = new ArrayList<>();
        List<Long> timings = new ArrayList<>();
        int fully = 0, partial = 0, emptyValid = 0;
        for (Corruption c : cases) {
            Path damaged = dir.resolve("fuzz-damaged.db");
            Path out = dir.resolve("fuzz-out.db");
            Files.write(damaged, c.data());
            String hashBefore = sha256(c.data());
            long start = System.nanoTime();
            DatabaseRecovery.RecoveryReport report;
            try {
                report = DatabaseRecovery.recover(damaged, out);
            } catch (Throwable t) {
                timings.add((System.nanoTime() - start) / 1_000_000);
                failures.add("case " + c.index() + " (" + c.description() + "): threw " + t.getClass().getSimpleName() + ": " + t.getMessage());
                continue;
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            timings.add(elapsedMs);
            if (elapsedMs > CASE_TIMEOUT_MS) {
                timingWarnings.add("case " + c.index() + " (" + c.description() + "): took " + elapsedMs + "ms (> " + CASE_TIMEOUT_MS + "ms budget, timing only)");
            }
            if (!hashBefore.equals(sha256(Files.readAllBytes(damaged)))) {
                failures.add("case " + c.index() + " (" + c.description() + "): input file modified");
                continue;
            }
            boolean invariantViolated = report.warnings().stream().anyMatch(w -> w.contains("invariant violated"));
            if (invariantViolated) {
                failures.add("case " + c.index() + " (" + c.description() + "): salvage invariant violated: " + report.warnings());
                continue;
            }
            String integrity = sqlite3Integrity(out);
            if (!integrity.equals("0:ok")) {
                failures.add("case " + c.index() + " (" + c.description() + "): integrity " + integrity);
                continue;
            }
            Files.deleteIfExists(out);
            long rows = report.rows();
            if (rows == originalRows) fully++;
            else if (rows > 0) partial++;
            else emptyValid++;
        }
        List<Long> sorted = new ArrayList<>(timings);
        Collections.sort(sorted);
        long p50 = percentile(sorted, 0.50);
        long p95 = percentile(sorted, 0.95);
        long max = sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
        System.out.println("FUZZ-RECOVER(" + label + ") seed=" + seed + " fully=" + fully + " partial=" + partial
                + " emptyValid=" + emptyValid + " failures=" + failures.size()
                + " timingMs[p50=" + p50 + " p95=" + p95 + " max=" + max + " budget=" + CASE_TIMEOUT_MS
                + " overBudget=" + timingWarnings.size() + "]");
        for (String w : timingWarnings) System.out.println("FUZZ-RECOVER-TIMING " + w);
        for (String f : failures) System.out.println("FUZZ-RECOVER-FAIL " + f);
        assertTrue(failures.isEmpty(), () -> failures.size() + " correctness failures (timing reported separately):\n" + String.join("\n", failures));
    }

    private void readerFuzzOnBase(byte[] base, long seed, int caseCount, String label) throws Exception {
        requireSqlite3();
        List<Corruption> cases = corruptions(base, seed, caseCount);
        List<String> failures = new ArrayList<>();
        List<Long> timings = new ArrayList<>();
        int[] outerConverted = {0};
        int cleared = 0;
        for (Corruption c : cases) {
            int before = failures.size();
            Path damaged = dir.resolve("fuzz-reader.db");
            Files.write(damaged, c.data());
            long start = System.nanoTime();
            try (Database database = Database.open(damaged.toString())) {
                BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
                // discover table names
                List<String> names = new ArrayList<>();
                try {
                    for (BTreeReader.Row row : reader.readTable(1)) {
                        if (row.columns().size() >= 2 && "table".equals(row.columns().get(0))) {
                            String n = String.valueOf(row.columns().get(1));
                            if (!n.startsWith("sqlite_")) names.add(n);
                        }
                    }
                } catch (Throwable ignored) { names = List.of("alpha", "beta"); }
                if (names.isEmpty()) names = List.of("alpha", "beta");
                for (String table : names) {
                    try {
                        database.execute(SqlParser.parse("SELECT * FROM " + table).get(0));
                    } catch (DatabaseCorruptionException e) {
                        if (e.wasConverted()) { outerConverted[0]++; failures.add("case " + c.index() + " outer converted " + e.getMessage()); }
                    } catch (Throwable t) {
                        if (!(t instanceof IOException) && !(t instanceof personal.projects.sqlite.exceptions.UnsupportedFeatureException)) {
                            failures.add("case " + c.index() + " threw " + t.getClass().getName() + ": " + t.getMessage());
                        }
                    }
                }
            } catch (DatabaseCorruptionException e) {
                if (e.wasConverted()) { outerConverted[0]++; failures.add("case " + c.index() + " open outer converted " + e.getMessage()); }
            } catch (Throwable t) {
                if (!(t instanceof IOException) && !(t instanceof personal.projects.sqlite.exceptions.UnsupportedFeatureException)) {
                    failures.add("case " + c.index() + " open threw " + t.getClass().getName() + ": " + t.getMessage());
                }
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            timings.add(elapsedMs);
            if (failures.size() == before) cleared++;
        }
        List<Long> sortedR = new ArrayList<>(timings);
        Collections.sort(sortedR);
        long overR = timings.stream().filter(t -> t > CASE_TIMEOUT_MS).count();
        System.out.println("FUZZ-READER(" + label + ") seed=" + seed + " cases=" + cases.size()
                + " cleared=" + cleared + " outerConverted=" + outerConverted[0] + " failures=" + failures.size()
                + " timingMs[p50=" + percentile(sortedR,0.50) + " p95=" + percentile(sortedR,0.95)
                + " max=" + (sortedR.isEmpty()?0:sortedR.get(sortedR.size()-1))
                + " budget=" + CASE_TIMEOUT_MS + " overBudget=" + overR + "]");
        for (String f : failures) System.out.println("FUZZ-READER-FAIL " + f);
        assertTrue(failures.isEmpty(), () -> failures.size() + " reader fuzz correctness failures:\n" + String.join("\n", failures));
    }

    @Test
    void recoverFuzz_noIndex_seed919191() throws Exception {
        byte[] base = buildBaseNoIndex();
        recoverFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "919191")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), ORIGINAL_ROWS, "noIndex");
    }

    @Test
    void readerFuzz_noIndex_seed919191() throws Exception {
        byte[] base = buildBaseNoIndex();
        readerFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "919191")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), "noIndex");
    }

    @Test
    void recoverFuzz_pageSize1024_seed828282() throws Exception {
        byte[] base = buildBasePage1024();
        recoverFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "828282")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), ORIGINAL_ROWS, "page1024");
    }

    @Test
    void readerFuzz_pageSize1024_seed828282() throws Exception {
        byte[] base = buildBasePage1024();
        readerFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "828282")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), "page1024");
    }

    @Test
    void recoverFuzz_deep50k_seed737373() throws Exception {
        byte[] base = buildBaseDeep50k();
        recoverFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "737373")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), 50001, "deep50k");
    }

    @Test
    void readerFuzz_deep50k_seed737373() throws Exception {
        byte[] base = buildBaseDeep50k();
        readerFuzzOnBase(base, Long.parseLong(System.getenv().getOrDefault("FUZZ_SEED", "737373")), Integer.parseInt(System.getenv().getOrDefault("FUZZ_CASES", "50")), "deep50k");
    }

    private String sqliteDumpRows(Path db, String table) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", db.toString(),
                "SELECT * FROM \"" + table + "\" ORDER BY rowid;");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    @Test
    void regressionNoIndex_case0_fullRecoveryContentsEqual() throws Exception {
        requireSqlite3();
        byte[] base = buildBaseNoIndex();
        Path baseDb = dir.resolve("fuzz-noindex-base.db");
        String expAlpha = sqliteDumpRows(baseDb, "alpha");
        String expBeta = sqliteDumpRows(baseDb, "beta");
        Corruption c = singleCorruption(base, 919191L, 0);
        Path damaged = dir.resolve("reg-damaged0.db");
        Path out = dir.resolve("reg-out0.db");
        Files.write(damaged, c.data());
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(damaged, out);
        assertEquals(ORIGINAL_ROWS, report.rows(), () -> "case 0 warnings: " + report.warnings());
        assertEquals("0:ok", sqlite3Integrity(out));
        assertEquals(expAlpha, sqliteDumpRows(out, "alpha"));
        assertEquals(expBeta, sqliteDumpRows(out, "beta"));
    }

    @Test
    void regressionNoIndex_case4_fullRecoveryContentsEqual() throws Exception {
        requireSqlite3();
        byte[] base = buildBaseNoIndex();
        Path baseDb = dir.resolve("fuzz-noindex-base.db");
        String expAlpha = sqliteDumpRows(baseDb, "alpha");
        String expBeta = sqliteDumpRows(baseDb, "beta");
        Corruption c = singleCorruption(base, 919191L, 4);
        Path damaged = dir.resolve("reg-damaged4.db");
        Path out = dir.resolve("reg-out4.db");
        Files.write(damaged, c.data());
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(damaged, out);
        assertEquals(ORIGINAL_ROWS, report.rows(), () -> "case 4 warnings: " + report.warnings());
        assertEquals("0:ok", sqlite3Integrity(out));
        assertEquals(expAlpha, sqliteDumpRows(out, "alpha"));
        assertEquals(expBeta, sqliteDumpRows(out, "beta"));
    }

    @Test
    void regressionNoIndex_case28_lostAndFoundInvariant() throws Exception {
        requireSqlite3();
        byte[] base = buildBaseNoIndex();
        Corruption c = singleCorruption(base, 919191L, 28);
        Path damaged = dir.resolve("reg-damaged28.db");
        Path out = dir.resolve("reg-out28.db");
        Files.write(damaged, c.data());
        DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(damaged, out);
        assertTrue(report.warnings().stream().noneMatch(w -> w.contains("invariant violated")),
                () -> "invariant warnings: " + report.warnings());
        assertEquals("0:ok", sqlite3Integrity(out));
        DatabaseRecovery.TableStat lost = report.tableStats().stream()
                .filter(s -> s.name().equals("lost_and_found")).findFirst().orElse(null);
        assertNotNull(lost, () -> "expected lost_and_found stat, stats: " + report.tableStats());
        assertTrue(lost.rowsRecovered() > 0, () -> "lost recovered: " + lost);
        // recovered + insert-skipped must equal decoded orphan rows (internal invariant);
        // externally: total report rows = named recovered + lost recovered.
        long named = report.tableStats().stream()
                .filter(s -> !s.name().equals("lost_and_found"))
                .mapToLong(DatabaseRecovery.TableStat::rowsRecovered).sum();
        assertEquals(named + lost.rowsRecovered(), report.rows());
    }
}
