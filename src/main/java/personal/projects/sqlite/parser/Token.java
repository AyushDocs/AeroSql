package personal.projects.sqlite.parser;

/**
 * A single token produced by the {@link Lexer}.
 *
 * @param kind  the token kind
 * @param text  the raw text of the token (e.g. {@code "SELECT"}, {@code "42"},
 *              {@code "'abc'"}, {@code "("})
 * @param pos   the 0-based character position in the source string
 */
public record Token(TokenKind kind, String text, int pos) {

    public static Token eof(int pos) {
        return new Token(TokenKind.EOF, "", pos);
    }

    public boolean is(TokenKind kind) {
        return this.kind == kind;
    }

    /** True when this is an identifier whose text equals {@code keyword} (case-insensitive). */
    public boolean isKeyword(String keyword) {
        return kind == TokenKind.IDENT && text.equalsIgnoreCase(keyword);
    }
}
