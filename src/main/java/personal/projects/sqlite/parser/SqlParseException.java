package personal.projects.sqlite.parser;

/** Thrown by the {@link Lexer} and the {@link SqlParser} when statement text cannot be parsed. */
public class SqlParseException extends RuntimeException {

    public SqlParseException(String message) {
        super(message);
    }

    public SqlParseException(String message, int position) {
        super(message + " (position " + position + ")");
    }
}
