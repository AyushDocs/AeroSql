package personal.projects.sqlite.exceptions;

public class IndexNotFoundException extends RuntimeException {
    public IndexNotFoundException(String indexName) {
        super("Index not found: " + indexName);
    }
}
