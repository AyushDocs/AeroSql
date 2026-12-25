package personal.projects.sqlite.recovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import lombok.experimental.UtilityClass;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.utils.DatabaseHeaderParser;

@UtilityClass
public class DatabaseRecovery {

    private static final int HEADER_SIZE = 100;
    private static final int PAGE_COUNT_OFFSET = 28;
    private static final int DEFAULT_PAGE_SIZE = 4096;
    private static final int SQLITE_VERSION = 3045001;
    private static final Object INVALID = new Object();
    private static final int[] CANDIDATE_PAGE_SIZES = {512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};

    /** Per-table salvage tallies (populated only when the salvage-and-rebuild path ran). */
    public record TableStat(String name, long rowsRecovered, long rowsSkipped, long pagesSkipped) {}

    public record RecoveryReport(int pageSize, int pageCount, boolean headerRepaired,
                                 boolean schemaRebuilt, boolean schemaInitialized,
                                 int tables, int indexes, long rows, List<String> warnings,
                                 List<TableStat> tableStats) {

        /** Backwards-compatible constructor without per-table salvage stats. */
        public RecoveryReport(int pageSize, int pageCount, boolean headerRepaired,
                              boolean schemaRebuilt, boolean schemaInitialized,
                              int tables, int indexes, long rows, List<String> warnings) {
            this(pageSize, pageCount, headerRepaired, schemaRebuilt, schemaInitialized,
                    tables, indexes, rows, warnings, List.of());
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append("page size: ").append(pageSize)
                    .append(", pages: ").append(pageCount)
                    .append(", tables: ").append(tables)
                    .append(", indexes: ").append(indexes)
                    .append(", rows: ").append(rows);
            if (headerRepaired) sb.append("\nheader: repaired");
            if (schemaRebuilt) sb.append("\nschema: rebuilt from scanned records");
            if (schemaInitialized) sb.append("\nschema: initialized empty");
            for (TableStat stat : tableStats) {
                sb.append("\ntable ").append(stat.name())
                        .append(": recovered ").append(stat.rowsRecovered())
                        .append(", skipped ").append(stat.rowsSkipped())
                        .append(", pages skipped ").append(stat.pagesSkipped());
            }
            for (String warning : warnings) {
                sb.append("\nwarning: ").append(warning);
            }
            return sb.toString();
        }
    }

    private record VarInt(long value, int next) {}

    private record SchemaCell(long rowId, byte[] bytes) {}

    private record Inspection(int tables, int indexes, long rows, int schemaEntries, List<String> warnings) {}

    public static RecoveryReport recover(Path source, Path target) throws IOException {
        Path normalizedSource = source.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (normalizedSource.equals(normalizedTarget)) {
            throw new IOException("Refusing to overwrite the source database: " + normalizedSource);
        }

        byte[] original = Files.readAllBytes(normalizedSource);
        List<String> warnings = new ArrayList<>();

        int pageSize = detectPageSize(original);
        int pageCount = detectPageCount(original, pageSize);

        byte[] recovered = Arrays.copyOf(original, pageCount * pageSize);
        byte[] headerBefore = Arrays.copyOf(recovered, Math.min(HEADER_SIZE, recovered.length));
        repairHeader(recovered, pageSize, pageCount, warnings);
        boolean headerRepaired = !Arrays.equals(headerBefore,
                Arrays.copyOf(recovered, headerBefore.length));

        boolean schemaRebuilt = false;
        boolean schemaInitialized = false;
        if (!schemaPageLooksValid(recovered, pageSize, pageCount)) {
            List<SchemaCell> cells = salvageSchemaCells(recovered, pageSize);
            if (cells.isEmpty()) {
                initEmptySchemaPage(recovered, pageSize);
                schemaInitialized = true;
                warnings.add("no schema records were readable; initialized an empty schema");
            } else {
                rebuildSchemaPage(recovered, pageSize, cells);
                schemaRebuilt = true;
                warnings.add("rebuilt the schema page from " + cells.size() + " scanned record(s)");
            }
        }

        write(normalizedTarget, recovered);
        Inspection inspection = inspect(normalizedTarget, warnings);

        if (inspection.schemaEntries() == 0 && !schemaRebuilt && !schemaInitialized) {
            List<SchemaCell> cells = salvageSchemaCells(recovered, pageSize);
            if (!cells.isEmpty()) {
                rebuildSchemaPage(recovered, pageSize, cells);
                schemaRebuilt = true;
                warnings.add("schema page was unreadable; rebuilt from " + cells.size() + " scanned record(s)");
                write(normalizedTarget, recovered);
                inspection = inspect(normalizedTarget, warnings);
            }
        }

        // Acceptance rule: the output must pass PRAGMA integrity_check in sqlite3.
        // The fast path above (header/schema repair only) is kept when a strict
        // structural validation of the candidate passes; otherwise fall back to
        // salvage-and-rebuild into a fresh file through the normal writer.
        List<String> validationErrors = validateDatabase(recovered, pageSize);
        if (!validationErrors.isEmpty()) {
            warnings.add("fast-path recovery failed validation (" + validationErrors.size()
                    + " problem(s), first: " + validationErrors.get(0) + "); salvaging surviving rows into a fresh database");
            SalvageOutcome salvage = salvageToFreshDatabase(recovered, pageSize, normalizedTarget, warnings);
            return new RecoveryReport(salvage.pageSize(), salvage.pageCount(), headerRepaired,
                    schemaRebuilt || salvage.schemaRebuilt(), schemaInitialized,
                    salvage.tables(), salvage.indexes(), salvage.rows(),
                    List.copyOf(salvage.warnings()), salvage.tableStats());
        }

        return new RecoveryReport(pageSize, pageCount, headerRepaired, schemaRebuilt,
                schemaInitialized, inspection.tables(), inspection.indexes(),
                inspection.rows(), List.copyOf(inspection.warnings()));
    }

    private record SalvageOutcome(int pageSize, int pageCount, boolean schemaRebuilt,
                                  int tables, int indexes, long rows,
                                  List<String> warnings, List<TableStat> tableStats) {}

