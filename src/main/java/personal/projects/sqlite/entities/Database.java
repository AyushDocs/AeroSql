package personal.projects.sqlite.entities;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import lombok.Getter;
import lombok.experimental.Accessors;
import personal.projects.sqlite.commands.Command;
import personal.projects.sqlite.commands.CommandContext;
import personal.projects.sqlite.commands.CommandRegistry;
import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.commands.TableSchema;
import personal.projects.sqlite.exceptions.CommandNotFound;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.utils.DatabaseHeaderParser;
public class Database implements AutoCloseable {

    private static final int FILE_CHANGE_COUNTER_OFFSET = 24;
    private static final int PAGE_COUNT_OFFSET = 28;
    private static final int FIRST_FREELIST_TRUNK_OFFSET = 32;
    private static final int FREELIST_COUNT_OFFSET = 36;
    private static final int SCHEMA_COOKIE_OFFSET = 40;
    private static final int SCHEMA_FORMAT_OFFSET = 44;
    private static final int TEXT_ENCODING_OFFSET = 56;
    private static final int VERSION_VALID_FOR_OFFSET = 92;
    private static final int HEADROOM_PAGES = 256;

    @Getter
    @Accessors(fluent = true)
    private MappedByteBuffer memoryMap;
    @Getter
    @Accessors(fluent = true)
    private final int pageSize;
    @Getter
    @Accessors(fluent = true)
    private int pageCount;
    private Map<String, HeaderValue> header;
    @Getter
    @Accessors(fluent = true)
    private final FileChannel channel;
    @Getter
    @Accessors(fluent = true)
    private final Set<Integer> freePages = ConcurrentHashMap.newKeySet();

    /**
     * Schema cache, keyed by lower-case table name.  Populated lazily by
     * {@link #resolveSchema(BTreeReader, String)} and invalidated when DDL changes
     * the schema, so bulk INSERT / SELECT no longer re-reads sqlite_master every call.
     */
    private final Map<String, TableSchema> schemaCache = new ConcurrentHashMap<>();

    @Getter
    @Accessors(fluent = true)
    private final String path;

    private Database(MappedByteBuffer memoryMap, int pageSize, int pageCount, FileChannel channel, String path) {
        this.memoryMap = memoryMap;
        this.pageSize = pageSize;
        this.pageCount = pageCount;
        this.channel = channel;
        this.path = path;
    }

    public Map<String, HeaderValue> header() {
        if (header == null) {
            byte[] headerBytes = new byte[100];
            memoryMap.get(0, headerBytes);
            header = DatabaseHeaderParser.parse(headerBytes);
        }
        return header;
    }

    /**
     * Resolve a table's schema, caching the result so repeated access (e.g. one INSERT
     * per row in a bulk load) does not re-read sqlite_master every time.
     * <p>
     * The cache is invalidated by {@link #invalidateSchema(String)} and
     * {@link #invalidateAllSchemas()}, which callers must invoke after DDL.
     */
    public TableSchema resolveSchema(BTreeReader reader, String tableName) {
        return schemaCache.computeIfAbsent(tableName.toLowerCase(Locale.ROOT),
                tn -> TableSchema.resolve(reader, tn));
    }

    /** Drop the cached schema for a single table (call after DDL on that table). */
    public void invalidateSchema(String tableName) {
        schemaCache.remove(tableName.toLowerCase(Locale.ROOT));
    }

    /** Drop all cached schemas (call after any DDL when the affected table is not known). */
    public void invalidateAllSchemas() {
        schemaCache.clear();
    }

