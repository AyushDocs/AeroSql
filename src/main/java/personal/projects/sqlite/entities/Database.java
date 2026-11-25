package personal.projects.sqlite.entities;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import personal.projects.sqlite.commands.Command;
import personal.projects.sqlite.commands.CommandContext;
import personal.projects.sqlite.commands.CommandRegistry;
import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.exceptions.CommandNotFound;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.utils.DatabaseHeaderParser;
/**
 * Represents the SQLite database session.
 */
public class Database implements AutoCloseable {

    private static final int FILE_CHANGE_COUNTER_OFFSET = 24;
    private static final int PAGE_COUNT_OFFSET = 28;
    private static final int FIRST_FREELIST_TRUNK_OFFSET = 32;
    private static final int SCHEMA_COOKIE_OFFSET = 40;
    private static final int SCHEMA_FORMAT_OFFSET = 44;
    private static final int TEXT_ENCODING_OFFSET = 56;
    private static final int VERSION_VALID_FOR_OFFSET = 92;
    private static final int HEADROOM_PAGES = 256;

    public MappedByteBuffer memoryMap;
    public final int pageSize;
    public int pageCount;
    private Map<String, HeaderValue> header;
    private final FileChannel channel;
    private final Set<Integer> freePages = ConcurrentHashMap.newKeySet();

    private Database(MappedByteBuffer memoryMap, int pageSize, int pageCount, FileChannel channel) {
        this.memoryMap = memoryMap;
        this.pageSize = pageSize;
        this.pageCount = pageCount;
        this.channel = channel;
    }

    /**
     * Pages freed by {@code DROP TABLE}/{@code DROP INDEX} that have not been reused
     * yet. {@link BTreeWriter#freeTree(int)} adds pages here;
     * {@link #allocatePage()} prefers these before growing the file. Pages are not
     * persisted anywhere (see freePages() for the limitation).
     */
    public Set<Integer> freePages() {
        return freePages;
    }

