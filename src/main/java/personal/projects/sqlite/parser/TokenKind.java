package personal.projects.sqlite.parser;

public enum TokenKind {
    EOF,

    IDENT,

    NUMBER,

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
