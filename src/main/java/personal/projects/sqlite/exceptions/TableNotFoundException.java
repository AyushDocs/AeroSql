package personal.projects.sqlite.exceptions;

public class TableNotFoundException extends RuntimeException {
    public TableNotFoundException(String tableName) {
        super("Table not found: " + tableName);
    }
}
