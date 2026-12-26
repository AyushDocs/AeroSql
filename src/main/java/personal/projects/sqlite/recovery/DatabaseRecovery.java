package personal.projects.sqlite.recovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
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
                                 List<TableStat> tableStats, boolean healthy) {

        public RecoveryReport(int pageSize, int pageCount, boolean headerRepaired,
                              boolean schemaRebuilt, boolean schemaInitialized,
                              int tables, int indexes, long rows, List<String> warnings,
                              List<TableStat> tableStats) {
            this(pageSize, pageCount, headerRepaired, schemaRebuilt, schemaInitialized,
                    tables, indexes, rows, warnings, tableStats, false);
        }

        /** Backwards-compatible constructor without per-table salvage stats. */
        public RecoveryReport(int pageSize, int pageCount, boolean headerRepaired,
                              boolean schemaRebuilt, boolean schemaInitialized,
                              int tables, int indexes, long rows, List<String> warnings) {
            this(pageSize, pageCount, headerRepaired, schemaRebuilt, schemaInitialized,
                    tables, indexes, rows, warnings, List.of(), false);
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

        // Fast path: structural validation independent of schema SQL text. If the
        // original is not damaged, do not rewrite it. Only run the expensive full
        // walk when cheap header checks look sane.
        byte[] originalTrimmed = Arrays.copyOf(original, pageCount * pageSize);
        boolean maybeHealthy = original.length == originalTrimmed.length
                && original.length >= HEADER_SIZE
                && DatabaseHeaderParser.hasMagic(original)
                && isValidPageSize(pageSize)
                && getInt(original, 28) == pageCount
                && getInt(original, 52) == 0
                && getInt(original, 64) == 0;
        if (maybeHealthy) {
            List<String> notes = new ArrayList<>();
            List<String> originalErrors = validateDatabase(originalTrimmed, pageSize, notes);
            if (originalErrors.isEmpty()) {
                warnings.addAll(notes);
                Inspection inspection = inspect(normalizedSource, warnings);
                return new RecoveryReport(pageSize, pageCount, false, false, false,
                        inspection.tables(), inspection.indexes(), inspection.rows(),
                        List.copyOf(warnings), List.of(), true);
            }
            // Header looked sane but structure was invalid: skip repair+revalidate
            // (header repair won't help) and go straight to salvage.
            warnings.add("fast-path recovery failed validation (" + originalErrors.size()
                    + " problem(s), first: " + originalErrors.get(0) + "); salvaging surviving rows into a fresh database");
            SalvageOutcome salvage = salvageToFreshDatabase(originalTrimmed, pageSize, normalizedTarget, warnings);
            return new RecoveryReport(salvage.pageSize(), salvage.pageCount(), false,
                    salvage.schemaRebuilt(), false,
                    salvage.tables(), salvage.indexes(), salvage.rows(),
                    List.copyOf(salvage.warnings()), salvage.tableStats(), false);
        }

        // Damaged path: repair header/schema in-memory, then revalidate; if still
        // invalid, salvage into a fresh database through the normal writer.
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

        List<String> repairedNotes = new ArrayList<>();
        List<String> validationErrors = validateDatabase(recovered, pageSize, repairedNotes);
        if (validationErrors.isEmpty()) {
            warnings.addAll(repairedNotes);
            write(normalizedTarget, recovered);
            Inspection inspection = inspect(normalizedTarget, warnings);
            return new RecoveryReport(pageSize, pageCount, headerRepaired, schemaRebuilt,
                    schemaInitialized, inspection.tables(), inspection.indexes(),
                    inspection.rows(), List.copyOf(warnings), List.of(), false);
        }

        warnings.add("fast-path recovery failed validation (" + validationErrors.size()
                + " problem(s), first: " + validationErrors.get(0) + "); salvaging surviving rows into a fresh database");
        SalvageOutcome salvage = salvageToFreshDatabase(recovered, pageSize, normalizedTarget, warnings);
        return new RecoveryReport(salvage.pageSize(), salvage.pageCount(), headerRepaired,
                schemaRebuilt || salvage.schemaRebuilt(), schemaInitialized,
                salvage.tables(), salvage.indexes(), salvage.rows(),
                List.copyOf(salvage.warnings()), salvage.tableStats(), false);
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

        // Trust a valid header only when file length and the header page count
        // agree with its page-size value: correct magic plus a power-of-two page
        // size in 512..65536 (readPageSize returns -1 for anything else, 65536
        // for raw 1), length a whole number of pages, and offset-28 page count
        // equal to length / pageSize. Otherwise fall back to scoring-based
        // inference (which can mis-fire on truncated files, where sub-page
        // strides score points from coincidental payload bytes).
        if (bytes.length >= HEADER_SIZE && DatabaseHeaderParser.hasMagic(bytes)) {
            int headerPageSize = DatabaseHeaderParser.readPageSize(bytes);
            if (headerPageSize > 0
                    && bytes.length % headerPageSize == 0
                    && getInt(bytes, PAGE_COUNT_OFFSET) == bytes.length / headerPageSize) {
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
        long valid = 0;
        long invalid = 0;
        // Score over ALL pages (not a 128-page sample): sub-multiple strides get
        // coincidental type-byte hits mid-page, and multiple strides sample only
        // true page starts; counting every page lets the true stride win on the
        // plausible-page count. A hit also requires a plausible b-tree header
        // (cell-pointer array and content-start inside the candidate page), which
        // rejects most mid-page coincidences.
        for (long page = 1; page <= pages; page++) {
            long offsetL = (page - 1) * (long) pageSize + (page == 1 ? HEADER_SIZE : 0);
            if (offsetL + 8 > bytes.length) {
                invalid++;
                continue;
            }
            int offset = (int) offsetL;
            int type = bytes[offset] & 0xFF;
            if (!isBtreePageType(type)) {
                invalid++;
                continue;
            }
            int headerLen = (type == 0x05 || type == 0x02) ? 12 : 8;
            if (offset + headerLen + 2 > bytes.length) {
                invalid++;
                continue;
            }
            int numCells = getUShort(bytes, offset + 3);
            int contentStart = getUShort(bytes, offset + 5);
            if (contentStart == 0 && pageSize == 65536) {
                contentStart = 65536;
            }
            int pointerEnd = headerLen + numCells * 2;
            if (pointerEnd > pageSize || contentStart < pointerEnd || contentStart > pageSize) {
                invalid++;
            } else {
                valid++;
            }
        }
        // Count of plausible b-tree pages over the whole file: the true stride
        // maximises it (sub-multiples only hit true starts plus rare coincidences
        // that pass plausibility; multiples hit a strict subset). Overflow pages
        // are legitimately invalid at the true stride, so do not subtract them.
        long score = valid * 1000L;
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
    // Mirrors the checks sqlite3's PRAGMA integrity_check performs that are
    // visible in the file format: header constants, page/cell bounds, freeblock
    // chains, coverage+fragmentation accounting, rowid/key ordering, uniform
    // depth, overflow chain lengths, freelist accounting, and index-vs-table
    // cross-checks. Any mismatch rejects the fast path -> salvage-rebuild.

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

    private record WalkInfo(long minKey, long maxKey, int depth, boolean empty) {}

    private static final class StrictWalker {
        final byte[] data;
        final int pageSize;
        final int usable;
        final int pageCount;
        final Set<Integer> visited = new HashSet<>();
        final List<String> errors;

        StrictWalker(byte[] data, int pageSize, List<String> errors) {
            this.data = data;
            this.pageSize = pageSize;
            this.usable = usableOf(data, pageSize);
            this.pageCount = data.length / pageSize;
            this.errors = errors;
        }

        int contentStart(int base, int hdrOff) {
            int raw = getUShort(data, base + hdrOff + 5);
            return (raw == 0 && pageSize == 65536) ? 65536 : raw;
        }

        /** Validates header bounds + freeblock chain (mirrors btreeComputeFreeSpace); returns numCells or -1. */
        int validatePageHeader(int pageNo, int base, int hdrOff, int headerLen, List<int[]> ranges) {
            int numCells = getUShort(data, base + hdrOff + 3);
            int cs = contentStart(base, hdrOff);
            int pointerEnd = hdrOff + headerLen + numCells * 2;
            if (pointerEnd > usable) {
                addError(errors, "page " + pageNo + " cell pointer array overflows page");
                return -1;
            }
            if (cs < pointerEnd || cs > usable) {
                addError(errors, "page " + pageNo + " content start " + cs + " out of bounds");
                return -1;
            }
            // Freeblock chain (btreeComputeFreeSpace rules).
            int nFree = (data[base + hdrOff + 7] & 0xFF) + cs;
            int pc = getUShort(data, base + hdrOff + 1);
            if (pc > 0) {
                if (pc < cs) {
                    addError(errors, "page " + pageNo + " first freeblock before content area");
                    return -1;
                }
                while (true) {
                    if (pc > usable - 4) {
                        addError(errors, "page " + pageNo + " freeblock off end of page");
                        return -1;
                    }
                    int next = getUShort(data, base + pc);
                    int size = getUShort(data, base + pc + 2);
                    nFree += size;
                    ranges.add(new int[]{pc, pc + size});
                    if (next == 0) {
                        if (pc + size > usable) {
                            addError(errors, "page " + pageNo + " last freeblock extends past page end");
                            return -1;
                        }
                        break;
                    }
                    if (next <= pc + size + 3) {
                        addError(errors, "page " + pageNo + " freeblock chain not ascending");
                        return -1;
                    }
                    pc = next;
                }
            }
            int iCellFirst = hdrOff + headerLen + numCells * 2;
            if (nFree > usable || nFree < iCellFirst) {
                addError(errors, "page " + pageNo + " free-space accounting inconsistent");
                return -1;
            }
            return numCells;
        }

        /** Coverage + fragmentation accounting mirroring integrity.c. */
        void checkCoverage(int pageNo, int hdrOff, int headerLen, int numCells,
                           List<int[]> ranges) {
            int cs = contentStart((pageNo - 1) * pageSize, hdrOff);
            List<int[]> sorted = new ArrayList<>(ranges);
            sorted.sort(java.util.Comparator.comparingInt(r -> r[0]));
            long prevEnd = cs;
            long frag = 0;
            boolean overlap = false;
            for (int[] r : sorted) {
                if (r[0] < prevEnd) {
                    addError(errors, "page " + pageNo + " overlapping cells/freeblocks at " + r[0]);
                    overlap = true;
                    break;
                }
                frag += r[0] - prevEnd;
                prevEnd = r[1];
            }
            if (!overlap) {
                frag += usable - prevEnd;
                int reported = data[(pageNo - 1) * pageSize + hdrOff + 7] & 0xFF;
                if (frag != reported) {
                    addError(errors, "page " + pageNo + " fragmentation of " + frag + " reported as " + reported);
                }
            }
        }

        WalkInfo walkTable(int pageNo, boolean isRoot, Map<Long, List<Object>> collect) {
            if (pageNo < 1 || pageNo > pageCount) {
                addError(errors, "page number " + pageNo + " out of range");
                return null;
            }
            if (!visited.add(pageNo)) {
                addError(errors, "page " + pageNo + " referenced more than once");
                return null;
            }
            int base = (pageNo - 1) * pageSize;
            int hdrOff = pageNo == 1 ? HEADER_SIZE : 0;
            int type = data[base + hdrOff] & 0xFF;
            boolean interior = type == 0x05;
            boolean leaf = type == 0x0D;
            if (!interior && !leaf) {
                addError(errors, "page " + pageNo + " has type " + type + " (expected table interior/leaf)");
                return null;
            }
            int headerLen = interior ? 12 : 8;
            List<int[]> ranges = new ArrayList<>();
            int numCells = validatePageHeader(pageNo, base, hdrOff, headerLen, ranges);
            if (numCells < 0) {
                return null;
            }
            int cs = contentStart(base, hdrOff);
            if (leaf) {
                long prevRowid = Long.MIN_VALUE;
                long min = Long.MAX_VALUE;
                long max = Long.MIN_VALUE;
                for (int i = 0; i < numCells; i++) {
                    int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                    String ctx = "page " + pageNo + " cell " + i;
                    if (ptr < cs || ptr > usable - 4) {
                        addError(errors, ctx + " offset " + ptr + " out of range");
                        continue;
                    }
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
                    long rid = rowid.value();
                    if (rid <= prevRowid) {
                        addError(errors, ctx + ": rowid " + rid + " out of order");
                    }
                    prevRowid = rid;
                    min = Math.min(min, rid);
                    max = Math.max(max, rid);
                    int local = localPayloadSize(payloadSize.value(), usable, false);
                    long cellEnd = (long) rowid.next() + local + (payloadSize.value() > local ? 4 : 0);
                    ranges.add(new int[]{ptr, (int) (cellEnd - base)});
                    byte[] payload = strictAssemble(payloadSize.value(), rowid.next(), base, false, ctx);
                    if (payload != null && collect != null) {
                        List<Object> values = decodeRecordStrict(payload);
                        if (values == null) {
                            addError(errors, ctx + " record does not decode exactly");
                        } else if (collect.put(rid, values) != null) {
                            addError(errors, ctx + " duplicate rowid " + rid);
                        }
                    }
                }
                checkCoverage(pageNo, hdrOff, headerLen, numCells, ranges);
                if (numCells == 0 && !isRoot) {
                    addError(errors, "page " + pageNo + " is an empty non-root leaf");
                }
                return new WalkInfo(numCells == 0 ? 0 : min, numCells == 0 ? 0 : max, 0, numCells == 0);
            }
            // interior table
            int rightmost = getInt(data, base + hdrOff + 8);
            if (rightmost < 1 || rightmost > pageCount) {
                addError(errors, "page " + pageNo + " rightmost child " + rightmost + " out of range");
                return null;
            }
            List<WalkInfo> childInfos = new ArrayList<>();
            List<Long> keys = new ArrayList<>();
            for (int i = 0; i < numCells; i++) {
                int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                String ctx = "page " + pageNo + " cell " + i;
                if (ptr < cs || ptr > usable - 4) {
                    addError(errors, ctx + " offset " + ptr + " out of range");
                    childInfos.add(null);
                    keys.add(null);
                    continue;
                }
                int child = getInt(data, base + ptr);
                VarInt key = readVarInt(data, base + ptr + 4, base + usable);
                if (key == null) {
                    addError(errors, ctx + ": unreadable key");
                    childInfos.add(null);
                    keys.add(null);
                    continue;
                }
                ranges.add(new int[]{ptr, key.next() - base});
                keys.add(key.value());
                childInfos.add(walkTable(child, false, collect));
            }
            WalkInfo rightInfo = walkTable(rightmost, false, collect);
            childInfos.add(rightInfo);
            checkCoverage(pageNo, hdrOff, headerLen, numCells, ranges);
            int depth = -1;
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (int i = 0; i < childInfos.size(); i++) {
                WalkInfo ci = childInfos.get(i);
                if (ci == null) continue;
                if (depth == -1) {
                    depth = ci.depth() + 1;
                } else if (ci.depth() + 1 != depth) {
                    addError(errors, "page " + pageNo + " child depth differs");
                }
                if (!ci.empty()) {
                    min = Math.min(min, ci.minKey());
                    max = Math.max(max, ci.maxKey());
                }
                Long key = i < keys.size() ? keys.get(i) : null;
                if (key != null) {
                    WalkInfo next = i + 1 < childInfos.size() ? childInfos.get(i + 1) : null;
                    if (!ci.empty() && key < ci.maxKey()) {
                        addError(errors, "page " + pageNo + " cell " + i + " key " + key + " < child max " + ci.maxKey());
                    }
                    if (next != null && !next.empty() && key >= next.minKey()) {
                        addError(errors, "page " + pageNo + " cell " + i + " key " + key + " >= next child min " + next.minKey());
                    }
                }
            }
            if (numCells == 0 && !isRoot) {
                addError(errors, "page " + pageNo + " is an empty non-root interior page");
            }
            boolean empty = childInfos.stream().allMatch(ci -> ci == null || ci.empty());
            return new WalkInfo(empty ? 0 : min, empty ? 0 : max, Math.max(depth, 0), empty);
        }

        int walkIndex(int pageNo, boolean isRoot, List<List<Object>> recordsOut) {
            if (pageNo < 1 || pageNo > pageCount) {
                addError(errors, "index page number " + pageNo + " out of range");
                return -1;
            }
            if (!visited.add(pageNo)) {
                addError(errors, "index page " + pageNo + " referenced more than once");
                return -1;
            }
            int base = (pageNo - 1) * pageSize;
            int hdrOff = pageNo == 1 ? HEADER_SIZE : 0;
            int type = data[base + hdrOff] & 0xFF;
            boolean interior = type == 0x02;
            boolean leaf = type == 0x0A;
            if (!interior && !leaf) {
                addError(errors, "index page " + pageNo + " has type " + type + " (expected index interior/leaf)");
                return -1;
            }
            int headerLen = interior ? 12 : 8;
            List<int[]> ranges = new ArrayList<>();
            int numCells = validatePageHeader(pageNo, base, hdrOff, headerLen, ranges);
            if (numCells < 0) {
                return -1;
            }
            int cs = contentStart(base, hdrOff);
            if (leaf) {
                for (int i = 0; i < numCells; i++) {
                    int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                    String ctx = "index page " + pageNo + " cell " + i;
                    if (ptr < cs || ptr > usable - 4) {
                        addError(errors, ctx + " offset " + ptr + " out of range");
                        continue;
                    }
                    VarInt payloadSize = readVarInt(data, base + ptr, base + usable);
                    if (payloadSize == null || payloadSize.value() < 0 || payloadSize.value() > data.length) {
                        addError(errors, ctx + ": invalid payload size");
                        continue;
                    }
                    int local = localPayloadSize(payloadSize.value(), usable, true);
                    long cellEnd = (long) payloadSize.next() + local + (payloadSize.value() > local ? 4 : 0);
                    ranges.add(new int[]{ptr, (int) (cellEnd - base)});
                    byte[] payload = strictAssemble(payloadSize.value(), payloadSize.next(), base, true, ctx);
                    if (payload != null && recordsOut != null) {
                        List<Object> values = decodeRecordStrict(payload);
                        if (values == null) {
                            addError(errors, ctx + " record does not decode exactly");
                        } else {
                            recordsOut.add(values);
                        }
                    }
                }
                checkCoverage(pageNo, hdrOff, headerLen, numCells, ranges);
                if (numCells == 0 && !isRoot) {
                    addError(errors, "index page " + pageNo + " is an empty non-root leaf");
                }
                return 0;
            }
            int rightmost = getInt(data, base + hdrOff + 8);
            if (rightmost < 1 || rightmost > pageCount) {
                addError(errors, "index page " + pageNo + " rightmost child " + rightmost + " out of range");
                return -1;
            }
            int depth = -1;
            for (int i = 0; i < numCells; i++) {
                int ptr = getUShort(data, base + hdrOff + headerLen + i * 2);
                String ctx = "index page " + pageNo + " cell " + i;
                if (ptr < cs || ptr > usable - 4) {
                    addError(errors, ctx + " offset " + ptr + " out of range");
                    continue;
                }
                int child = getInt(data, base + ptr);
                VarInt sepSize = readVarInt(data, base + ptr + 4, base + usable);
                if (sepSize == null || sepSize.value() < 0 || sepSize.value() > data.length) {
                    addError(errors, ctx + ": invalid separator size");
                    continue;
                }
                int local = localPayloadSize(sepSize.value(), usable, true);
                long cellEnd = (long) sepSize.next() + local + (sepSize.value() > local ? 4 : 0);
                ranges.add(new int[]{ptr, (int) (cellEnd - base)});
                int childDepth = walkIndex(child, false, recordsOut);
                if (childDepth >= 0) {
                    if (depth == -1) depth = childDepth + 1;
                    else if (childDepth + 1 != depth) addError(errors, "index page " + pageNo + " child depth differs");
                }
                byte[] payload = strictAssemble(sepSize.value(), sepSize.next(), base, true, ctx);
                if (payload != null && recordsOut != null) {
                    List<Object> values = decodeRecordStrict(payload);
                    if (values == null) {
                        addError(errors, ctx + " separator does not decode exactly");
                    } else {
                        recordsOut.add(values);
                    }
                }
            }
            int rightDepth = walkIndex(rightmost, false, recordsOut);
            if (rightDepth >= 0) {
                if (depth == -1) depth = rightDepth + 1;
                else if (rightDepth + 1 != depth) addError(errors, "index page " + pageNo + " child depth differs");
            }
            checkCoverage(pageNo, hdrOff, headerLen, numCells, ranges);
            if (numCells == 0 && !isRoot) {
                addError(errors, "index page " + pageNo + " is an empty non-root interior page");
            }
            return Math.max(depth, 0);
        }

        byte[] strictAssemble(long p, int payloadPos, int cellBase, boolean index, String ctx) {
            int local = localPayloadSize(p, usable, index);
            long localEnd = (long) payloadPos + local + (p > local ? 4 : 0);
            if (localEnd > cellBase + usable) {
                addError(errors, ctx + ": local payload overflows page");
                return null;
            }
            byte[] out = new byte[(int) p];
            System.arraycopy(data, payloadPos, out, 0, local);
            if (p == local) {
                return out;
            }
            int current = getInt(data, payloadPos + local);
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
    }

    private static List<String> validateDatabase(byte[] data, int pageSize) {
        return validateDatabase(data, pageSize, new ArrayList<>());
    }

    private static List<String> validateDatabase(byte[] data, int pageSize, List<String> notes) {
        List<String> errors = new ArrayList<>();
        if (data.length == 0 || data.length % pageSize != 0) {
            addError(errors, "file size " + data.length + " is not a multiple of page size " + pageSize);
            return errors;
        }
        int pageCount = data.length / pageSize;
        if (!DatabaseHeaderParser.hasMagic(data)) {
            addError(errors, "missing SQLite magic");
        }
        int psField = getUShort(data, 16);
        int declaredPageSize = (psField == 1) ? 65536 : psField;
        if (declaredPageSize != pageSize || !isValidPageSize(declaredPageSize)) {
            addError(errors, "invalid page size in header: " + psField);
        }
        if (getInt(data, 28) != pageCount) {
            addError(errors, "header page count " + getInt(data, 28) + " != file pages " + pageCount);
        }
        if (getInt(data, 52) != 0 || getInt(data, 64) != 0) {
            addError(errors, "auto-vacuum/incremental-vacuum databases are not accepted by the fast path");
            return errors;
        }
        if ((data[21] & 0xFF) != 64 || (data[22] & 0xFF) != 32 || (data[23] & 0xFF) != 32) {
            addError(errors, "header payload fractions are not 64/32/32");
        }
        if (getInt(data, 92) != getInt(data, 24)) {
            addError(errors, "version-valid-for does not match change counter");
        }

        StrictWalker walker = new StrictWalker(data, pageSize, errors);
        Map<Long, List<Object>> schemaCollect = new LinkedHashMap<>();
        walker.walkTable(1, true, schemaCollect);
        List<List<Object>> schemaRows = new ArrayList<>(schemaCollect.values());

        Map<String, Map<Long, List<Object>>> tableRows = new HashMap<>();
        Map<String, String> tableSql = new HashMap<>();
        for (List<Object> row : schemaRows) {
            if (row.size() < 5 || !(row.get(0) instanceof String kind)) {
                continue;
            }
            if (!"table".equals(kind) && !"index".equals(kind)) {
                // view/trigger/other schema objects: sql text is opaque; nothing to walk.
                continue;
            }
            if (!(row.get(3) instanceof Number rootNum)) {
                addError(errors, "schema entry " + row.get(1) + " has no root page");
                continue;
            }
            int root = rootNum.intValue();
            String name = String.valueOf(row.get(1));
            if ("table".equals(kind)) {
                String sql = row.get(4) instanceof String s ? s : null;
                tableSql.put(name, sql);
                if (root == 0) {
                    // virtual/empty table mapping
                    continue;
                }
                Map<Long, List<Object>> rows = new LinkedHashMap<>();
                walker.walkTable(root, true, rows);
                tableRows.put(name, rows);
            } else {
                if (root == 0) {
                    continue;
                }
                String idxSql = row.get(4) instanceof String s ? s : null;
                List<List<Object>> indexRecords = new ArrayList<>();
                walker.walkIndex(root, true, indexRecords);
                // Keys must be in strictly increasing record order.
                for (int i = 1; i < indexRecords.size(); i++) {
                    if (compareDecodedRecords(indexRecords.get(i - 1), indexRecords.get(i)) >= 0) {
                        addError(errors, "index " + name + " keys out of order at record " + i);
                        break;
                    }
                }
                crossCheckIndex(name, String.valueOf(row.get(2)),
                        idxSql,
                        tableRows.get(String.valueOf(row.get(2))),
                        tableSql.get(String.valueOf(row.get(2))),
                        indexRecords, errors, notes);
            }
        }

        Set<Integer> freelist = collectFreelistPages(data, pageSize, walker.usable, pageCount, errors);
        for (int p = 1; p <= pageCount; p++) {
            boolean inTree = walker.visited.contains(p);
            boolean inFreelist = freelist.contains(p);
            if (inTree && inFreelist) {
                addError(errors, "page " + p + " is both in a b-tree and on the freelist");
            } else if (!inTree && !inFreelist) {
                addError(errors, "page " + p + " is never used");
            }
        }
        return errors;
    }

    private static void crossCheckIndex(String indexName, String tableName, String indexSql,
                                        Map<Long, List<Object>> rows, String tableSql,
                                        List<List<Object>> actualRecords, List<String> errors,
                                        List<String> notes) {
        if (rows == null) {
            notes.add("index " + indexName + ": skipped row cross-check (table " + tableName + " not walked); index b-tree structure validated");
            return;
        }
        if (tableSql != null && tableSql.toUpperCase(java.util.Locale.ROOT).contains("WITHOUT ROWID")) {
            notes.add("index " + indexName + ": skipped row cross-check (WITHOUT ROWID table " + tableName + "); index b-tree structure validated");
            return;
        }
        if (indexSql != null && indexSql.toUpperCase(java.util.Locale.ROOT).contains(" WHERE ")) {
            notes.add("index " + indexName + ": skipped row cross-check (partial index); index b-tree structure validated");
            return;
        }
        List<String> indexCols = parseIndexColumns(indexSql);
        List<String> tableCols = parseTableColumns(tableSql);
        if (indexCols == null || tableCols == null) {
            notes.add("index " + indexName + ": skipped row cross-check (index/table columns not decodable, e.g. expression/partial index); index b-tree structure validated");
            return;
        }
        Map<String, Integer> expected = new HashMap<>();
        for (Map.Entry<Long, List<Object>> e : rows.entrySet()) {
            List<Object> key = new ArrayList<>();
            for (String col : indexCols) {
                if ("rowid".equalsIgnoreCase(col)) {
                    key.add(e.getKey());
                    continue;
                }
                int idx = -1;
                for (int i = 0; i < tableCols.size(); i++) {
                    if (tableCols.get(i).equalsIgnoreCase(col)) idx = i;
                }
                if (idx < 0 || idx >= e.getValue().size()) {
                    addError(errors, "index " + indexName + " column " + col + " missing in table " + tableName);
                    return;
                }
                key.add(e.getValue().get(idx));
            }
            key.add(e.getKey());
            expected.merge(canonRecord(key), 1, Integer::sum);
        }
        Map<String, Integer> actual = new HashMap<>();
        for (List<Object> rec : actualRecords) {
            actual.merge(canonRecord(rec), 1, Integer::sum);
        }
        if (!expected.equals(actual)) {
            addError(errors, "index " + indexName + " does not match table " + tableName
                    + " (expected " + expected.size() + " distinct keys, found " + actual.size() + ")");
        }
    }

    private static String canonValue(Object v) {
        if (v == null) return "0:";
        if (v instanceof Long l) return "1:" + l;
        if (v instanceof Double d) return "2:" + Double.doubleToRawLongBits(d);
        if (v instanceof String s) return "3:" + s.length() + ":" + s;
        if (v instanceof byte[] b) return "4:" + HexFormat.of().formatHex(b);
        return "5:" + v;
    }

    private static String canonRecord(List<Object> values) {
        StringBuilder sb = new StringBuilder();
        for (Object v : values) {
            sb.append(canonValue(v)).append('\u0001');
        }
        return sb.toString();
    }

    private static int compareValue(Object a, Object b) {
        int ca = a == null ? 0 : (a instanceof Number ? 1 : (a instanceof String ? 2 : 3));
        int cb = b == null ? 0 : (b instanceof Number ? 1 : (b instanceof String ? 2 : 3));
        if (ca != cb) return Integer.compare(ca, cb);
        if (ca == 0) return 0;
        if (ca == 1) {
            if (a instanceof Double || b instanceof Double) {
                return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
            }
            return Long.compare(((Number) a).longValue(), ((Number) b).longValue());
        }
        if (ca == 2) {
            byte[] ba = ((String) a).getBytes(StandardCharsets.UTF_8);
            byte[] bb = ((String) b).getBytes(StandardCharsets.UTF_8);
            return compareBytesUnsigned(ba, bb);
        }
        return compareBytesUnsigned((byte[]) a, (byte[]) b);
    }

    private static int compareBytesUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int c = Integer.compare(a[i] & 0xFF, b[i] & 0xFF);
            if (c != 0) return c;
        }
        return Integer.compare(a.length, b.length);
    }

    private static int compareDecodedRecords(List<Object> a, List<Object> b) {
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int c = compareValue(a.get(i), b.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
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
            int sz = serialTypeSize(types.get(i));
            if (sz < 0) return null;
            sizes[i] = sz;
            body += sz;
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

    private static List<Object> decodeRecordStrict(byte[] payload) {
        List<Object> values = decodeRecord(payload);
        if (values == null) {
            return null;
        }
        // Recompute exact body length: header + serial sizes must fill the payload exactly.
        VarInt headerSize = readVarInt(payload, 0, payload.length);
        if (headerSize == null) return null;
        long headerEnd = headerSize.value();
        int offset = headerSize.next();
        long body = 0;
        while (offset < headerEnd) {
            VarInt t = readVarInt(payload, offset, (int) headerEnd);
            if (t == null) return null;
            int s = serialTypeSize((int) t.value());
            if (s < 0) return null;
            body += s;
            offset = t.next();
        }
        if (headerEnd + body != payload.length) {
            return null;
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

        SalvagedRow tryReadLeafCellPublic(int base, int ptr) {
            return tryReadLeafCell(base, ptr, new HashSet<>());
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
                String sqlUpper = entry.sql() == null ? "" : entry.sql().toUpperCase(java.util.Locale.ROOT);
                if (sqlUpper.contains("WITHOUT ROWID")) {
                    throw new IOException("Refusing to salvage unsupported storage: table " + entry.name()
                            + " is WITHOUT ROWID (index-btree table storage is not supported)");
                }
                long pagesBefore = walker.pagesSkipped;
                List<SalvagedRow> salvaged = new ArrayList<>();
                long[] rowsSkipped = {0};
                if (entry.rootPage() >= 1 && entry.rootPage() <= walker.pageCount) {
                    int root = (int) entry.rootPage();
                    int btreeHeaderOffset = (root == 1) ? 100 : 0;
                    long pageStart = (long) (root - 1) * pageSize;
                    if (pageStart + btreeHeaderOffset < data.length) {
                        int pageType = data[(int) pageStart + btreeHeaderOffset] & 0xFF;
                        if (pageType == 0x0A || pageType == 0x02) {
                            throw new IOException("Refusing to salvage unsupported storage: table " + entry.name()
                                    + " uses index-btree storage (page type " + pageType + ")");
                        }
                    }
                    walker.walkTable(root, salvaged, new HashSet<>(), rowsSkipped);
                }
                long skippedPages = walker.pagesSkipped - pagesBefore;
                long skipped = rowsSkipped[0];
                if (entry.name() == null || entry.name().isBlank()) {
                    warnings.add("skipped table with blank name (root " + entry.rootPage() + ")");
                    stats.add(new TableStat(entry.name(), 0, skipped + salvaged.size(), skippedPages));
                    continue;
                }
                // Schema sanitization: preserve the original SQL only when it
                // validates; otherwise regenerate a bare CREATE TABLE (no types,
                // constraints or STRICT), which accepts any salvaged value types.
                List<ColDef> origDefs = parseTableColumnDefs(entry.sql());
                boolean useOriginal = tableSqlValid(entry.sql(), entry.name());
                String rebuiltSql;
                List<ColDef> effectiveDefs;
                if (useOriginal) {
                    rebuiltSql = entry.sql();
                    effectiveDefs = origDefs;
                } else {
                    warnings.add("regenerated schema for table " + entry.name() + " (original SQL invalid)");
                    int arity = salvaged.stream().mapToInt(r -> r.columns().size()).max().orElse(0);
                    List<ColDef> bare = new ArrayList<>();
                    if (origDefs != null) {
                        for (ColDef d : origDefs) {
                            bare.add(new ColDef(d.name(), "BLOB"));
                        }
                    }
                    while (bare.size() < arity) {
                        bare.add(new ColDef("c" + bare.size(), "BLOB"));
                    }
                    if (bare.isEmpty()) {
                        bare.add(new ColDef("c0", "BLOB"));
                    }
                    StringBuilder sb = new StringBuilder("CREATE TABLE ");
                    sb.append(quoteIdent(entry.name())).append('(');
                    for (int i = 0; i < bare.size(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(quoteIdent(bare.get(i).name()));
                    }
                    sb.append(')');
                    rebuiltSql = sb.toString();
                    effectiveDefs = bare;
                }
                int newRoot;
                try {
                    newRoot = writer.createTableRoot();
                    // tbl_name must equal name for table entries; corrupted tbl_name
                    // makes sqlite3 reject the schema even when SQL is valid.
                    writer.insertRowWithId(1, entry.rowId(),
                            List.of("table", entry.name(), entry.name(), (long) newRoot, rebuiltSql));
                } catch (RuntimeException e) {
                    warnings.add("could not recreate table " + entry.name() + ": " + e.getMessage());
                    stats.add(new TableStat(entry.name(), 0, skipped + salvaged.size(), skippedPages));
                    continue;
                }
                tablesCreated++;
                tableRoots.put(entry.name(), newRoot);
                List<BTreeReader.Row> converted = new ArrayList<>();
                long recovered = 0;
                Map<String, Long> insertSkipReasons = new LinkedHashMap<>();
                for (SalvagedRow row : salvaged) {
                    List<Object> coerced = coerceRow(row.columns(), effectiveDefs);
                    try {
                        writer.insertRowWithId(newRoot, row.rowId(), coerced);
                        recovered++;
                        converted.add(new BTreeReader.Row(row.rowId(), coerced));
                    } catch (RuntimeException e) {
                        skipped++;
                        insertSkipReasons.merge(describeFailure(e), 1L, Long::sum);
                    }
                }
                for (Map.Entry<String, Long> r : insertSkipReasons.entrySet()) {
                    warnings.add("skipped " + r.getValue() + " row(s) for table " + entry.name() + ": " + r.getKey());
                }
                if (recovered + insertSkipReasons.values().stream().mapToLong(Long::longValue).sum()
                        != salvaged.size()) {
                    warnings.add("salvage invariant violated for table " + entry.name()
                            + ": recovered " + recovered + " + insert-skipped "
                            + insertSkipReasons.values().stream().mapToLong(Long::longValue).sum()
                            + " != decoded " + salvaged.size());
                }
                rowsByTable.put(entry.name(), converted);
                columnsByTable.put(entry.name(),
                        effectiveDefs == null ? null : effectiveDefs.stream().map(ColDef::name).toList());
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
                if (!indexSqlValid(entry.sql(), entry.name(), entry.tblName())) {
                    warnings.add("skipped index " + entry.name() + " (original SQL invalid)");
                    continue;
                }
                List<BTreeReader.Row> rows = rowsByTable.get(entry.tblName());
                List<String> indexCols = parseIndexColumns(entry.sql());
                List<String> tableCols = columnsByTable.get(entry.tblName());
                boolean colsOk = tableCols != null && indexCols != null && indexCols.stream()
                        .allMatch(ic -> tableCols.stream().anyMatch(tc -> tc.equalsIgnoreCase(ic)));
                if (rows == null || !colsOk) {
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

            // Schema-less salvage (SQLite .recover layout): orphan leaf-table pages
            // (not claimed by any named table walk) are scanned and decoded rows are
            // placed into a single lost_and_found(rootpgno, pgno, nfield, id, c0, ...)
            // table with auto-assigned rowids. `id` is the original rowid, so rows from
            // different tables that share rowids no longer collide. Helps when
            // sqlite_master is unreadable/partly readable.
            Map<Integer, Integer> parentByChild = buildInteriorParentMap(data, pageSize, walker.pageCount);
            record LostRow(Integer rootpgno, int pgno, SalvagedRow row) {}
            List<LostRow> lostRows = new ArrayList<>();
            long lostCellsUndecodable = 0;
            for (int p = 1; p <= walker.pageCount; p++) {
                if (walker.visited.contains(p)) continue;
                int base = (p - 1) * pageSize;
                int hdrOff = (p == 1) ? HEADER_SIZE : 0;
                if (base + hdrOff >= data.length) continue;
                int type = data[base + hdrOff] & 0xFF;
                if (type != 0x0D) continue; // only table-leaf pages
                int ncell = getUShort(data, base + hdrOff + 3);
                if (hdrOff + 8 + ncell * 2 > pageSize) continue;
                Integer rootpgno = rootPageByWalkingUp(p, parentByChild);
                for (int i = 0; i < ncell; i++) {
                    int ptr = getUShort(data, base + hdrOff + 8 + i * 2);
                    SalvagedRow row = walker.tryReadLeafCellPublic(base, ptr);
                    if (row == null) { lostCellsUndecodable++; continue; }
                    lostRows.add(new LostRow(rootpgno, p, row));
                }
            }
            if (!lostRows.isEmpty()) {
                long decoded = lostRows.size();
                int widest = lostRows.stream().mapToInt(r -> r.row().columns().size()).max().orElse(0);
                warnings.add("lost_and_found: recovered orphan rows from unclaimed table-leaf pages (column names/types unknown; may include rows from freed pages)");
                long recovered = 0;
                long insertSkipped = 0;
                Map<String, Long> lostSkipReasons = new LinkedHashMap<>();
                String tname = "lost_and_found";
                try {
                    int newRoot = writer.createTableRoot();
                    long schemaRowId = 1000L;
                    StringBuilder sb = new StringBuilder("CREATE TABLE " + quoteIdent(tname)
                            + "(rootpgno, pgno, nfield, id");
                    for (int c = 0; c < widest; c++) {
                        sb.append(", c").append(c);
                    }
                    sb.append(")");
                    writer.insertRowWithId(1, schemaRowId,
                            List.of("table", tname, tname, (long) newRoot, sb.toString()));
                    tablesCreated++;
                    for (LostRow lr : lostRows) {
                        List<Object> vals = new ArrayList<>();
                        vals.add(lr.rootpgno() == null ? null : (long) lr.rootpgno());
                        vals.add((long) lr.pgno());
                        vals.add((long) lr.row().columns().size());
                        vals.add(lr.row().rowId());
                        vals.addAll(lr.row().columns());
                        while (vals.size() < 4 + widest) {
                            vals.add(null);
                        }
                        try {
                            writer.insertRow(newRoot, vals);
                            recovered++;
                            totalRows++;
                        } catch (RuntimeException e) {
                            insertSkipped++;
                            lostSkipReasons.merge(describeFailure(e), 1L, Long::sum);
                        }
                    }
                } catch (RuntimeException e) {
                    long n = decoded - recovered - insertSkipped;
                    if (n > 0) {
                        insertSkipped += n;
                        lostSkipReasons.merge("create lost_and_found table failed: " + describeFailure(e), n, Long::sum);
                    }
                    warnings.add("could not create lost_and_found table: " + e.getMessage());
                }
                for (Map.Entry<String, Long> r : lostSkipReasons.entrySet()) {
                    warnings.add("skipped " + r.getValue() + " lost_and_found row(s): " + r.getKey());
                }
                if (recovered + insertSkipped != decoded) {
                    warnings.add("lost_and_found invariant violated: recovered " + recovered
                            + " + skipped " + insertSkipped + " != decoded " + decoded);
                }
                // rowsSkipped in the stat is insert failures only; undecodable cells
                // are reported separately so recovered+skipped(insert) == decoded.
                stats.add(new TableStat(tname, recovered, insertSkipped, 0));
                if (lostCellsUndecodable > 0) {
                    warnings.add("lost_and_found scan skipped " + lostCellsUndecodable
                            + " undecodable cell(s) (not counted as decoded rows)");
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

    private static String describeFailure(RuntimeException e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null || m.isBlank() ? "" : ": " + m);
    }

    /** Map child page -> interior parent page, from every readable table-interior page. */
    private static Map<Integer, Integer> buildInteriorParentMap(byte[] data, int pageSize, int pageCount) {
        Map<Integer, Integer> parent = new HashMap<>();
        for (int p = 1; p <= pageCount; p++) {
            int base = (p - 1) * pageSize;
            int hdrOff = (p == 1) ? HEADER_SIZE : 0;
            if (base + hdrOff + 12 > data.length) {
                continue;
            }
            int type = data[base + hdrOff] & 0xFF;
            if (type != 0x05) {
                continue;
            }
            int ncell = getUShort(data, base + hdrOff + 3);
            if (hdrOff + 12 + ncell * 2 > pageSize) {
                continue;
            }
            for (int i = 0; i < ncell; i++) {
                int ptr = getUShort(data, base + hdrOff + 12 + i * 2);
                if (ptr < hdrOff + 12 || base + ptr + 4 > data.length) {
                    continue;
                }
                int child = getInt(data, base + ptr);
                if (child >= 1 && child <= pageCount) {
                    parent.putIfAbsent(child, p);
                }
            }
            int rightmost = getInt(data, base + hdrOff + 8);
            if (rightmost >= 1 && rightmost <= pageCount) {
                parent.putIfAbsent(rightmost, p);
            }
        }
        return parent;
    }

    /** Root page for a leaf by walking up the interior parent chain; null if no readable parent or on a cycle. */
    private static Integer rootPageByWalkingUp(int pgno, Map<Integer, Integer> parentByChild) {
        if (!parentByChild.containsKey(pgno)) {
            return null;
        }
        Set<Integer> seen = new HashSet<>();
        int cur = pgno;
        while (parentByChild.containsKey(cur)) {
            int nxt = parentByChild.get(cur);
            if (!seen.add(nxt)) {
                return null;
            }
            cur = nxt;
        }
        return cur;
    }

    private static boolean isValidPageSize(int ps) {
        for (int c : CANDIDATE_PAGE_SIZES) {
            if (c == ps) return true;
        }
        return false;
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

    private static int matchingParenEnd(String sql, int openPos) {
        int depth = 0;
        for (int i = openPos; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '(') depth++;
            if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static boolean trailingAfterParenOk(String sql, int openPos) {
        int end = matchingParenEnd(sql, openPos);
        if (end < 0) return false;
        String rest = sql.substring(end + 1).trim();
        return rest.isEmpty() || rest.equals(";");
    }

    private static boolean isIdentToken(String tok) {
        if (tok.length() >= 2) {
            char f = tok.charAt(0);
            char l = tok.charAt(tok.length() - 1);
            if ((f == '"' && l == '"') || (f == '`' && l == '`') || (f == '[' && l == ']')) {
                return true;
            }
        }
        return tok.matches("[A-Za-z_][A-Za-z0-9_$]*");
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

    private record ColDef(String name, String affinity) {}

    private static String affinityOf(String declaredRestUpper) {
        if (declaredRestUpper.contains("INT")) return "INTEGER";
        if (declaredRestUpper.contains("CHAR") || declaredRestUpper.contains("CLOB")
                || declaredRestUpper.contains("TEXT")) return "TEXT";
        if (declaredRestUpper.contains("BLOB") || declaredRestUpper.isBlank()) return "BLOB";
        if (declaredRestUpper.contains("REAL") || declaredRestUpper.contains("FLOA")
                || declaredRestUpper.contains("DOUB")) return "REAL";
        return "NUMERIC";
    }

    private static List<ColDef> parseTableColumnDefs(String sql) {
        if (sql == null) return null;
        int open = sql.indexOf('(');
        if (open < 0) return null;
        String content = matchingParenContent(sql, open);
        if (content == null) return null;
        List<ColDef> cols = new ArrayList<>();
        for (String def : splitTopLevel(content)) {
            String trimmed = def.trim();
            if (trimmed.isEmpty()) continue;
            String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("CONSTRAINT") || upper.startsWith("PRIMARY")
                    || upper.startsWith("FOREIGN") || upper.startsWith("UNIQUE")
                    || upper.startsWith("CHECK") || upper.startsWith("KEY")) {
                continue;
            }
            String[] parts = trimmed.split("\s+", 2);
            if (!isIdentToken(parts[0])) return null;
            String rest = parts.length > 1 ? parts[1].toUpperCase(java.util.Locale.ROOT) : "";
            cols.add(new ColDef(stripQuotes(parts[0]), affinityOf(rest)));
        }
        return cols.isEmpty() ? null : cols;
    }

    private static boolean sqlLooksPlain(String sql) {
        if (sql == null) return false;
        String upper = sql.toUpperCase(java.util.Locale.ROOT);
        return !upper.contains("WITHOUT ROWID")
                && !upper.matches("(?s).*\\bSTRICT\\b.*")
                && !upper.matches("(?s).*\\bCHECK\\s*\\(.*")
                && !upper.contains("GENERATED")
                && !upper.contains("FOREIGN KEY")
                && !upper.contains("REFERENCES");
    }

    /** Reads one SQL identifier token at/after {@code pos}; returns {token, nextPos} or null. */
    private static String[] readSqlToken(String sql, int pos) {
        int i = pos;
        while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) i++;
        if (i >= sql.length()) return null;
        char ch = sql.charAt(i);
        if (ch == '"' || ch == '`' || ch == '\'' || ch == '[') {
            char close = ch == '[' ? ']' : ch;
            int end = sql.indexOf(close, i + 1);
            if (end < 0) return null;
            return new String[]{sql.substring(i + 1, end), String.valueOf(end + 1)};
        }
        int j = i;
        while (j < sql.length() && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) j++;
        if (j == i) return null;
        return new String[]{sql.substring(i, j), String.valueOf(j)};
    }

    private static int skipSqlKeywords(String sql, int pos, String... keywords) {
        int at = pos;
        for (String kw : keywords) {
            int save = at;
            while (at < sql.length() && Character.isWhitespace(sql.charAt(at))) at++;
            if (sql.regionMatches(true, at, kw, 0, kw.length())
                    && (at + kw.length() >= sql.length() || !Character.isLetterOrDigit(sql.charAt(at + kw.length())))) {
                at += kw.length();
            } else {
                at = save;
                break;
            }
        }
        return at;
    }

    private static boolean tableSqlValid(String sql, String entryName) {
        if (!sqlLooksPlain(sql)) return false;
        int at = skipSqlKeywords(sql, 0, "CREATE", "TABLE");
        if (at == 0) return false;
        at = skipSqlKeywords(sql, at, "IF", "NOT", "EXISTS");
        String[] tok = readSqlToken(sql, at);
        if (tok == null || !tok[0].equalsIgnoreCase(entryName)) return false;
        int nameEnd = Integer.parseInt(tok[1]);
        int j = nameEnd;
        while (j < sql.length() && Character.isWhitespace(sql.charAt(j))) j++;
        if (j >= sql.length() || sql.charAt(j) != '(') return false;
        if (!trailingAfterParenOk(sql, j)) return false;
        return parseTableColumnDefs(sql) != null;
    }

    private static boolean indexSqlValid(String sql, String entryName, String tblName) {
        if (!sqlLooksPlain(sql)) return false;
        int at = skipSqlKeywords(sql, 0, "CREATE");
        if (at == 0) return false;
        int afterUnique = skipSqlKeywords(sql, at, "UNIQUE");
        at = skipSqlKeywords(sql, afterUnique > at ? afterUnique : at, "INDEX");
        if (at == 0) return false;
        at = skipSqlKeywords(sql, at, "IF", "NOT", "EXISTS");
        String[] nameTok = readSqlToken(sql, at);
        if (nameTok == null || !nameTok[0].equalsIgnoreCase(entryName)) return false;
        at = skipSqlKeywords(sql, Integer.parseInt(nameTok[1]), "ON");
        String[] tblTok = readSqlToken(sql, at);
        if (tblTok == null || !tblTok[0].equalsIgnoreCase(tblName)) return false;
        int tblEnd = Integer.parseInt(tblTok[1]);
        int j = tblEnd;
        while (j < sql.length() && Character.isWhitespace(sql.charAt(j))) j++;
        if (j >= sql.length() || sql.charAt(j) != '(') return false;
        if (!trailingAfterParenOk(sql, j)) return false;
        return parseIndexColumns(sql) != null;
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static boolean isNumericText(String text) {
        String t = text.trim();
        if (t.isEmpty()) return false;
        return t.matches("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?")
                || t.matches("[+-]?0[xX][0-9a-fA-F]+");
    }

    /** Coerce salvaged values to the affinity of the rebuilt table's columns (identity for bare regenerated schemas). */
    private static List<Object> coerceRow(List<Object> columns, List<ColDef> defs) {
        if (defs == null) return columns;
        List<Object> out = new ArrayList<>(columns);
        for (int i = 0; i < Math.min(out.size(), defs.size()); i++) {
            Object v = out.get(i);
            String aff = defs.get(i).affinity();
            if (v == null || "BLOB".equals(aff)) {
                continue;
            }
            if ("TEXT".equals(aff)) {
                if (v instanceof Long || v instanceof Double) {
                    out.set(i, String.valueOf(v));
                }
            } else { // INTEGER / REAL / NUMERIC
                if (v instanceof String str && isNumericText(str)) {
                    String t = str.trim();
                    Object num;
                    try {
                        num = Long.parseLong(t);
                    } catch (NumberFormatException notLong) {
                        try {
                            num = Double.parseDouble(t);
                        } catch (NumberFormatException notDouble) {
                            continue;
                        }
                    }
                    if ("REAL".equals(aff) && num instanceof Number n) {
                        num = n.doubleValue();
                    }
                    out.set(i, num);
                } else if ("REAL".equals(aff) && v instanceof Long l) {
                    out.set(i, l.doubleValue());
                }
            }
        }
        return out;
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
            String[] parts = trimmed.split("\s+");
            if (parts.length > 2 || (parts.length == 2
                    && !"ASC".equalsIgnoreCase(parts[1]) && !"DESC".equalsIgnoreCase(parts[1]))) {
                return null;
            }
            if (!isIdentToken(parts[0])) {
                return null;
            }
            cols.add(stripQuotes(parts[0]));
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