    public FileChannel channel() {
        return channel;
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
     * Factory method to open a database. Uses READ_WRITE mode to support insertions.
     * Maps extra headroom pages so the file can grow without re-mapping on every insert.
     */
    public static Database open(String path) throws IOException {
        FileChannel channel = FileChannel.open(Path.of(path), 
                StandardOpenOption.READ, 
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE);
        
        long size = channel.size();
        int pageSize = 4096;
        if (size >= 100) {
            byte[] head = new byte[100];
            var headBuf = java.nio.ByteBuffer.wrap(head);
            channel.read(headBuf, 0);
            pageSize = ((head[16] & 0xFF) << 8 | (head[17] & 0xFF)) & 0xFFFF;
            if (pageSize == 1) pageSize = 65536;
        }
        long mappedSize = size + HEADROOM_PAGES * pageSize;
        MappedByteBuffer memoryMap = channel.map(FileChannel.MapMode.READ_WRITE, 0, mappedSize);
        memoryMap.order(ByteOrder.BIG_ENDIAN);

        if (size == 0) {
            initFreshHeader(memoryMap, pageSize);
        }

        // Lazy header parsing — don't parse until header() is called
        Database db = new Database(memoryMap, pageSize, 0, channel);
        
        // We need pageCount from the header, so parse it eagerly but keep header map lazy
        byte[] headerBytes = new byte[100];
        memoryMap.get(0, headerBytes);
        Map<String, HeaderValue> tempHeader = DatabaseHeaderParser.parse(headerBytes);
        db.pageCount = (int) ((HeaderValue.NumericValue) tempHeader.get("pageCount")).value();
        db.header = tempHeader;

        return db;
    }

    private static void initFreshHeader(MappedByteBuffer memoryMap, int pageSize) {
        int ps = (pageSize == 65536) ? 1 : pageSize;
        byte[] header = new byte[100];
        byte[] magic = "SQLite format 3\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 0, 16);
        header[16] = (byte) (ps >> 8);
        header[17] = (byte) (ps & 0xFF);
        header[18] = 1; // write version
        header[19] = 1; // read version
        header[20] = 0; // reserved space
        header[21] = 64; // max embedded payload fraction
        header[22] = 32; // min embedded payload fraction
        header[23] = 32; // leaf payload fraction
        // file change counter = 1 (a committed change happened at creation)
        header[24] = 0; header[25] = 0; header[26] = 0; header[27] = 1;
        // page count = 1 (page 1 always exists as sqlite_master root)
        header[28] = 0; header[29] = 0; header[30] = 0; header[31] = 1;
        // first freelist trunk page = 0 (none), total freelist pages = 0
        header[32] = 0; header[33] = 0; header[34] = 0; header[35] = 0;
        header[36] = 0; header[37] = 0; header[38] = 0; header[39] = 0;
        // schema cookie = 1, schema format = 4 (matches sqlite3's default)
        header[40] = 0; header[41] = 0; header[42] = 0; header[43] = 1;
        header[44] = 0; header[45] = 0; header[46] = 0; header[47] = 4;
        // default page cache size = 0, largest root btree page = 0 (sqlite treats 0 as "unknown")
        header[48] = 0; header[49] = 0; header[50] = 0; header[51] = 0;
        header[52] = 0; header[53] = 0; header[54] = 0; header[55] = 0;
        // text encoding = 1 (UTF-8)
        header[56] = 0; header[57] = 0; header[58] = 0; header[59] = 1;
        // user version = 0, incremental vacuum = 0, application id = 0
        header[60] = 0; header[61] = 0; header[62] = 0; header[63] = 0;
        header[64] = 0; header[65] = 0; header[66] = 0; header[67] = 0;
        header[68] = 0; header[69] = 0; header[70] = 0; header[71] = 0;
        // reserved bytes 72..91 stay zero
        // version-valid-for = 1, SQLite version number (e.g. 3.45.1 = 3045001)
        header[92] = 0; header[93] = 0; header[94] = 0; header[95] = 1;
        int ver = 3045001;
        header[96] = (byte) (ver >>> 24);
        header[97] = (byte) (ver >>> 16);
        header[98] = (byte) (ver >>> 8);
        header[99] = (byte) ver;
        memoryMap.put(0, header);

        // Initialize page 1 as an empty table leaf (sqlite_master btree root)
        // B-tree header starts at offset 100 on page 1
        long p1 = 100;
        memoryMap.put((int) p1, (byte) 0x0D); // LEAF_TABLE
        memoryMap.putShort((int) p1 + 3, (short) 0); // num cells
        memoryMap.putShort((int) p1 + 5, (short) pageSize); // content offset
    }

    public CommandResult execute(Command command, List<String> parameters) {
        BTreeReader reader = new BTreeReader(memoryMap, pageSize);
        BTreeWriter writer = new BTreeWriter(this);
        return command.execute(new CommandContext(this, reader, writer, parameters, new java.util.HashMap<>()));
    }

    /**
     * Executes a {@link Statement} parsed by {@link personal.projects.sqlite.parser.SqlParser}
     * by looking up the command registered for the statement's command name.
     */
    public CommandResult execute(Statement statement) {
        Command command = CommandRegistry.getInstance().get(statement.commandName())
                .orElseThrow(() -> new CommandNotFound("Unknown command: " + statement.commandName()));
        BTreeReader reader = new BTreeReader(memoryMap, pageSize);
        BTreeWriter writer = new BTreeWriter(this);
        return command.execute(new CommandContext(this, reader, writer, List.of(), new java.util.HashMap<>()), statement);
    }

    /**
     * Allocates a new page number beyond the current page count and returns it.
     *
     * <p>Page numbers may temporarily exceed the file's logical end: the mapping
     * includes {@code HEADROOM_PAGES} of room so inserts can make progress without
     * re-mapping on every page. When the headroom is exhausted the mapping is grown
     * by another chunk — the old mapping is flushed to the file and replaced by a
     * fresh one covering the whole file (see {@link #growMapping(long)}). Writers
     * resolve the buffer through {@link #memoryMap} on every access, so they pick up
     * the new mapping even mid-operation; a {@link BTreeReader} captured *before* a
     * growth still views the old mapping, so commands should read a statement's rows
     * before performing writes that may allocate pages.</p>
     */
    public synchronized int allocatePage() {
        if (!freePages.isEmpty()) {
            // Reuse a freed page instead of growing the file (see freePages()).
            java.util.Iterator<Integer> it = freePages.iterator();
            int page = it.next();
            it.remove();
            memoryMap.put((int) ((long) page * pageSize - 1), (byte) 0);   // tidy the page's first byte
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

    /**
     * Re-maps the database file with another {@code HEADROOM_PAGES} chunk of room so
     * {@link #allocatePage()} can keep handing out page numbers.
     *
     * <p>The old mapping is {@link MappedByteBuffer#force() forced} first so every byte
     * written through it is in the file, then a new mapping covering {@code [0, newSize)}
     * replaces {@link #memoryMap}. The new mapping observes all previously written data
     * because both mappings are views of the same file, and pages beyond the old mapping
     * start zero-filled like a freshly extended file.</p>
     *
     * @param minBytes the smallest mapping that can satisfy the pending allocation
     */
    private void growMapping(long minBytes) {
        long newMappedSize = Math.max(minBytes,
                (long) memoryMap.capacity() + (long) HEADROOM_PAGES * pageSize);
        if (newMappedSize > Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "Database would exceed the 2 GiB ByteBuffer mapping limit (" + newMappedSize + " bytes).");
        }
        memoryMap.force();   // make everything written through the old mapping durable + visible
        try {
            MappedByteBuffer newMap = channel.map(FileChannel.MapMode.READ_WRITE, 0, newMappedSize);
            newMap.order(ByteOrder.BIG_ENDIAN);
            memoryMap = newMap;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to re-map the database file to " + newMappedSize + " bytes", e);
        }
    }

    /** Increments the file change counter, as SQLite does after a committed change. */
    public void bumpChangeCounter() {
        int c = memoryMap.getInt(FILE_CHANGE_COUNTER_OFFSET);
        memoryMap.putInt(FILE_CHANGE_COUNTER_OFFSET, c + 1);
    }

    @Override
    public void close() throws IOException {
        // Flush mapped writes, then trim the file back to the actual used pages.
        memoryMap.force();
        channel.truncate((long) pageCount * pageSize);
        channel.close();
    }

    /**
     * Sealed interface for database header values (metadata).
     */
    public sealed interface HeaderValue permits HeaderValue.NumericValue, HeaderValue.StringValue {
        record NumericValue(long value) implements HeaderValue {}
        record StringValue(String value) implements HeaderValue {}
    }
}