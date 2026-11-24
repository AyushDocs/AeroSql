package personal.projects.sqlite.parser;

/**
 * Token kinds produced by the {@link Lexer} when tokenizing SQLite statements.
 *
 * <p>Keywords are not a separate kind: they arrive as {@link #IDENT} tokens whose
 * text the parser matches case-insensitively via {@code Token.isKeyword(...)}.
 */
public enum TokenKind {
    EOF,

    /** Identifiers: letters, digits and {@code _}, not starting with a digit. */
    IDENT,

    /** Numeric literals (integers, decimals and exponents). */
    NUMBER,

    /** Single-quoted string literals with {@code ''} escape sequences. */
    STRING,

    LPAREN,
    RPAREN,
    COMMA,
    SEMI,
    STAR,
    EQ,
    NEQ,
    LT,
    GT,
    LTE,
    GTE,
    PLUS,
    MINUS,
    DOT
}
