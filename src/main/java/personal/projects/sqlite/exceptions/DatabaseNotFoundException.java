package personal.projects.sqlite.exceptions;

public class DatabaseNotFoundException extends RuntimeException {
    public DatabaseNotFoundException(String path) {
        super("Database not found: " + path);
    }
}
