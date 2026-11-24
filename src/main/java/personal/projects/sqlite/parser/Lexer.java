package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.List;

/**
 * Tokenizer for SQLite statements.
 *
 * <p>Splits a statement string into {@link Token}s: identifiers (keywords are
 * identifiers matched later by the parser), numbers, strings and the
 * punctuation/operators the grammar needs. Whitespace and {@code --} line
 * comments are skipped. Anything unrecognized raises {@link SqlParseException}.
 */
public final class Lexer {

    private final String sql;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;

    private Lexer(String sql) {
        this.sql = sql;
    }

    /** Tokenizes {@code sql}; returns the token list, terminated by an EOF token. */
    public static List<Token> tokenize(String sql) {
        Lexer lexer = new Lexer(sql == null ? "" : sql);
        while (true) {
            lexer.skipWhitespaceAndComments();
            if (lexer.pos >= lexer.sql.length()) {
                lexer.tokens.add(Token.eof(lexer.pos));
                return List.copyOf(lexer.tokens);
            }
            lexer.tokens.add(lexer.nextToken());
        }
    }

    private void skipWhitespaceAndComments() {
        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
            } else if (c == '-' && pos + 1 < sql.length() && sql.charAt(pos + 1) == '-') {
                while (pos < sql.length() && sql.charAt(pos) != '\n') pos++;
            } else {
                return;
            }
        }
    }

    private Token nextToken() {
        int start = pos;
        char c = sql.charAt(pos);

        if (isIdentStart(c)) {
            while (pos < sql.length() && isIdentPart(sql.charAt(pos))) pos++;
            return token(TokenKind.IDENT, start);
        }
        if (isDigit(c) || (c == '.' && pos + 1 < sql.length() && isDigit(sql.charAt(pos + 1)))) {
            return numberToken(start);
        }
        switch (c) {
            case '(' -> { pos++; return token(TokenKind.LPAREN, start); }
            case ')' -> { pos++; return token(TokenKind.RPAREN, start); }
            case ',' -> { pos++; return token(TokenKind.COMMA, start); }
            case ';' -> { pos++; return token(TokenKind.SEMI, start); }
            case '*' -> { pos++; return token(TokenKind.STAR, start); }
            case '+' -> { pos++; return token(TokenKind.PLUS, start); }
            case '-' -> { pos++; return token(TokenKind.MINUS, start); }
            case '.' -> { pos++; return token(TokenKind.DOT, start); }
            case '=' -> { pos++; return token(TokenKind.EQ, start); }
            case '<' -> {
                pos++;
                if (pos < sql.length() && sql.charAt(pos) == '=') { pos++; return token(TokenKind.LTE, start); }
                if (pos < sql.length() && sql.charAt(pos) == '>') { pos++; return token(TokenKind.NEQ, start); }
                return token(TokenKind.LT, start);
            }
            case '>' -> {
                pos++;
                if (pos < sql.length() && sql.charAt(pos) == '=') { pos++; return token(TokenKind.GTE, start); }
                return token(TokenKind.GT, start);
            }
            case '!' -> {
                pos++;
                if (pos < sql.length() && sql.charAt(pos) == '=') { pos++; return token(TokenKind.NEQ, start); }
                throw new SqlParseException("Unexpected character '!' (only '!=' is supported)", start);
            }
            case '\'' -> { return stringToken(start); }
            default -> throw new SqlParseException("Unexpected character '" + c + "'", start);
        }
    }

    private Token numberToken(int start) {
        // Grammar: digits, optional '.' digits*, optional exponent.
        // Also allows a leading '.' when followed by digits (e.g. ".5").
        while (pos < sql.length() && isDigit(sql.charAt(pos))) pos++;
        if (pos < sql.length() && sql.charAt(pos) == '.') {
            pos++;
            while (pos < sql.length() && isDigit(sql.charAt(pos))) pos++;
        }
        if (pos < sql.length() && (sql.charAt(pos) == 'e' || sql.charAt(pos) == 'E')) {
            int save = pos;
            pos++;
            if (pos < sql.length() && (sql.charAt(pos) == '+' || sql.charAt(pos) == '-')) pos++;
            if (pos < sql.length() && isDigit(sql.charAt(pos))) {
                while (pos < sql.length() && isDigit(sql.charAt(pos))) pos++;
            } else {
                pos = save; // no exponent; the 'e' starts a new token (usually an identifier)
            }
        }
        return token(TokenKind.NUMBER, start);
    }

    private Token stringToken(int start) {
        pos++; // opening quote
        StringBuilder sb = new StringBuilder();
        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (c == '\'') {
                if (pos + 1 < sql.length() && sql.charAt(pos + 1) == '\'') {
                    sb.append('\'');
                    pos += 2;
                    continue;
                }
                pos++; // closing quote
                return token(TokenKind.STRING, start);
            }
            sb.append(c);
            pos++;
        }
        throw new SqlParseException("Unterminated string literal", start);
    }

    private Token token(TokenKind kind, int start) {
        return new Token(kind, sql.substring(start, pos), start);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || isDigit(c);
    }
}
