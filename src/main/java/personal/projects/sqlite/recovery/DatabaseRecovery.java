package personal.projects.sqlite.recovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import lombok.experimental.UtilityClass;
import personal.projects.sqlite.entities.BTreeReader;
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

    public record RecoveryReport(int pageSize, int pageCount, boolean headerRepaired,
                                 boolean schemaRebuilt, boolean schemaInitialized,
                                 int tables, int indexes, long rows, List<String> warnings) {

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

        return new RecoveryReport(pageSize, pageCount, headerRepaired, schemaRebuilt,
                schemaInitialized, inspection.tables(), inspection.indexes(),
                inspection.rows(), List.copyOf(inspection.warnings()));
    }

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
