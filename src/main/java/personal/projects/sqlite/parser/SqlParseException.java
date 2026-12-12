package personal.projects.sqlite.parser;

public class SqlParseException extends RuntimeException {

    public SqlParseException(String message) {
        super(message);
    }

    public SqlParseException(String message, int position) {
        super(message + " (position " + position + ")");
    }
}
