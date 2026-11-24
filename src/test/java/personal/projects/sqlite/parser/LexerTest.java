package personal.projects.sqlite.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class LexerTest {

    @Test
    void tokenizesAStatement() {
        List<Token> tokens = Lexer.tokenize("SELECT * FROM t WHERE a = 1;");
        List<TokenKind> kinds = tokens.stream().map(Token::kind).toList();
        assertEquals(List.of(
                TokenKind.IDENT,   // SELECT
                TokenKind.STAR,
                TokenKind.IDENT,   // FROM
                TokenKind.IDENT,   // t
                TokenKind.IDENT,   // WHERE
                TokenKind.IDENT,   // a
                TokenKind.EQ,
                TokenKind.NUMBER,  // 1
                TokenKind.SEMI,
                TokenKind.EOF), kinds);
        assertEquals("SELECT", tokens.get(0).text());
        assertTrue(tokens.get(0).isKeyword("select"));
        assertEquals("1", tokens.get(7).text());
    }

    @Test
    void lexesNumbers() {
        List<Token> tokens = Lexer.tokenize("a = 1 42 3.14 1e5");
        assertEquals(List.of(
                TokenKind.IDENT, TokenKind.EQ,
                TokenKind.NUMBER, TokenKind.NUMBER, TokenKind.NUMBER, TokenKind.NUMBER),
                tokens.stream().map(Token::kind).filter(k -> k != TokenKind.EOF).toList());
        assertEquals("42", tokens.get(3).text());
        assertEquals("3.14", tokens.get(4).text());
        assertEquals("1e5", tokens.get(5).text());
    }

    @Test
    void lexesStringsWithEscapes() {
        List<Token> tokens = Lexer.tokenize("'abc' 'It''s' ''");
        List<Token> strings = tokens.stream().filter(t -> t.kind() == TokenKind.STRING).toList();
        assertEquals(List.of("'abc'", "'It''s'", "''"), strings.stream().map(Token::text).toList());
    }

    @Test
    void lexesComparisonOperators() {
        List<Token> tokens = Lexer.tokenize("a <= b > c >= d != e <> f < g");
        assertEquals(List.of(
                TokenKind.IDENT, TokenKind.LTE, TokenKind.IDENT,
                TokenKind.GT, TokenKind.IDENT,
                TokenKind.GTE, TokenKind.IDENT,
                TokenKind.NEQ, TokenKind.IDENT,
                TokenKind.NEQ, TokenKind.IDENT,
                TokenKind.LT, TokenKind.IDENT,
                TokenKind.EOF), tokens.stream().map(Token::kind).toList());
    }

    @Test
    void skipsLineComments() {
        List<Token> tokens = Lexer.tokenize("SELECT -- a comment\na");
        assertEquals(List.of(TokenKind.IDENT, TokenKind.IDENT, TokenKind.EOF),
                tokens.stream().map(Token::kind).toList());
    }

    @Test
    void throwsOnUnterminatedString() {
        assertThrows(SqlParseException.class, () -> Lexer.tokenize("SELECT 'abc"));
    }

    @Test
    void throwsOnUnexpectedCharacter() {
        assertThrows(SqlParseException.class, () -> Lexer.tokenize("SELECT a @ b"));
    }

    @Test
    void handlesEmptyInput() {
        List<Token> tokens = Lexer.tokenize("   ");
        assertEquals(1, tokens.size());
        assertEquals(TokenKind.EOF, tokens.get(0).kind());
    }
}