    public static Database open(String path) throws IOException {
        FileChannel channel = FileChannel.open(Path.of(path),
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE);

        long size = channel.size();
        int pageSize = 4096;
        if (size > 0) {
            byte[] head = new byte[100];
            if (size < 100) {
                channel.close();
                throw malformed(path, "file is shorter than a SQLite header");
            }
            channel.read(java.nio.ByteBuffer.wrap(head), 0);
            if (!DatabaseHeaderParser.hasMagic(head)) {
                channel.close();
                throw malformed(path, "missing SQLite header magic");
            }
            pageSize = DatabaseHeaderParser.readPageSize(head);
            if (pageSize < 0) {
                channel.close();
                throw malformed(path, "invalid page size");
            }
        }
        long mappedSize = size + HEADROOM_PAGES * pageSize;
        MappedByteBuffer memoryMap = channel.map(FileChannel.MapMode.READ_WRITE, 0, mappedSize);
        memoryMap.order(ByteOrder.BIG_ENDIAN);

        if (size == 0) {
            initFreshHeader(memoryMap, pageSize);
        }

        Database db = new Database(memoryMap, pageSize, 0, channel, path);
        // Page count must be known before loading the freelist; read it from the header bytes.
        {
            byte[] hb = new byte[100];
            memoryMap.get(0, hb);
            db.pageCount = (int) ((HeaderValue.NumericValue) DatabaseHeaderParser.parse(hb).get("pageCount")).value();
        }
        db.loadFreelistFromDisk();

        byte[] headerBytes = new byte[100];
        memoryMap.get(0, headerBytes);
        Map<String, HeaderValue> tempHeader = DatabaseHeaderParser.parse(headerBytes);
        db.pageCount = (int) ((HeaderValue.NumericValue) tempHeader.get("pageCount")).value();
        db.header = tempHeader;

        return db;
    }

    private static IOException malformed(String path, String detail) {
        return new IOException("Malformed database " + path + ": " + detail
                + ". Recover with: aerosql --recover " + path + " <output>");
    }

    private static void initFreshHeader(MappedByteBuffer memoryMap, int pageSize) {
        int ps = (pageSize == 65536) ? 1 : pageSize;
        byte[] header = new byte[100];
        byte[] magic = "SQLite format 3\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 0, 16);
        header[16] = (byte) (ps >> 8);
        header[17] = (byte) (ps & 0xFF);
        header[18] = 1;
        header[19] = 1;
        header[20] = 0;
        header[21] = 64;
        header[22] = 32;
        header[23] = 32;
        header[24] = 0; header[25] = 0; header[26] = 0; header[27] = 1;
        header[28] = 0; header[29] = 0; header[30] = 0; header[31] = 1;
        header[32] = 0; header[33] = 0; header[34] = 0; header[35] = 0;
        header[36] = 0; header[37] = 0; header[38] = 0; header[39] = 0;
        header[40] = 0; header[41] = 0; header[42] = 0; header[43] = 1;
        header[44] = 0; header[45] = 0; header[46] = 0; header[47] = 4;
        header[48] = 0; header[49] = 0; header[50] = 0; header[51] = 0;
        header[52] = 0; header[53] = 0; header[54] = 0; header[55] = 0;
        header[56] = 0; header[57] = 0; header[58] = 0; header[59] = 1;
        header[60] = 0; header[61] = 0; header[62] = 0; header[63] = 0;
        header[64] = 0; header[65] = 0; header[66] = 0; header[67] = 0;
        header[68] = 0; header[69] = 0; header[70] = 0; header[71] = 0;
        header[92] = 0; header[93] = 0; header[94] = 0; header[95] = 1;
        int ver = 3045001;
        header[96] = (byte) (ver >>> 24);
        header[97] = (byte) (ver >>> 16);
        header[98] = (byte) (ver >>> 8);
        header[99] = (byte) ver;
        memoryMap.put(0, header);

        long p1 = 100;
        memoryMap.put((int) p1, (byte) 0x0D);
        memoryMap.putShort((int) p1 + 3, (short) 0);
        memoryMap.putShort((int) p1 + 5, (short) pageSize);
    }

    public CommandResult execute(Command command, List<String> parameters) {
        return executeGuarded(() -> {
            BTreeReader reader = new BTreeReader(memoryMap, pageSize);
            BTreeWriter writer = new BTreeWriter(this);
            return command.execute(new CommandContext(this, reader, writer, parameters, new java.util.HashMap<>()));
        });
    }

