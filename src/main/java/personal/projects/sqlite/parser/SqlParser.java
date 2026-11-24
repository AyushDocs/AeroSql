package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Recursive-descent parser for SQLite statements, derived from a context-free grammar.
 *
 * <p>The grammar implemented so far:
 *
 * <pre>
 *   Statement        := CreateTable | CreateIndex
 *   CreateTable      := "CREATE" "TABLE" ["IF" "NOT" "EXISTS"] TableName "(" ColumnDef ("," ColumnDef)* ")"
 *   ColumnDef        := Identifier [TypeName] [ColumnConstraint]*
 *   ColumnConstraint := "PRIMARY" "KEY" | "NOT" "NULL" | "UNIQUE"
 *                     | "CHECK" "(" ... ")" | "DEFAULT" Value | "COLLATE" Name
 *                     | "AUTOINCREMENT" | "FOREIGN" "KEY" ... "REFERENCES" ...
 *   CreateIndex      := "CREATE" ["UNIQUE"] "INDEX" ["IF" "NOT" "EXISTS"] IndexName
 *                     "ON" TableName "(" Identifier ("," Identifier)* ")"
 * </pre>
 *
 * New statements are added by extending {@link #parseStatement()} with their
 * productions; each production corresponds to a rule of the grammar above.
 */
public final class SqlParser {

    private final List<Token> tokens;
    private int pos;

    private SqlParser(List<Token> tokens) {
        this.tokens = tokens;
    }

    /** Parses one or more semicolon-separated statements; returns the parsed ASTs in order. */
    public static List<Statement> parse(String sql) {
        SqlParser parser = new SqlParser(Lexer.tokenize(sql));
        List<Statement> statements = new ArrayList<>();
        parser.skipSemicolons();
        while (!parser.at(TokenKind.EOF)) {
            statements.add(parser.parseStatement());
            parser.skipSemicolons();
        }
        return List.copyOf(statements);
    }

    private Statement parseStatement() {
        Token start = peek();
        if (start.isKeyword("CREATE")) {
            return parseCreate();
        }
        throw error("Unsupported statement starting with '" + start.text() + "'");
    }

    private Statement parseCreate() {
        expectKeyword("CREATE");
        if (atKeyword("TABLE")) {
            return parseCreateTable();
        }
        if (atKeyword("UNIQUE")) {
            // CREATE UNIQUE INDEX: the UNIQUE modifier belongs to the INDEX.
            expectKeyword("UNIQUE");
            if (!atKeyword("INDEX")) {
                throw error("Expected INDEX after UNIQUE");
            }
            return parseCreateIndex(true);
        }
        if (atKeyword("INDEX")) {
            return parseCreateIndex(false);
        }
        throw error("Expected TABLE or INDEX after CREATE");
    }

    private CreateTableStatement parseCreateTable() {
        expectKeyword("TABLE");
        boolean ifNotExists = parseIfNotExists();
        String name = expectIdent("table name");
        expect(TokenKind.LPAREN);
        List<ColumnDef> columns = parseColumnDefs();
        expect(TokenKind.RPAREN);
        return new CreateTableStatement(name, columns, ifNotExists);
    }

    private List<ColumnDef> parseColumnDefs() {
        List<ColumnDef> defs = new ArrayList<>();
        while (true) {
            defs.add(parseColumnDef());
            if (at(TokenKind.COMMA)) {
                expect(TokenKind.COMMA);
            } else {
                return defs;
            }
        }
    }

    private ColumnDef parseColumnDef() {
        String name = expectIdent("column name");
        String type = null;
        if (peek().kind() == TokenKind.IDENT && !isConstraintKeyword(peek().text())) {
            type = expectIdent("type name").toUpperCase(Locale.ROOT);
        }
        List<String> constraints = new ArrayList<>();
        while (isConstraintKeyword(peek().text())) {
            constraints.add(parseColumnConstraint());
        }
        return new ColumnDef(name, type, constraints);
    }

    private String parseColumnConstraint() {
        String keyword = expectIdent("column constraint");
        return switch (keyword.toUpperCase(Locale.ROOT)) {
            case "PRIMARY" -> {
                expectKeyword("KEY");
                yield "PRIMARY KEY";
            }
            case "NOT" -> {
                expectKeyword("NULL");
                yield "NOT NULL";
            }
            case "UNIQUE" -> "UNIQUE";
            case "CHECK" -> {
                skipParenthesized("CHECK constraint");
                yield "CHECK";
            }
            case "DEFAULT" -> {
                skipDefaultValue();
                yield "DEFAULT";
            }
            case "COLLATE" -> {
                expectIdent("collation name");
                yield "COLLATE";
            }
            case "AUTOINCREMENT" -> "AUTOINCREMENT";
            case "FOREIGN" -> {
                expectKeyword("KEY");
                skipParenthesized("FOREIGN KEY column list");
                if (atKeyword("REFERENCES")) {
                    expectKeyword("REFERENCES");
                    expectIdent("referenced table");
                    skipParenthesized("referenced column list");
                }
                yield "FOREIGN KEY";
            }
            default -> throw error("Unsupported column constraint: " + keyword);
        };
    }

    private void skipDefaultValue() {
        if (peek().is(TokenKind.MINUS) && at(1).is(TokenKind.NUMBER)) {
            pos += 2;
            return;
        }
        if (peek().is(TokenKind.NUMBER) || peek().is(TokenKind.STRING)
                || peek().is(TokenKind.IDENT) || peek().is(TokenKind.LPAREN)) {
            pos++;
            return;
        }
        throw error("Expected a DEFAULT value");
    }

    private CreateIndexStatement parseCreateIndex(boolean unique) {
        expectKeyword("INDEX");
        boolean ifNotExists = parseIfNotExists();
        String name = expectIdent("index name");
        expectKeyword("ON");
        String table = expectIdent("table name");
        expect(TokenKind.LPAREN);
        List<String> columns = new ArrayList<>();
        columns.add(expectIdent("indexed column"));
        while (at(TokenKind.COMMA)) {
            expect(TokenKind.COMMA);
            columns.add(expectIdent("indexed column"));
        }
        expect(TokenKind.RPAREN);
        return new CreateIndexStatement(name, table, columns, unique, ifNotExists);
    }

    private boolean parseIfNotExists() {
        if (!atKeyword("IF")) {
            return false;
        }
        expectKeyword("IF");
        expectKeyword("NOT");
        expectKeyword("EXISTS");
        return true;
    }

    private void skipParenthesized(String what) {
        expect(TokenKind.LPAREN);
        int depth = 1;
        while (depth > 0) {
            Token t = next();
            if (t.is(TokenKind.LPAREN)) {
                depth++;
            } else if (t.is(TokenKind.RPAREN)) {
                depth--;
            } else if (t.is(TokenKind.EOF)) {
                throw error("Unterminated " + what);
            }
        }
    }

    private static boolean isConstraintKeyword(String text) {
        return switch (text.toUpperCase(Locale.ROOT)) {
            case "PRIMARY", "NOT", "UNIQUE", "CHECK", "DEFAULT", "COLLATE",
                 "AUTOINCREMENT", "FOREIGN" -> true;
            default -> false;
        };
    }

    // ---- token helpers -----------------------------------------------------

    private Token peek() {
        return at(0);
    }

    private Token at(int offset) {
        int index = Math.min(pos + offset, tokens.size() - 1);
        return tokens.get(index);
    }

    private boolean at(TokenKind kind) {
        return peek().is(kind);
    }

    private boolean atKeyword(String keyword) {
        return peek().isKeyword(keyword);
    }

    private Token expect(TokenKind kind) {
        Token t = peek();
        if (!t.is(kind)) {
            throw error("Expected '" + kind + "' but found '" + t.text() + "'");
        }
        pos++;
        return t;
    }

    private String expectKeyword(String keyword) {
        Token t = peek();
        if (!t.isKeyword(keyword)) {
            throw error("Expected '" + keyword + "' but found '" + t.text() + "'");
        }
        pos++;
        return t.text();
    }

    private String expectIdent(String what) {
        Token t = peek();
        if (t.kind() != TokenKind.IDENT) {
            throw error("Expected an identifier for " + what + " but found '" + t.text() + "'");
        }
        pos++;
        return t.text();
    }

    private Token next() {
        Token t = peek();
        pos++;
        return t;
    }

    private void skipSemicolons() {
        while (at(TokenKind.SEMI)) {
            pos++;
        }
    }

    private SqlParseException error(String message) {
        return new SqlParseException(message, peek().pos());
    }
}
