package personal.projects.sqlite.parser;

public record Token(TokenKind kind, String text, int pos) {

    public static Token eof(int pos) {
        return new Token(TokenKind.EOF, "", pos);
    }

    public boolean is(TokenKind kind) {
        return this.kind == kind;
    }

    public boolean isKeyword(String keyword) {
        return kind == TokenKind.IDENT && text.equalsIgnoreCase(keyword);
    }
}