    public CommandResult execute(Statement statement) {
        return executeGuarded(() -> {
            Command command = CommandRegistry.getInstance().get(statement.commandName())
                    .orElseThrow(() -> new CommandNotFound("Unknown command: " + statement.commandName()));
            BTreeReader reader = new BTreeReader(memoryMap, pageSize);
            BTreeWriter writer = new BTreeWriter(this);
            return command.execute(new CommandContext(this, reader, writer, List.of(), new java.util.HashMap<>()), statement);
        });
    }

    /**
     * Central error boundary for command execution:
     * <ul>
     *   <li>{@link personal.projects.sqlite.exceptions.TableNotFoundException} is a user
     *       error and becomes a normal failed {@link CommandResult} (with a
     *       "--recover" hint when the schema itself appears damaged);</li>
     *   <li>{@link personal.projects.sqlite.exceptions.DatabaseCorruptionException}
     *       passes through unchanged;</li>
     *   <li>any other unchecked exception is converted to a
     *       {@link personal.projects.sqlite.exceptions.DatabaseCorruptionException}
     *       marked {@code wasConverted()} — central page-access checks should make
     *       this unreachable, and the fuzz suite asserts it never fires there.</li>
     * </ul>
     */
    private CommandResult executeGuarded(java.util.function.Supplier<CommandResult> body) {
        try {
            return body.get();
        } catch (personal.projects.sqlite.exceptions.DatabaseCorruptionException e) {
            throw e;
        } catch (personal.projects.sqlite.exceptions.TableNotFoundException e) {
            String msg = e.getMessage();
            if (e.schemaDamaged()) {
                msg += " (database may be damaged, try --recover)";
            }
            return CommandResult.failure(msg);
        } catch (CommandNotFound e) {
            throw e;
        } catch (personal.projects.sqlite.parser.SqlParseException e) {
            throw e; // user syntax error, not corruption
        } catch (personal.projects.sqlite.exceptions.UnsupportedFeatureException e) {
            return CommandResult.failure("Unsupported feature: " + e.getMessage());
        } catch (RuntimeException | StackOverflowError e) {
            throw new personal.projects.sqlite.exceptions.DatabaseCorruptionException(-1,
                    "damaged database: " + e.getMessage(), true, e);
        }
    }

    public synchronized int allocatePage() {
        if (!freePages.isEmpty()) {
            java.util.Iterator<Integer> it = freePages.iterator();
            int page = it.next();
            it.remove();
            // Write the freelist header through *before* returning the page, so the
            // on-disk header never lists this page as free once the caller writes
            // live data into it. Trunk pages are rewritten first, header fields last.
            persistFreelist();
            memoryMap.put((int) ((long) page * pageSize - 1), (byte) 0);
            return page;
        }
        long needed = (long) (pageCount + 1) * pageSize;
        if (needed > memoryMap.capacity()) {
            growMapping(needed);
        }
        pageCount += 1;
        long desiredByte = (long) pageCount * pageSize - 1;
        memoryMap.put((int) desiredByte, (byte) 0);
        memoryMap.putInt(PAGE_COUNT_OFFSET, pageCount);
        return pageCount;
    }

