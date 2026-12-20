package personal.projects.sqlite.entities;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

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

    PageType pageType(int pageNo) {
        return PageType.fromByte(buf().get((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo))));
    }

    int numCells(int pageNo) {
        return buf().getShort((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 3)) & 0xFFFF;
    }

    int contentStart(int pageNo) {
        int cs = buf().getShort((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 5)) & 0xFFFF;
        return cs == 0 ? 65536 : cs;
    }

    int rightMostChild(int pageNo) {
        return buf().getInt((int) (pageStart(pageNo) + btreeHeaderOffset(pageNo) + 8));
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
}
