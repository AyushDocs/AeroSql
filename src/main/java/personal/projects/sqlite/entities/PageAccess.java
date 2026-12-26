package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.exceptions.DatabaseCorruptionException;
import personal.projects.sqlite.utils.SegmentReader;

/** Low-level page addressing shared by the table and index B-tree writers. */
final class PageAccess {

    private final Database database;
    private final int pageSize;

    PageAccess(Database database) {
        this.database = database;
        this.pageSize = database.pageSize();
    }

    ByteBuffer buf() {
        return database.memoryMap();
    }

    int pageSize() {
        return pageSize;
    }

    int checkedPageBase(int pageNo) {
        long start = pageStart(pageNo);
        if (pageNo < 1 || start < 0 || start + pageSize > buf().capacity()) {
            throw new DatabaseCorruptionException(pageNo, "page number out of range");
        }
        return (int) start;
    }

    PageType pageType(int pageNo) {
        return PageType.fromByte(buf().get(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo)));
    }

    int numCells(int pageNo) {
        return buf().getShort(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo) + 3) & 0xFFFF;
    }

    int contentStart(int pageNo) {
        int cs = buf().getShort(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo) + 5) & 0xFFFF;
        return cs == 0 ? 65536 : cs;
    }

    int rightMostChild(int pageNo) {
        return buf().getInt(checkedPageBase(pageNo) + btreeHeaderOffset(pageNo) + 8);
    }

    int btreeHeaderOffset(int pageNo) {
        return pageNo == 1 ? 100 : 0;
    }

    int headerLen(PageType pageType) {
        return (pageType == PageType.INTERIOR_TABLE || pageType == PageType.INTERIOR_INDEX) ? 12 : 8;
    }

    long pageStart(int pageNo) {
        return (long) (pageNo - 1) * pageSize;
    }

    ByteBuffer pageSlice(int pageNo) {
        long start = pageStart(pageNo);
        if (pageNo < 1 || start < 0 || start + pageSize > buf().capacity()) {
            throw new DatabaseCorruptionException(pageNo, "page number out of range");
        }
        return buf().duplicate().order(java.nio.ByteOrder.BIG_ENDIAN)
                .position((int) start).limit((int) (start + pageSize)).slice();
    }

    List<Integer> cellPointers(int pageNo, int headerLen) {
        List<Integer> pointers = new ArrayList<>();
        int base = (int) pageStart(pageNo) + btreeHeaderOffset(pageNo) + headerLen;
        int n = numCells(pageNo);
        for (int i = 0; i < n; i++) {
            pointers.add(buf().getShort(base + i * 2) & 0xFFFF);
        }
        return pointers;
    }

    void zeroPageContent(int pageNo) {
        long start = pageStart(pageNo) + btreeHeaderOffset(pageNo);
        for (long i = start; i < pageStart(pageNo) + pageSize; i++) {
            buf().put((int) i, (byte) 0);
        }
    }

    // ---- overflow payload support (shared by table and index writers) ----

    /** Maximum record payload this writer accepts (64 MiB). Larger payloads are rejected before any mutation. */
    static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;

    record PayloadRead(byte[] payload, int firstOverflowPage) {}

    int usableSize() {
        return pageSize - (buf().get(20) & 0xFF);
    }

    int maxLocalPayload(boolean index) {
        int u = usableSize();
        return index ? (((u - 12) * 64 / 255) - 23) : (u - 35);
    }

    int minLocalPayload() {
        int u = usableSize();
        return ((u - 12) * 32 / 255) - 23;
    }

    int localPayloadSize(long payloadSize, boolean index) {
        int x = maxLocalPayload(index);
        if (payloadSize <= x) {
            return (int) payloadSize;
        }
        int m = minLocalPayload();
        int u = usableSize();
        int k = m + (int) ((payloadSize - m) % (u - 4));
        return (k <= x) ? k : m;
    }

    void checkPayloadLimit(byte[] payload) {
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                    "Record payload is too large (" + payload.length + " bytes > supported maximum of "
                            + MAX_PAYLOAD_BYTES + " bytes)");
        }
    }

    /** Read a full payload (reassembling any overflow chain) from a cursor positioned at the payload. */
    PayloadRead readPayload(SegmentReader reader, long payloadSize, boolean index, int pageNo, String context) {
        if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_BYTES) {
            throw new DatabaseCorruptionException(pageNo,
                    context + ": invalid payload size " + payloadSize);
        }
        int local = localPayloadSize(payloadSize, index);
        if (local == payloadSize) {
            // Fast path: payload fits entirely on this page, no overflow chain.
            // Avoid the intermediate byte[] allocation and System.arraycopy.
            return new PayloadRead(reader.readNBytes((int) payloadSize), 0);
        }
        byte[] out = new byte[(int) payloadSize];
        byte[] localBytes = reader.readNBytes(local);
        System.arraycopy(localBytes, 0, out, 0, local);
        int firstOverflow = reader.readInt();
        int copied = local;
        int remaining = (int) payloadSize - copied;
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        int current = firstOverflow;
        while (remaining > 0) {
            if (current <= 0 || current > database.pageCount()) {
                throw new DatabaseCorruptionException(pageNo,
                        context + ": invalid overflow page number " + current);
            }
            if (!seen.add(current)) {
                throw new DatabaseCorruptionException(current,
                        context + ": overflow page cycle on page " + pageNo);
            }
            ByteBuffer overflow = pageSlice(current);
            int next = overflow.getInt(0);
            int canTake = Math.min(remaining, usableSize() - 4);
            overflow.position(4);
            overflow.get(out, copied, canTake);
            copied += canTake;
            remaining -= canTake;
            current = next;
        }
        if (current != 0) {
            throw new DatabaseCorruptionException(pageNo,
                    context + ": overflow chain longer than payload size (next overflow page " + current + ")");
        }
        return new PayloadRead(out, firstOverflow);
    }

    /** Write the overflow portion of {@code payload} (after {@code local} bytes) into a new chain. Returns first page or 0. */
    int writeOverflowChain(byte[] payload, int local) {
        if (payload.length <= local) {
            return 0;
        }
        int first = 0;
        int prev = 0;
        int offset = local;
        while (offset < payload.length) {
            int page = database.allocatePage();
            long start = pageStart(page);
            for (int b = 0; b < pageSize; b++) {
                buf().put((int) (start + b), (byte) 0);
            }
            if (first == 0) {
                first = page;
            } else {
                buf().putInt((int) pageStart(prev), page);
            }
            int take = Math.min(payload.length - offset, usableSize() - 4);
            buf().putInt((int) start, 0);
            buf().put((int) (start + 4), payload, offset, take);
            prev = page;
            offset += take;
        }
        return first;
    }

    /** Follow a chain and return its pages to the freelist. */
    void freeOverflowChain(int firstOverflow) {
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        int current = firstOverflow;
        while (current != 0) {
            if (current < 2 || current > database.pageCount() || !seen.add(current)) {
                throw new DatabaseCorruptionException(current, "invalid overflow chain");
            }
            int next = buf().getInt((int) pageStart(current));
            database.freePage(current);
            current = next;
        }
    }

    /** First-overflow page numbers of every overflowing cell in the b-tree rooted at {@code rootPage}. */
    java.util.List<Integer> collectOverflowHeads(int rootPage) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        collectOverflowHeads(rootPage, out, new java.util.HashSet<>());
        return out;
    }

    private void collectOverflowHeads(int pageNo, java.util.List<Integer> out, java.util.Set<Integer> seenPages) {
        if (pageNo < 1 || pageNo > database.pageCount() || !seenPages.add(pageNo)) {
            return;
        }
        PageType type = pageType(pageNo);
        switch (type) {
            case LEAF_TABLE -> {
                for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_TABLE))) {
                    SegmentReader r = new SegmentReader(pageSlice(pageNo));
                    r.goTo(off);
                    long payloadSize = r.readVarInt();
                    long rowId = r.readVarInt();
                    PayloadRead pr = readPayload(r, payloadSize, false, pageNo, "table leaf rowid " + rowId);
                    if (pr.firstOverflowPage() != 0) out.add(pr.firstOverflowPage());
                }
            }
            case INTERIOR_TABLE -> {
                for (int off : cellPointers(pageNo, headerLen(PageType.INTERIOR_TABLE))) {
                    SegmentReader r = new SegmentReader(pageSlice(pageNo));
                    r.goTo(off);
                    collectOverflowHeads(r.readInt(), out, seenPages);
                }
                collectOverflowHeads(rightMostChild(pageNo), out, seenPages);
            }
            case LEAF_INDEX -> {
                for (int off : cellPointers(pageNo, headerLen(PageType.LEAF_INDEX))) {
                    SegmentReader r = new SegmentReader(pageSlice(pageNo));
                    r.goTo(off);
                    long payloadSize = r.readVarInt();
                    PayloadRead pr = readPayload(r, payloadSize, true, pageNo, "index leaf cell");
                    if (pr.firstOverflowPage() != 0) out.add(pr.firstOverflowPage());
                }
            }
            case INTERIOR_INDEX -> {
                for (int off : cellPointers(pageNo, headerLen(PageType.INTERIOR_INDEX))) {
                    SegmentReader r = new SegmentReader(pageSlice(pageNo));
                    r.goTo(off);
                    int child = r.readInt();
                    long sepLen = r.readVarInt();
                    PayloadRead pr = readPayload(r, sepLen, true, pageNo, "index interior cell");
                    if (pr.firstOverflowPage() != 0) out.add(pr.firstOverflowPage());
                    collectOverflowHeads(child, out, seenPages);
                }
                collectOverflowHeads(rightMostChild(pageNo), out, seenPages);
            }
            default -> {
                // Unknown/empty page: nothing to collect.
            }
        }
    }
}
