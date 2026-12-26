package personal.projects.sqlite.exceptions;

public class TableNotFoundException extends RuntimeException {

    private final boolean schemaDamaged;

    public TableNotFoundException(String tableName) {
        this(tableName, false);
    }

    public TableNotFoundException(String tableName, boolean schemaDamaged) {
        super("Table not found: " + tableName);
        this.schemaDamaged = schemaDamaged;
    }

    /** True when no schema entries were readable at all, suggesting schema damage rather than a typo. */
    public boolean schemaDamaged() {
        return schemaDamaged;
    }
}