    private static void write(Path target, byte[] data) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.write(target, data);
    }

    private static int detectPageCount(byte[] bytes, int pageSize) throws IOException {
        // The real file size caps the page count: a header claiming more pages
        // than the (possibly truncated) file holds must not be trusted.
        long filePages = (bytes.length + (long) pageSize - 1) / pageSize;
        if (filePages > Integer.MAX_VALUE) {
            throw new IOException("Database is too large to recover in memory: " + bytes.length + " bytes");
        }
        int headerPages = bytes.length >= PAGE_COUNT_OFFSET + 4 ? getInt(bytes, PAGE_COUNT_OFFSET) : 0;
        if (headerPages > 0 && headerPages <= filePages) {
            // Header claims fewer pages than the file holds (trailing garbage):
            // keep the header count so padding beyond the database is dropped.
            return headerPages;
        }
        return filePages == 0 ? 1 : (int) filePages;
    }

    private static int detectPageSize(byte[] bytes) {
        if (bytes.length == 0) return DEFAULT_PAGE_SIZE;

        // Trust a valid header: correct magic plus a power-of-two page size in
        // 512..65536 (readPageSize returns -1 for anything else, 65536 for raw 1).
        // Scoring-based inference is only a fallback for unreadable headers;
        // it mis-fires on truncated files, where sub-page strides score points
        // from coincidental payload bytes.
        if (DatabaseHeaderParser.hasMagic(bytes)) {
            int headerPageSize = DatabaseHeaderParser.readPageSize(bytes);
            if (headerPageSize > 0) {
                return headerPageSize;
            }
        }

        int best = DEFAULT_PAGE_SIZE;
        long bestScore = -1;
        for (int candidate : CANDIDATE_PAGE_SIZES) {
            long score = scorePageSize(bytes, candidate);
            if (score > bestScore || (score == bestScore && prefer(candidate, best) > 0)) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private static int prefer(int candidate, int current) {
        int candidateDistance = Math.abs(candidate - DEFAULT_PAGE_SIZE);
        int currentDistance = Math.abs(current - DEFAULT_PAGE_SIZE);
        if (candidateDistance != currentDistance) {
            return Integer.compare(currentDistance, candidateDistance);
        }
        return Integer.compare(candidate, current);
    }

    private static long scorePageSize(byte[] bytes, int pageSize) {
        if (bytes.length < pageSize) return 0;
        long pages = bytes.length / pageSize;
        int sample = (int) Math.min(pages, 128);
        int valid = 0;
        for (int page = 1; page <= sample; page++) {
            int offset = (page - 1) * pageSize + (page == 1 ? HEADER_SIZE : 0);
            if (offset < bytes.length && isBtreePageType(bytes[offset] & 0xFF)) valid++;
        }
        long score = (long) valid * 1000;
        if (bytes.length % pageSize == 0) score += 100;
        return score;
    }

    private static boolean isBtreePageType(int type) {
        return type == 0x02 || type == 0x05 || type == 0x0A || type == 0x0D;
    }

    private static void repairHeader(byte[] bytes, int pageSize, int pageCount, List<String> warnings) {
        int originalReserved = bytes[20] & 0xFF;

        System.arraycopy(DatabaseHeaderParser.MAGIC, 0, bytes, 0, DatabaseHeaderParser.MAGIC.length);
        putShort(bytes, 16, pageSize == 65536 ? 1 : pageSize);
        if (bytes[18] != 1 && bytes[18] != 2) bytes[18] = 1;
        if (bytes[19] != 1 && bytes[19] != 2) bytes[19] = 1;
        bytes[20] = 0;
        if (bytes[21] == 0) bytes[21] = 64;
        if (bytes[22] == 0) bytes[22] = 32;
        if (bytes[23] == 0) bytes[23] = 32;

        int changeCounter = getInt(bytes, 24);
        if (changeCounter == 0) {
            changeCounter = 1;
            putInt(bytes, 24, changeCounter);
        }

        putInt(bytes, 28, pageCount);

        int freelistTrunk = getInt(bytes, 32);
        if (freelistTrunk < 0 || freelistTrunk > pageCount) putInt(bytes, 32, 0);
        int freelistCount = getInt(bytes, 36);
        if (freelistCount < 0 || freelistCount > pageCount) putInt(bytes, 36, 0);

        if (getInt(bytes, 40) == 0) putInt(bytes, 40, 1);
        int schemaFormat = getInt(bytes, 44);
        if (schemaFormat < 1 || schemaFormat > 4) putInt(bytes, 44, 4);

        int largestRoot = getInt(bytes, 52);
        if (largestRoot < 0 || largestRoot > pageCount) putInt(bytes, 52, 0);

        int encoding = getInt(bytes, 56);
        if (encoding < 1 || encoding > 3) putInt(bytes, 56, 1);

        int incrementalVacuum = getInt(bytes, 64);
        if (incrementalVacuum != 0 && incrementalVacuum != 1) putInt(bytes, 64, 0);

        Arrays.fill(bytes, 72, 92, (byte) 0);
        putInt(bytes, 92, changeCounter);

        if (getInt(bytes, 96) == 0) putInt(bytes, 96, SQLITE_VERSION);
        if (originalReserved != 0) {
            warnings.add("reserved-space byte was " + originalReserved + "; reset to 0");
        }
    }

    private static boolean schemaPageLooksValid(byte[] bytes, int pageSize, int pageCount) {
        if (bytes.length < pageSize) return false;
        int type = bytes[HEADER_SIZE] & 0xFF;
        if (type != 0x05 && type != 0x0D) return false;

        int headerLen = type == 0x05 ? 12 : 8;
        int numCells = getUShort(bytes, HEADER_SIZE + 3);
        int contentStart = getUShort(bytes, HEADER_SIZE + 5);
        if (contentStart == 0) contentStart = 65536;

        int pointerBase = HEADER_SIZE + headerLen;
        int pointerEnd = pointerBase + numCells * 2;
        if (pointerEnd > pageSize) return false;
        if (contentStart < pointerEnd || contentStart > pageSize) return false;

        for (int i = 0; i < numCells; i++) {
            int cellOffset = getUShort(bytes, pointerBase + i * 2);
            if (cellOffset < contentStart || cellOffset >= pageSize) return false;
        }
        if (type == 0x05) {
            int rightMost = getInt(bytes, HEADER_SIZE + 8);
            if (rightMost < 2 || rightMost > pageCount) return false;
        }
        return true;
    }

    private static void initEmptySchemaPage(byte[] page, int pageSize) {
        Arrays.fill(page, HEADER_SIZE, pageSize, (byte) 0);
        page[HEADER_SIZE] = 0x0D;
        putShort(page, HEADER_SIZE + 3, 0);
        putShort(page, HEADER_SIZE + 5, pageSize == 65536 ? 0 : pageSize);
    }

    private static void rebuildSchemaPage(byte[] page, int pageSize, List<SchemaCell> cells) {
        Arrays.fill(page, HEADER_SIZE, pageSize, (byte) 0);
        page[HEADER_SIZE] = 0x0D;

        int pointerBase = HEADER_SIZE + 8;
        int contentStart = pageSize;
        int kept = 0;
        for (SchemaCell cell : cells) {
            int cellOffset = contentStart - cell.bytes().length;
            int pointerEnd = pointerBase + (kept + 1) * 2;
            if (cellOffset < pointerEnd) break;
            System.arraycopy(cell.bytes(), 0, page, cellOffset, cell.bytes().length);
            putShort(page, pointerBase + kept * 2, cellOffset);
            contentStart = cellOffset;
            kept++;
        }
        putShort(page, HEADER_SIZE + 3, kept);
        putShort(page, HEADER_SIZE + 5, pageSize == 65536 ? 0 : contentStart);
    }

    private static List<SchemaCell> salvageSchemaCells(byte[] page, int pageSize) {
        List<SchemaCell> cells = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int offset = HEADER_SIZE;

        while (offset < pageSize) {
            VarInt payloadSize = readVarInt(page, offset, pageSize);
            if (payloadSize == null || payloadSize.value() <= 0) {
                offset++;
                continue;
            }
            VarInt rowId = readVarInt(page, payloadSize.next(), pageSize);
            if (rowId == null) {
                offset++;
                continue;
            }
            int payloadStart = rowId.next();
            long payloadEnd = payloadStart + payloadSize.value();
            if (payloadEnd > pageSize) {
                offset++;
                continue;
            }

            List<Object> values = decodeSchemaRecord(page, payloadStart, (int) payloadEnd);
            if (values == null) {
                offset++;
                continue;
            }
            String key = values.get(0) + "\u0000" + values.get(1);
            if (seen.add(key)) {
                cells.add(new SchemaCell(rowId.value(), Arrays.copyOfRange(page, offset, (int) payloadEnd)));
            }
            offset = (int) payloadEnd;
        }

        cells.sort(Comparator.comparingLong(SchemaCell::rowId));
        return cells;
    }

    private static List<Object> decodeSchemaRecord(byte[] page, int payloadStart, int payloadEnd) {
        VarInt headerSize = readVarInt(page, payloadStart, payloadEnd);
        if (headerSize == null || headerSize.value() <= 0) return null;

        long headerEnd = payloadStart + headerSize.value();
        if (headerEnd > payloadEnd) return null;

        List<Integer> types = new ArrayList<>();
        int offset = headerSize.next();
        while (offset < headerEnd) {
            VarInt type = readVarInt(page, offset, (int) headerEnd);
            if (type == null) return null;
            types.add((int) type.value());
            offset = type.next();
        }
        if (offset != headerEnd || types.size() < 5) return null;

        int[] sizes = new int[types.size()];
        long bodySize = 0;
        for (int i = 0; i < types.size(); i++) {
            int size = serialTypeSize(types.get(i));
            if (size < 0) return null;
            sizes[i] = size;
            bodySize += size;
        }
        if (headerEnd + bodySize > payloadEnd) return null;

        List<Object> values = new ArrayList<>(types.size());
        int bodyOffset = (int) headerEnd;
        for (int i = 0; i < types.size(); i++) {
            Object value = decodeValue(page, bodyOffset, types.get(i), sizes[i]);
            if (value == INVALID) return null;
            values.add(value);
            bodyOffset += sizes[i];
        }

        if (!(values.get(0) instanceof String kind) || !isSchemaKind(kind)) return null;
        if (!(values.get(1) instanceof String name) || name.isEmpty()) return null;
        if (!(values.get(2) instanceof String)) return null;
        if (!(values.get(3) instanceof Number)) return null;
        Object sql = values.get(4);
        if (sql != null && !(sql instanceof String)) return null;
        return values;
    }

    private static boolean isSchemaKind(String kind) {
        return "table".equals(kind) || "index".equals(kind)
                || "view".equals(kind) || "trigger".equals(kind);
    }

    private static Object decodeValue(byte[] page, int offset, int type, int size) {
        return switch (type) {
            case 0 -> null;
            case 1 -> (long) (byte) page[offset];
            case 2 -> (long) (short) getUShort(page, offset);
            case 3 -> signedIntN(page, offset, 3);
            case 4 -> (long) getInt(page, offset);
            case 5 -> signedIntN(page, offset, 6);
            case 6 -> getLong(page, offset);
            case 7 -> Double.longBitsToDouble(getLong(page, offset));
            case 8 -> 0L;
            case 9 -> 1L;
            default -> {
                if (type >= 13 && type % 2 != 0) {
                    yield new String(page, offset, size, StandardCharsets.UTF_8);
                }
                if (type >= 12 && type % 2 == 0) {
                    yield Arrays.copyOfRange(page, offset, offset + size);
                }
                yield INVALID;
            }
        };
    }

    private static int serialTypeSize(int type) {
        return switch (type) {
            case 0, 8, 9 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 3;
            case 4 -> 4;
            case 5 -> 6;
            case 6, 7 -> 8;
            default -> {
                if (type >= 12 && type % 2 == 0) yield (type - 12) / 2;
                if (type >= 13) yield (type - 13) / 2;
                yield -1;
            }
        };
    }

    private static long signedIntN(byte[] bytes, int offset, int size) {
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = (value << 8) | (bytes[offset + i] & 0xFFL);
        }
        int shift = 64 - 8 * size;
        return (value << shift) >> shift;
    }

    private static VarInt readVarInt(byte[] bytes, int offset, int limit) {
        int position = offset;
        long value = 0;
        for (int i = 0; i < 8; i++) {
            if (position >= limit) return null;
            int current = bytes[position++] & 0xFF;
            value = (value << 7) | (current & 0x7F);
            if ((current & 0x80) == 0) return new VarInt(value, position);
        }
        if (position >= limit) return null;
        value = (value << 8) | (bytes[position++] & 0xFF);
        return new VarInt(value, position);
    }

    private static Inspection inspect(Path target, List<String> baseWarnings) {
        int tables = 0;
        int indexes = 0;
        long rows = 0;
        int schemaEntries = 0;
        List<String> warnings = new ArrayList<>(baseWarnings);

        try (Database db = Database.open(target.toString())) {
            BTreeReader reader = new BTreeReader(db.memoryMap(), db.pageSize());
            List<BTreeReader.Row> schema = reader.readTable(1);
            schemaEntries = schema.size();

            for (BTreeReader.Row row : schema) {
                List<Object> columns = row.columns();
                if (columns.size() < 5 || !(columns.get(0) instanceof String type)) continue;
                if ("table".equals(type)) {
                    tables++;
                    if (columns.get(3) instanceof Number root && root.longValue() > 1) {
                        try {
                            rows += reader.readTable(root.intValue()).size();
                        } catch (RuntimeException | StackOverflowError e) {
                            warnings.add("table " + columns.get(1) + " is unreadable: " + e.getMessage());
                        }
                    }
                } else if ("index".equals(type)) {
                    indexes++;
                }
            }
            if (schemaEntries == 0) warnings.add("no schema entries were recovered");
        } catch (StackOverflowError e) {
            warnings.add("recovered database contains cyclic page references");
        } catch (Exception e) {
            warnings.add("recovered database could not be read: " + e.getMessage());
        }

        return new Inspection(tables, indexes, rows, schemaEntries, warnings);
    }

    // ---- strict structural validation (fast-path acceptance) ----

    private static void addError(List<String> errors, String msg) {
        if (errors.size() < 50) {
            errors.add(msg);
        }
    }

    private static int usableOf(byte[] data, int pageSize) {
        int reserved = data.length > 20 ? (data[20] & 0xFF) : 0;
        return pageSize - reserved;
    }

    private static int localPayloadSize(long payloadSize, int usable, boolean index) {
        long x = index ? (((usable - 12L) * 64 / 255) - 23) : (usable - 35L);
        if (payloadSize <= x) {
            return (int) payloadSize;
        }
        long m = ((usable - 12L) * 32 / 255) - 23;
        long k = m + ((payloadSize - m) % (usable - 4L));
        return (int) (k <= x ? k : m);
    }

    private static List<String> validateDatabase(byte[] data, int pageSize) {
        List<String> errors = new ArrayList<>();
        if (data.length == 0 || data.length % pageSize != 0) {
            addError(errors, "file size " + data.length + " is not a multiple of page size " + pageSize);
            return errors;
        }
        int pageCount = data.length / pageSize;
        if (!DatabaseHeaderParser.hasMagic(data)) {
            addError(errors, "missing SQLite magic");
        }
        if (getInt(data, 28) != pageCount) {
            addError(errors, "header page count " + getInt(data, 28) + " != file pages " + pageCount);
        }
        if (getInt(data, 52) != 0 || getInt(data, 64) != 0) {
            addError(errors, "auto-vacuum/incremental-vacuum databases are not accepted by the fast path");
            return errors;
        }
        int usable = usableOf(data, pageSize);
        Set<Integer> visited = new HashSet<>();
        List<List<Object>> schemaRows = new ArrayList<>();
        strictWalkTable(data, pageSize, usable, pageCount, 1, visited, errors, schemaRows);

        for (List<Object> row : schemaRows) {
            if (row.size() < 5 || !(row.get(0) instanceof String kind)) {
                continue;
            }
            if (!"table".equals(kind) && !"index".equals(kind)) {
                continue;
            }
            if (!(row.get(3) instanceof Number rootNum)) {
                addError(errors, "schema entry " + row.get(1) + " has no root page");
                continue;
            }
            int root = rootNum.intValue();
            if (root == 0) {
                continue; // virtual table / view-like entry with no b-tree
            }
            if ("index".equals(kind)) {
                strictWalkIndex(data, pageSize, usable, pageCount, root, visited, errors);
            } else {
                strictWalkTable(data, pageSize, usable, pageCount, root, visited, errors, null);
            }
        }

        Set<Integer> freelist = collectFreelistPages(data, pageSize, usable, pageCount, errors);
        for (int p = 1; p <= pageCount; p++) {
            boolean inTree = visited.contains(p);
            boolean inFreelist = freelist.contains(p);
            if (inTree && inFreelist) {
                addError(errors, "page " + p + " is both in a b-tree and on the freelist");
            } else if (!inTree && !inFreelist) {
                addError(errors, "page " + p + " is never used");
            }
        }
        return errors;
    }

    private static Set<Integer> collectFreelistPages(byte[] data, int pageSize, int usable,
                                                     int pageCount, List<String> errors) {
        Set<Integer> pages = new HashSet<>();
        int trunk = getInt(data, 32);
        int expected = getInt(data, 36);
        int guard = 0;
        while (trunk != 0) {
            if (trunk < 2 || trunk > pageCount || !pages.add(trunk) || guard++ > pageCount) {
                addError(errors, "invalid freelist trunk page " + trunk);
                break;
            }
            int base = (trunk - 1) * pageSize;
            int next = getInt(data, base);
            int leafCount = getInt(data, base + 4);
            int maxLeaves = Math.max(0, usable / 4 - 2);
            if (leafCount < 0 || leafCount > maxLeaves) {
                addError(errors, "freelist trunk " + trunk + " has invalid leaf count " + leafCount);
                break;
            }
            for (int i = 0; i < leafCount; i++) {
                int leaf = getInt(data, base + 8 + i * 4);
                if (leaf < 2 || leaf > pageCount || !pages.add(leaf)) {
                    addError(errors, "invalid freelist leaf page " + leaf);
                }
            }
            trunk = next;
        }
        if (pages.size() != expected) {
            addError(errors, "freelist header count " + expected + " != collected " + pages.size());
        }
        return pages;
    }

    private static int strictContentStart(byte[] data, int pageBase, int hdrOff, int pageSize) {
        int raw = getUShort(data, pageBase + hdrOff + 5);
        return (raw == 0 && pageSize == 65536) ? 65536 : raw;
    }

    private static void strictWalkTable(byte[] data, int pageSize, int usable, int pageCount,
                                        int pageNo, Set<Integer> visited, List<String> errors,
                                        List<List<Object>> collectRows) {
        if (pageNo < 1 || pageNo > pageCount) {
            addError(errors, "page number " + pageNo + " out of range");
            return;
        }
        if (!visited.add(pageNo)) {
            addError(errors, "page " + pageNo + " referenced more than once");
            return;
        }
        int base = (pageNo - 1) * pageSize;
        int hdrOff = pageNo == 1 ? HEADER_SIZE : 0;
        int type = data[base + hdrOff] & 0xFF;
        boolean interior = type == 0x05;
        boolean leaf = type == 0x0D;
        if (!interior && !leaf) {
            addError(errors, "page " + pageNo + " has type " + type + " (expected table interior/leaf)");
            return;
        }
        int headerLen = interior ? 12 : 8;
        int numCells = getUShort(data, base + hdrOff + 3);
        int contentStart = strictContentStart(data, base, hdrOff, pageSize);
        int pointerEnd = hdrOff + headerLen + numCells * 2;
        if (pointerEnd > usable) {
            addError(errors, "page " + pageNo + " cell pointer array overflows page");
            return;
        }
        if (contentStart < pointerEnd || contentStart > usable) {
            addError(errors, "page " + pageNo + " content start " + contentStart + " out of bounds");
            return;
        }
        if (interior) {
            int rightmost = getInt(data, base + hdrOff + 8);
            if (rightmost < 1 || rightmost > pageCount) {
                addError(errors, "page " + pageNo + " rightmost child " + rightmost + " out of range");
            }
            for (int i = 0; i < numCells; i++) {
                int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                if (ptr < contentStart || ptr >= usable) {
                    addError(errors, "page " + pageNo + " cell " + i + " pointer " + ptr + " out of bounds");
                    continue;
                }
                int pos = base + ptr + 4;
                VarInt key = readVarInt(data, pos, base + usable);
                if (key == null) {
                    addError(errors, "page " + pageNo + " cell " + i + " has unreadable key");
                    continue;
                }
                strictWalkTable(data, pageSize, usable, pageCount,
                        getInt(data, base + ptr), visited, errors, collectRows);
            }
            if (rightmost >= 1 && rightmost <= pageCount) {
                strictWalkTable(data, pageSize, usable, pageCount, rightmost, visited, errors, collectRows);
            }
            return;
        }
        // leaf table
        for (int i = 0; i < numCells; i++) {
            int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
            if (ptr < contentStart || ptr >= usable) {
                addError(errors, "page " + pageNo + " cell " + i + " pointer " + ptr + " out of bounds");
                continue;
            }
            String ctx = "page " + pageNo + " cell " + i;
            int pos = base + ptr;
            VarInt payloadSize = readVarInt(data, pos, base + usable);
            if (payloadSize == null || payloadSize.value() < 0 || payloadSize.value() > data.length) {
                addError(errors, ctx + ": invalid payload size");
                continue;
            }
            pos = payloadSize.next();
            VarInt rowid = readVarInt(data, pos, base + usable);
            if (rowid == null) {
                addError(errors, ctx + ": unreadable rowid");
                continue;
            }
            byte[] payload = strictAssemble(data, pageSize, usable, pageCount, payloadSize.value(),
                    rowid.next(), base, false, visited, errors, ctx);
            if (payload != null && collectRows != null) {
                List<Object> values = decodeRecord(payload);
                if (values == null) {
                    addError(errors, ctx + " record does not decode");
                } else {
                    collectRows.add(values);
                }
            }
        }
    }

    private static void strictWalkIndex(byte[] data, int pageSize, int usable, int pageCount,
                                        int pageNo, Set<Integer> visited, List<String> errors) {
        if (pageNo < 1 || pageNo > pageCount) {
            addError(errors, "index page number " + pageNo + " out of range");
            return;
        }
        if (!visited.add(pageNo)) {
            addError(errors, "index page " + pageNo + " referenced more than once");
            return;
        }
        int base = (pageNo - 1) * pageSize;
        int hdrOff = pageNo == 1 ? HEADER_SIZE : 0;
        int type = data[base + hdrOff] & 0xFF;
        boolean interior = type == 0x02;
        boolean leaf = type == 0x0A;
        if (!interior && !leaf) {
            addError(errors, "index page " + pageNo + " has type " + type + " (expected index interior/leaf)");
            return;
        }
        int headerLen = interior ? 12 : 8;
        int numCells = getUShort(data, base + hdrOff + 3);
        int contentStart = strictContentStart(data, base, hdrOff, pageSize);
        int pointerEnd = hdrOff + headerLen + numCells * 2;
        if (pointerEnd > usable) {
            addError(errors, "index page " + pageNo + " cell pointer array overflows page");
            return;
        }
        if (contentStart < pointerEnd || contentStart > usable) {
            addError(errors, "index page " + pageNo + " content start " + contentStart + " out of bounds");
            return;
        }
        if (interior) {
            int rightmost = getInt(data, base + hdrOff + 8);
            if (rightmost < 1 || rightmost > pageCount) {
                addError(errors, "index page " + pageNo + " rightmost child " + rightmost + " out of range");
            }
            for (int i = 0; i < numCells; i++) {
                int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                String ctx = "index page " + pageNo + " cell " + i;
                if (ptr < contentStart || ptr >= usable) {
                    addError(errors, ctx + " pointer " + ptr + " out of bounds");
                    continue;
                }
                int child = getInt(data, base + ptr);
                VarInt sepSize = readVarInt(data, base + ptr + 4, base + usable);
                if (sepSize == null || sepSize.value() < 0 || sepSize.value() > data.length) {
                    addError(errors, ctx + ": invalid separator size");
                    continue;
                }
                strictAssemble(data, pageSize, usable, pageCount, sepSize.value(), sepSize.next(),
                        base, true, visited, errors, ctx);
                strictWalkIndex(data, pageSize, usable, pageCount, child, visited, errors);
            }
            if (rightmost >= 1 && rightmost <= pageCount) {
                strictWalkIndex(data, pageSize, usable, pageCount, rightmost, visited, errors);
            }
            return;
        }
        for (int i = 0; i < numCells; i++) {
            int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
            String ctx = "index page " + pageNo + " cell " + i;
            if (ptr < contentStart || ptr >= usable) {
                addError(errors, ctx + " pointer " + ptr + " out of bounds");
                continue;
            }
            VarInt payloadSize = readVarInt(data, base + ptr, base + usable);
            if (payloadSize == null || payloadSize.value() < 0 || payloadSize.value() > data.length) {
                addError(errors, ctx + ": invalid payload size");
                continue;
            }
            strictAssemble(data, pageSize, usable, pageCount, payloadSize.value(), payloadSize.next(),
                    base, true, visited, errors, ctx);
        }
    }

    /** Strict payload assembly for validation; returns null (with an error recorded) on any problem. */
    private static byte[] strictAssemble(byte[] data, int pageSize, int usable, int pageCount,
                                         long p, int payloadPos, int cellBase, boolean index,
                                         Set<Integer> visited, List<String> errors, String ctx) {
        int pos = payloadPos;
        int local = localPayloadSize(p, usable, index);
        long localEnd = (long) pos + local + (p > local ? 4 : 0);
        if (localEnd > cellBase + usable) {
            addError(errors, ctx + ": local payload overflows page");
            return null;
        }
        byte[] out = new byte[(int) p];
        System.arraycopy(data, pos, out, 0, local);
        if (p == local) {
            return out;
        }
        int current = getInt(data, pos + local);
        long remaining = p - local;
        int copied = local;
        Set<Integer> chainSeen = new HashSet<>();
        while (remaining > 0) {
            if (current < 2 || current > pageCount || visited.contains(current) || !chainSeen.add(current)) {
                addError(errors, ctx + ": invalid overflow page " + current);
                return null;
            }
            visited.add(current);
            int obase = (current - 1) * pageSize;
            int next = getInt(data, obase);
            int take = (int) Math.min(remaining, usable - 4L);
            System.arraycopy(data, obase + 4, out, copied, take);
            copied += take;
            remaining -= take;
            current = next;
        }
        if (current != 0) {
            addError(errors, ctx + ": overflow chain longer than payload");
            return null;
        }
        return out;
    }

    private static List<Object> decodeRecord(byte[] payload) {
        VarInt headerSize = readVarInt(payload, 0, payload.length);
        if (headerSize == null || headerSize.value() <= 0 || headerSize.value() > payload.length) {
            return null;
        }
        long headerEnd = headerSize.value();
        List<Integer> types = new ArrayList<>();
        int offset = headerSize.next();
        while (offset < headerEnd) {
            VarInt t = readVarInt(payload, offset, (int) headerEnd);
            if (t == null) return null;
            types.add((int) t.value());
            offset = t.next();
        }
        if (offset != headerEnd) return null;
        long body = 0;
        int[] sizes = new int[types.size()];
        for (int i = 0; i < types.size(); i++) {
            int s = serialTypeSize(types.get(i));
            if (s < 0) return null;
            sizes[i] = s;
            body += s;
        }
        if (headerEnd + body > payload.length) return null;
        List<Object> values = new ArrayList<>(types.size());
        int at = (int) headerEnd;
        for (int i = 0; i < types.size(); i++) {
            Object v = decodeValue(payload, at, types.get(i), sizes[i]);
            if (v == INVALID) return null;
            values.add(v);
            at += sizes[i];
        }
        return values;
    }

    // ---- salvage-and-rebuild ----

    private record SchemaEntry(String type, String name, String tblName, long rootPage, String sql, long rowId) {}

    private record SalvagedRow(long rowId, List<Object> columns) {}

    private static final class SalvageWalker {
        final byte[] data;
        final int pageSize;
        final int usable;
        final int pageCount;
        final Set<Integer> visited = new HashSet<>();
        long pagesSkipped;

        SalvageWalker(byte[] data, int pageSize) {
            this.data = data;
            this.pageSize = pageSize;
            this.usable = usableOf(data, pageSize);
            this.pageCount = data.length / pageSize;
        }

        void walkTable(int page, List<SalvagedRow> out, Set<Long> seenRowids, long[] rowsSkipped) {
            if (page < 1 || page > pageCount || !visited.add(page)) {
                pagesSkipped++;
                return;
            }
            int base = (page - 1) * pageSize;
            int hdrOff = page == 1 ? HEADER_SIZE : 0;
            int type = data[base + hdrOff] & 0xFF;
            if (type == 0x05) {
                int ncell = getUShort(data, base + hdrOff + 3);
                if (hdrOff + 12 + ncell * 2 > pageSize) {
                    pagesSkipped++;
                    return;
                }
                for (int i = 0; i < ncell; i++) {
                    int ptr = getUShort(data, base + hdrOff + 12 + i * 2);
                    if (ptr < hdrOff + 12 || ptr + 4 > pageSize) {
                        pagesSkipped++;
                        continue;
                    }
                    int child = getInt(data, base + ptr);
                    walkTable(child, out, seenRowids, rowsSkipped);
                }
                walkTable(getInt(data, base + hdrOff + 8), out, seenRowids, rowsSkipped);
            } else if (type == 0x0D) {
                int ncell = getUShort(data, base + hdrOff + 3);
                if (hdrOff + 8 + ncell * 2 > pageSize) {
                    pagesSkipped++;
                    return;
                }
                for (int i = 0; i < ncell; i++) {
                    int ptr = getUShort(data, base + hdrOff + 8 + i * 2);
                    SalvagedRow row = tryReadLeafCell(base, ptr, seenRowids);
                    if (row == null) {
                        rowsSkipped[0]++;
                    } else {
                        out.add(row);
                    }
                }
            } else {
                pagesSkipped++;
            }
        }

        private SalvagedRow tryReadLeafCell(int base, int ptr, Set<Long> seenRowids) {
            if (ptr < 0 || ptr >= pageSize) return null;
            int pos = base + ptr;
            VarInt payloadSize = readVarInt(data, pos, base + pageSize);
            if (payloadSize == null || payloadSize.value() < 0 || payloadSize.value() > data.length) return null;
            pos = payloadSize.next();
            VarInt rowid = readVarInt(data, pos, base + pageSize);
            if (rowid == null) return null;
            pos = rowid.next();
            long p = payloadSize.value();
            int local = localPayloadSize(p, usable, false);
            if ((long) pos + local + (p > local ? 4 : 0) > base + usable) return null;
            byte[] payload = new byte[(int) p];
            System.arraycopy(data, pos, payload, 0, local);
            if (p > local) {
                int current = getInt(data, pos + local);
                long remaining = p - local;
                int copied = local;
                java.util.List<Integer> chain = new java.util.ArrayList<>();
                while (remaining > 0) {
                    if (current < 2 || current > pageCount || visited.contains(current)) {
                        pagesSkipped += chain.size();
                        return null;
                    }
                    visited.add(current);
                    chain.add(current);
                    int obase = (current - 1) * pageSize;
                    int next = getInt(data, obase);
                    int take = (int) Math.min(remaining, usable - 4L);
                    System.arraycopy(data, obase + 4, payload, copied, take);
                    copied += take;
                    remaining -= take;
                    current = next;
                }
                if (current != 0) {
                    pagesSkipped += chain.size();
                    return null;
                }
            }
            List<Object> values = decodeRecord(payload);
            if (values == null) return null;
            if (!seenRowids.add(rowid.value())) return null;
            return new SalvagedRow(rowid.value(), values);
        }
    }

    private static List<SchemaEntry> schemaEntriesFromRows(List<SalvagedRow> rows) {
        List<SchemaEntry> entries = new ArrayList<>();
        for (SalvagedRow row : rows) {
            List<Object> c = row.columns();
            if (c.size() < 5) continue;
            if (!(c.get(0) instanceof String type) || !(c.get(1) instanceof String name)
                    || !(c.get(2) instanceof String tbl) || !(c.get(3) instanceof Number root)) {
                continue;
            }
            Object sql = c.get(4);
            if (sql != null && !(sql instanceof String)) continue;
            entries.add(new SchemaEntry(type, name, tbl, root.longValue(),
                    sql == null ? null : (String) sql, row.rowId()));
        }
        return entries;
    }

    private static byte[] freshDatabaseSeed(int pageSize) {
        byte[] bytes = new byte[pageSize];
        System.arraycopy(DatabaseHeaderParser.MAGIC, 0, bytes, 0, DatabaseHeaderParser.MAGIC.length);
        putShort(bytes, 16, pageSize == 65536 ? 1 : pageSize);
        bytes[18] = 1;
        bytes[19] = 1;
        bytes[20] = 0;
        bytes[21] = 64;
        bytes[22] = 32;
        bytes[23] = 32;
        putInt(bytes, 24, 1);
        putInt(bytes, 28, 1);
        putInt(bytes, 32, 0);
        putInt(bytes, 36, 0);
        putInt(bytes, 40, 1);
        putInt(bytes, 44, 4);
        putInt(bytes, 52, 0);
        putInt(bytes, 56, 1);
        putInt(bytes, 92, 1);
        putInt(bytes, 96, SQLITE_VERSION);
        bytes[HEADER_SIZE] = 0x0D;
        putShort(bytes, HEADER_SIZE + 3, 0);
        putShort(bytes, HEADER_SIZE + 5, pageSize == 65536 ? 0 : pageSize);
        return bytes;
    }

    private static SalvageOutcome salvageToFreshDatabase(byte[] data, int pageSize, Path target,
                                                         List<String> baseWarnings) throws IOException {
        List<String> warnings = new ArrayList<>(baseWarnings);
        SalvageWalker walker = new SalvageWalker(data, pageSize);

        // Schema entries: tolerant walk of page 1 first, scanned-cell fallback second.
        List<SalvagedRow> schemaRows = new ArrayList<>();
        long[] schemaSkipped = {0};
        walker.walkTable(1, schemaRows, new HashSet<>(), schemaSkipped);
        List<SchemaEntry> entries = schemaEntriesFromRows(schemaRows);
        boolean schemaScanned = false;
        if (entries.isEmpty()) {
            for (SchemaCell cell : salvageSchemaCells(data, pageSize)) {
                int pos = 0;
                VarInt ps = readVarInt(cell.bytes(), pos, cell.bytes().length);
                if (ps == null) continue;
                pos = ps.next();
                VarInt rid = readVarInt(cell.bytes(), pos, cell.bytes().length);
                if (rid == null) continue;
                List<Object> values = decodeRecord(java.util.Arrays.copyOfRange(cell.bytes(), rid.next(), cell.bytes().length));
                if (values == null || values.size() < 5) continue;
                List<SalvagedRow> one = List.of(new SalvagedRow(cell.rowId(), values));
                entries.addAll(schemaEntriesFromRows(one));
            }
            // Dedupe by type+name, keep first.
            Map<String, SchemaEntry> byKey = new LinkedHashMap<>();
            for (SchemaEntry e : entries) {
                byKey.putIfAbsent(e.type() + "\u0000" + e.name(), e);
            }
            entries = new ArrayList<>(byKey.values());
            schemaScanned = !entries.isEmpty();
        }
        if (walker.pagesSkipped > 0) {
            warnings.add("schema walk skipped " + walker.pagesSkipped + " page(s)");
        }

        write(target, freshDatabaseSeed(pageSize));
        List<TableStat> stats = new ArrayList<>();
        int tablesCreated = 0;
        int indexesCreated = 0;
        long totalRows = 0;

        try (Database db = Database.open(target.toString())) {
            BTreeWriter writer = new BTreeWriter(db);
            Map<String, Integer> tableRoots = new LinkedHashMap<>();
            Map<String, List<BTreeReader.Row>> rowsByTable = new LinkedHashMap<>();
            Map<String, List<String>> columnsByTable = new HashMap<>();

            for (SchemaEntry entry : entries) {
                if (!"table".equals(entry.type())) {
                    continue;
                }
                long pagesBefore = walker.pagesSkipped;
                List<SalvagedRow> salvaged = new ArrayList<>();
                long[] rowsSkipped = {0};
                if (entry.rootPage() >= 1 && entry.rootPage() <= walker.pageCount) {
                    walker.walkTable((int) entry.rootPage(), salvaged, new HashSet<>(), rowsSkipped);
                }
                long skippedPages = walker.pagesSkipped - pagesBefore;
                long skipped = rowsSkipped[0];
                int newRoot;
                try {
                    newRoot = writer.createTableRoot();
                    writer.insertRowWithId(1, entry.rowId(),
                            List.of("table", entry.name(), entry.tblName(), (long) newRoot,
                                    entry.sql() == null ? "" : entry.sql()));
                } catch (RuntimeException e) {
                    warnings.add("could not recreate table " + entry.name() + ": " + e.getMessage());
                    stats.add(new TableStat(entry.name(), 0, skipped + salvaged.size(), skippedPages));
                    continue;
                }
                tablesCreated++;
                tableRoots.put(entry.name(), newRoot);
                List<BTreeReader.Row> converted = new ArrayList<>();
                long recovered = 0;
                for (SalvagedRow row : salvaged) {
                    try {
                        writer.insertRowWithId(newRoot, row.rowId(), row.columns());
                        recovered++;
                        converted.add(new BTreeReader.Row(row.rowId(), row.columns()));
                    } catch (RuntimeException e) {
                        skipped++;
                    }
                }
                rowsByTable.put(entry.name(), converted);
                columnsByTable.put(entry.name(), parseTableColumns(entry.sql()));
                totalRows += recovered;
                stats.add(new TableStat(entry.name(), recovered, skipped, skippedPages));
            }

            for (SchemaEntry entry : entries) {
                if (!"index".equals(entry.type())) {
                    continue;
                }
                if (entry.sql() == null) {
                    warnings.add("skipped auto-index " + entry.name() + " (no SQL text to rebuild from)");
                    continue;
                }
                List<BTreeReader.Row> rows = rowsByTable.get(entry.tblName());
                List<String> indexCols = parseIndexColumns(entry.sql());
                List<String> tableCols = columnsByTable.get(entry.tblName());
                if (rows == null || indexCols == null || tableCols == null) {
                    warnings.add("skipped index " + entry.name() + " (table or columns unavailable)");
                    continue;
                }
                try {
                    int newRoot = writer.createIndexRoot();
                    writer.insertRowWithId(1, entry.rowId(),
                            List.of("index", entry.name(), entry.tblName(), (long) newRoot, entry.sql()));
                    writer.rebuildIndexFromRows(newRoot, rows, indexCols, tableCols);
                    indexesCreated++;
                } catch (RuntimeException e) {
                    warnings.add("could not rebuild index " + entry.name() + ": " + e.getMessage());
                }
            }
        }

        // Final guarantee check: whatever salvage produced must validate, or an
        // empty (valid) database is written instead.
        byte[] finalBytes = Files.readAllBytes(target);
        List<String> finalErrors = validateDatabase(finalBytes, pageSize);
        if (!finalErrors.isEmpty()) {
            warnings.add("salvaged database failed final validation (" + finalErrors.get(0)
                    + "); wrote an empty database instead");
            write(target, freshDatabaseSeed(pageSize));
            return new SalvageOutcome(pageSize, 1, schemaScanned, 0, 0, 0, warnings, List.of());
        }
        return new SalvageOutcome(pageSize, finalBytes.length / pageSize, schemaScanned,
                tablesCreated, indexesCreated, totalRows, warnings, stats);
    }

    private static String matchingParenContent(String sql, int openPos) {
        int depth = 0;
        for (int i = openPos; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '(') depth++;
            if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return sql.substring(openPos + 1, i);
                }
            }
        }
        return null;
    }

    private static java.util.List<String> splitTopLevel(String content) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (ch == '(') depth++;
            if (ch == ')') depth--;
            if (ch == ',' && depth == 0) {
                parts.add(content.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(content.substring(start));
        return parts;
    }

    private static String stripQuotes(String ident) {
        String t = ident.trim();
        if (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '"' && last == '"') || (first == '`' && last == '`')
                    || (first == '[' && last == ']') || (first == '\'' && last == '\'')) {
                return t.substring(1, t.length() - 1);
            }
        }
        return t;
    }

    private static List<String> parseTableColumns(String sql) {
        if (sql == null) return null;
        int open = sql.indexOf('(');
        if (open < 0) return null;
        String content = matchingParenContent(sql, open);
        if (content == null) return null;
        List<String> cols = new ArrayList<>();
        for (String def : splitTopLevel(content)) {
            String trimmed = def.trim();
            if (trimmed.isEmpty()) continue;
            String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("CONSTRAINT") || upper.startsWith("PRIMARY")
                    || upper.startsWith("FOREIGN") || upper.startsWith("UNIQUE")
                    || upper.startsWith("CHECK") || upper.startsWith("KEY")) {
                continue;
            }
            String first = trimmed.split("\\s+", 2)[0];
            cols.add(stripQuotes(first));
        }
        return cols.isEmpty() ? null : cols;
    }

    private static List<String> parseIndexColumns(String sql) {
        if (sql == null) return null;
        int onPos = sql.toUpperCase(java.util.Locale.ROOT).indexOf(" ON ");
        if (onPos < 0) return null;
        int open = sql.indexOf('(', onPos);
        if (open < 0) return null;
        // Expression indexes have nested parens inside the column list items.
        String content = matchingParenContent(sql, open);
        if (content == null) return null;
        List<String> cols = new ArrayList<>();
        for (String item : splitTopLevel(content)) {
            String trimmed = item.trim();
            if (trimmed.isEmpty() || trimmed.contains("(")) {
                return null; // expression index: cannot rebuild from rows alone
            }
            String first = trimmed.split("\\s+", 2)[0];
            cols.add(stripQuotes(first));
        }
        return cols.isEmpty() ? null : cols;
    }

    private static int getUShort(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    private static int getInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24)
                | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8)
                | (bytes[offset + 3] & 0xFF);
    }

    private static long getLong(byte[] bytes, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (bytes[offset + i] & 0xFFL);
        }
        return value;
    }

    private static void putShort(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 8);
        bytes[offset + 1] = (byte) value;
    }

    private static void putInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }
}
