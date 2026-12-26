package personal.projects.sqlite.exceptions;

/**
 * The single exception type thrown for damaged database files.
 * The message always names the page (or -1 when no single page is responsible)
 * and the reason. {@link #wasConverted()} marks instances synthesized by the
 * outer catch in {@code Database.execute} from some other unchecked exception;
 * central page-access checks should make that path unreachable in practice.
 */
public class DatabaseCorruptionException extends RuntimeException {

    private final long pageNumber;
    private final boolean converted;

    public DatabaseCorruptionException(long pageNumber, String reason) {
        this(pageNumber, reason, false, null);
    }

    public DatabaseCorruptionException(long pageNumber, String reason, boolean converted, Throwable cause) {
        super("Corrupt database at page " + pageNumber + ": " + reason, cause);
        this.pageNumber = pageNumber;
        this.converted = converted;
    }

    public DatabaseCorruptionException(String reason) {
        this(-1, reason, false, null);
    }

    public long pageNumber() {
        return pageNumber;
    }

    public boolean wasConverted() {
        return converted;
    }
}