    private void growMapping(long minBytes) {
        long newMappedSize = Math.max(minBytes,
                (long) memoryMap.capacity() + (long) HEADROOM_PAGES * pageSize);
        if (newMappedSize > Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "Database would exceed the 2 GiB ByteBuffer mapping limit (" + newMappedSize + " bytes).");
        }
        memoryMap.force();
        try {
            MappedByteBuffer newMap = channel.map(FileChannel.MapMode.READ_WRITE, 0, newMappedSize);
            newMap.order(ByteOrder.BIG_ENDIAN);
            memoryMap = newMap;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to re-map the database file to " + newMappedSize + " bytes", e);
        }
    }

    public void bumpChangeCounter() {
        int c = memoryMap.getInt(FILE_CHANGE_COUNTER_OFFSET) + 1;
        memoryMap.putInt(FILE_CHANGE_COUNTER_OFFSET, c);
        memoryMap.putInt(VERSION_VALID_FOR_OFFSET, c);
    }

    /**
     * Return a page to the freelist and write the freelist header through to disk.
     * Callers must only free a page after unlinking every live reference to it;
     * the persisted trunk structure is written before the header fields that point to it.
     */
    public synchronized void freePage(int pageNo) {
        if (pageNo > 1 && pageNo <= pageCount) {
            freePages.add(pageNo);
            persistFreelist();
        }
    }

    private int usableSize() {
        return pageSize - (memoryMap.get(20) & 0xFF);
    }

    /** Auto-vacuum/incremental-vacuum files (header largest-root field set) are read-rejected elsewhere; never rewrite their freelist. */
    private boolean isAutoVacuum() {
        return memoryMap.getInt(52) != 0 || memoryMap.getInt(64) != 0;
    }

    private void loadFreelistFromDisk() {
        if (isAutoVacuum()) {
            return;
        }
        int trunk = memoryMap.getInt(FIRST_FREELIST_TRUNK_OFFSET);
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        int guard = 0;
        while (trunk != 0 && guard++ <= Math.max(pageCount, 1)) {
            if (trunk < 2 || trunk > pageCount || !seen.add(trunk)) {
                break;
            }
            freePages.add(trunk);
            long base = (long) (trunk - 1) * pageSize;
            int next = memoryMap.getInt((int) base);
            int leafCount = memoryMap.getInt((int) base + 4);
            int maxLeaves = Math.max(0, usableSize() / 4 - 2);
            if (leafCount < 0 || leafCount > maxLeaves) {
                break;
            }
            for (int i = 0; i < leafCount; i++) {
                int leaf = memoryMap.getInt((int) base + 8 + i * 4);
                if (leaf >= 2 && leaf <= pageCount && seen.add(leaf)) {
                    freePages.add(leaf);
                }
            }
            trunk = next;
        }
        // Leave the on-disk header fields as loaded: they already describe this set.
        // Every later allocation/release rewrites them via persistFreelist() (write-through),
        // so the file on disk never waits for close() to learn about freelist changes.
    }

    private synchronized void persistFreelist() {
        if (isAutoVacuum()) {
            return; // leave auto-vacuum files byte-identical on open/close
        }
        if (freePages.isEmpty()) {
            memoryMap.putInt(FIRST_FREELIST_TRUNK_OFFSET, 0);
            memoryMap.putInt(FREELIST_COUNT_OFFSET, 0);
            syncHeaderCounters();
            return;
        }
        java.util.List<Integer> free = new java.util.ArrayList<>(freePages);
        java.util.Collections.sort(free);
        int leavesPerTrunk = Math.max(0, usableSize() / 4 - 2);
        int firstTrunk = -1;
        int i = 0;
        while (i < free.size()) {
            int trunk = free.get(i++);
            if (firstTrunk < 0) {
                firstTrunk = trunk;
            }
            int leafCount = Math.min(leavesPerTrunk, free.size() - i);
            int nextTrunk = (i + leafCount < free.size()) ? free.get(i + leafCount) : 0;
            long base = (long) (trunk - 1) * pageSize;
            for (int b = 0; b < pageSize; b++) {
                memoryMap.put((int) (base + b), (byte) 0);
            }
            memoryMap.putInt((int) base, nextTrunk);
            memoryMap.putInt((int) base + 4, leafCount);
            for (int k = 0; k < leafCount; k++) {
                memoryMap.putInt((int) base + 8 + k * 4, free.get(i + k));
            }
            i += leafCount;
        }
        memoryMap.putInt(FIRST_FREELIST_TRUNK_OFFSET, firstTrunk);
        memoryMap.putInt(FREELIST_COUNT_OFFSET, free.size());
        syncHeaderCounters();
    }

    private void syncHeaderCounters() {
        memoryMap.putInt(PAGE_COUNT_OFFSET, pageCount);
        memoryMap.putInt(VERSION_VALID_FOR_OFFSET, memoryMap.getInt(FILE_CHANGE_COUNTER_OFFSET));
    }

    @Override
    public void close() throws IOException {
        persistFreelist();
        memoryMap.force();
        channel.truncate((long) pageCount * pageSize);
        channel.close();
    }

    public sealed interface HeaderValue permits HeaderValue.NumericValue, HeaderValue.StringValue {
        record NumericValue(long value) implements HeaderValue {}
        record StringValue(String value) implements HeaderValue {}
    }
}