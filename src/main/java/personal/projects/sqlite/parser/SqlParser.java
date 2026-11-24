package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static personal.projects.sqlite.parser.Expr.AndExpr;
import static personal.projects.sqlite.parser.Expr.BetweenExpr;
import static personal.projects.sqlite.parser.Expr.ColumnExpr;
import static personal.projects.sqlite.parser.Expr.ComparisonExpr;
import static personal.projects.sqlite.parser.Expr.InExpr;
import static personal.projects.sqlite.parser.Expr.IsNullExpr;
import static personal.projects.sqlite.parser.Expr.LikeExpr;
import static personal.projects.sqlite.parser.Expr.LiteralExpr;
import static personal.projects.sqlite.parser.Expr.NotExpr;
import static personal.projects.sqlite.parser.Expr.OrExpr;

/**
 * Recursive-descent parser for SQLite statements, derived from a context-free grammar.
 *
 * <p>The grammar implemented so far:
 *
 * <pre>
 *   Statement        := CreateTable | CreateIndex | Select | Insert | Update | Delete | Drop
 *   CreateTable      := "CREATE" "TABLE" ["IF" "NOT" "EXISTS"] TableName "(" ColumnDef ("," ColumnDef)* ")"
 *   ColumnDef        := Identifier [TypeName] [ColumnConstraint]*
 *   ColumnConstraint := "PRIMARY" "KEY" | "NOT" "NULL" | "UNIQUE"
 *                     | "CHECK" "(" ... ")" | "DEFAULT" Value | "COLLATE" Name
 *                     | "AUTOINCREMENT" | "FOREIGN" "KEY" ... "REFERENCES" ...
 *   CreateIndex      := "CREATE" ["UNIQUE"] "INDEX" ["IF" "NOT" "EXISTS"] IndexName
 *                     "ON" TableName "(" Identifier ("," Identifier)* ")"
 *   Select           := "SELECT" ["DISTINCT"] Projection "FROM" TableName ["WHERE" OrExpr]
 *                        ["ORDER" "BY" OrderItem ("," OrderItem)*]
 *                        ["LIMIT" Integer ["OFFSET" Integer | "," Integer]]
 *   OrderItem        := Identifier ["ASC" | "DESC"]
 *   Insert           := "INSERT" "INTO" TableName ["(" Identifier ("," Identifier)* ")"]
 *                        "VALUES" "(" Value ("," Value)* ")"
 *                          ("," "(" Value ("," Value)* ")")*
 *   Update           := "UPDATE" TableName "SET" Assignment ("," Assignment)* ["WHERE" OrExpr]
 *   Assignment       := Identifier "=" Operand
 *   Delete           := "DELETE" "FROM" TableName ["WHERE" OrExpr]
 *   Drop             := "DROP" ("TABLE" | "INDEX") ["IF" "EXISTS"] Identifier
 *   Projection       := ("*" | Identifier) ("," ("*" | Identifier))*
 *   Value            := NUMBER | STRING | "NULL" | ["+" | "-"] NUMBER
 *   OrExpr           := AndExpr ("OR" AndExpr)*
 *   AndExpr          := NotExpr ("AND" NotExpr)*
 *   NotExpr          := "NOT" NotExpr | "(" OrExpr ")" | ComparisonExpr
 *   ComparisonExpr   := Operand ("IS" ["NOT"] "NULL" | ["NOT"] "LIKE" Operand
 *                       | ["NOT"] "IN" "(" Operand ("," Operand)* ")"
 *                       | ["NOT"] "BETWEEN" Operand "AND" Operand | RelOp Operand)
 *   Operand          := Literal | Column
 *   Literal          := NUMBER | STRING | "NULL" | ["+" | "-"] NUMBER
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
        if (start.isKeyword("SELECT")) {
            return parseSelect();
        }
        if (start.isKeyword("INSERT")) {
            return parseInsert();
        }
        if (start.isKeyword("UPDATE")) {
            return parseUpdate();
        }
        if (start.isKeyword("DELETE")) {
            return parseDelete();
        }
        if (start.isKeyword("DROP")) {
            return parseDrop();
        }
        throw error("Unsupported statement starting with '" + start.text() + "'");
    }

    private UpdateStatement parseUpdate() {
        expectKeyword("UPDATE");
        String table = expectIdent("table name");
        expectKeyword("SET");
        List<UpdateStatement.Assignment> assignments = new ArrayList<>();
        while (true) {
            String column = expectIdent("column name");
            expect(TokenKind.EQ);
            assignments.add(new UpdateStatement.Assignment(column, parseOperand(true)));
            if (at(TokenKind.COMMA)) {
                expect(TokenKind.COMMA);
            } else {
                break;
            }
        }
        Expr where = parseOptionalWhere();
        return new UpdateStatement(table, assignments, where);
    }

    private DeleteStatement parseDelete() {
        expectKeyword("DELETE");
        expectKeyword("FROM");
        String table = expectIdent("table name");
        return new DeleteStatement(table, parseOptionalWhere());
    }

    private Statement parseDrop() {
        expectKeyword("DROP");
        if (atKeyword("TABLE")) {
            expectKeyword("TABLE");
            boolean ifExists = parseIfExists();
            return new DropTableStatement(expectIdent("table name"), ifExists);
        }
        if (atKeyword("INDEX")) {
            expectKeyword("INDEX");
            boolean ifExists = parseIfExists();
            return new DropIndexStatement(expectIdent("index name"), ifExists);
        }
        throw error("Expected TABLE or INDEX after DROP");
    }

    private Expr parseOptionalWhere() {
        if (!atKeyword("WHERE")) {
            return null;
        }
        expectKeyword("WHERE");
        return parseOrExpr();
    }

    private boolean parseIfExists() {
        if (!atKeyword("IF")) {
            return false;
        }
        expectKeyword("IF");
        expectKeyword("EXISTS");
        return true;
    }

    private InsertStatement parseInsert() {
        expectKeyword("INSERT");
        expectKeyword("INTO");
        String table = expectIdent("table name");
        List<String> columns = new ArrayList<>();
        if (at(TokenKind.LPAREN)) {
            expect(TokenKind.LPAREN);
            columns.add(expectIdent("column name"));
            while (at(TokenKind.COMMA)) {
                expect(TokenKind.COMMA);
                columns.add(expectIdent("column name"));
            }
            expect(TokenKind.RPAREN);
        }
        expectKeyword("VALUES");
        List<List<Object>> rows = new ArrayList<>();
        while (true) {
            expect(TokenKind.LPAREN);
            List<Object> values = new ArrayList<>();
            values.add(parseValue());
            while (at(TokenKind.COMMA)) {
                expect(TokenKind.COMMA);
                values.add(parseValue());
            }
            expect(TokenKind.RPAREN);
            rows.add(values);
            if (!at(TokenKind.COMMA)) {
                break;   // no further "VALUES (...), (...)" tuples
            }
            expect(TokenKind.COMMA);
        }
        return new InsertStatement(table, columns, rows);
    }

    private Object parseValue() {
        Token t = peek();
        if (t.is(TokenKind.STRING)) {
            expect(TokenKind.STRING);
            return stringValue(t);
        }
        if (t.is(TokenKind.NUMBER)) {
            expect(TokenKind.NUMBER);
            return numberValue(t);
        }
        if (t.is(TokenKind.MINUS) && at(1).is(TokenKind.NUMBER)) {
            expect(TokenKind.MINUS);
            return negate(numberValue(expect(TokenKind.NUMBER)));
        }
        if (t.is(TokenKind.PLUS) && at(1).is(TokenKind.NUMBER)) {
            expect(TokenKind.PLUS);
            return numberValue(expect(TokenKind.NUMBER));
        }
        if (t.isKeyword("NULL")) {
            expectKeyword("NULL");
            return null;
        }
        throw error("Expected a value but found '" + t.text() + "'");
    }

    private SelectStatement parseSelect() {
        expectKeyword("SELECT");
        boolean distinct = false;
        if (atKeyword("DISTINCT")) {
            expectKeyword("DISTINCT");
            distinct = true;
        }
        List<String> projection = parseProjection();
        expectKeyword("FROM");
        String table = expectIdent("table name");
        Expr where = null;
        if (atKeyword("WHERE")) {
            expectKeyword("WHERE");
            where = parseOrExpr();
        }
        List<SelectStatement.OrderItem> orderBy = parseOptionalOrderBy();
        Long limit = null;
        Long offset = null;
        if (atKeyword("LIMIT")) {
            expectKeyword("LIMIT");
            limit = parseLimitValue();
            if (atKeyword("OFFSET")) {
                expectKeyword("OFFSET");
                offset = parseLimitValue();
            } else if (at(TokenKind.COMMA)) {
                // SQLite's legacy "LIMIT n, m" form: offset first, then the limit.
                expect(TokenKind.COMMA);
                offset = limit;
                limit = parseLimitValue();
            }
        }
        return new SelectStatement(projection, table, where, distinct, orderBy, limit, offset);
    }

    private List<SelectStatement.OrderItem> parseOptionalOrderBy() {
        if (!atKeyword("ORDER")) {
            return List.of();
        }
        expectKeyword("ORDER");
        expectKeyword("BY");
        List<SelectStatement.OrderItem> items = new ArrayList<>();
        while (true) {
            String column = expectIdent("ORDER BY column");
            boolean descending = false;
            if (atKeyword("ASC")) {
                expectKeyword("ASC");
            } else if (atKeyword("DESC")) {
                expectKeyword("DESC");
                descending = true;
            }
            items.add(new SelectStatement.OrderItem(column, descending));
            if (!at(TokenKind.COMMA)) {
                break;
            }
            expect(TokenKind.COMMA);
        }
        return items;
    }

    /** A LIMIT/OFFSET argument: an unsigned or signed integer literal. */
    private long parseLimitValue() {
        boolean negative = false;
        if (at(TokenKind.MINUS)) {
            expect(TokenKind.MINUS);
            negative = true;
        } else if (at(TokenKind.PLUS)) {
            expect(TokenKind.PLUS);
        }
        Token t = expect(TokenKind.NUMBER);
        Object n = numberValue(t);
        if (!(n instanceof Long l)) {
            throw error("LIMIT/OFFSET requires an integer, found '" + t.text() + "'");
        }
        return negative ? -l : l;
    }

    private List<String> parseProjection() {
        List<String> projection = new ArrayList<>();
        while (true) {
            if (at(TokenKind.STAR)) {
                expect(TokenKind.STAR);
                projection.add("*");
            } else if (peek().kind() == TokenKind.IDENT) {
                projection.add(expectIdent("projection column"));
            } else {
                break;
            }
            if (at(TokenKind.COMMA)) {
                expect(TokenKind.COMMA);
            } else {
                break;
            }
        }
        if (projection.isEmpty()) {
            throw error("SELECT requires a projection (use '*' for all columns)");
        }
        return projection;
    }

    private Expr parseOrExpr() {
        Expr left = parseAndExpr();
        while (atKeyword("OR")) {
            expectKeyword("OR");
            left = new OrExpr(left, parseAndExpr());
        }
        return left;
    }

    private Expr parseAndExpr() {
        Expr left = parseNotExpr();
        while (atKeyword("AND")) {
            expectKeyword("AND");
            left = new AndExpr(left, parseNotExpr());
        }
        return left;
    }

    private Expr parseNotExpr() {
        if (atKeyword("NOT")) {
            expectKeyword("NOT");
            return new NotExpr(parseNotExpr());
        }
        if (at(TokenKind.LPAREN)) {
            // Parenthesized sub-expression overrides AND/OR precedence.
            expect(TokenKind.LPAREN);
            Expr inner = parseOrExpr();
            expect(TokenKind.RPAREN);
            return inner;
        }
        return parseComparisonExpr();
    }

    private Expr parseComparisonExpr() {
        Expr left = parseOperand(true);
        Token t = peek();

        if (t.isKeyword("IS")) {
            expectKeyword("IS");
            boolean negated = false;
            if (atKeyword("NOT")) {
                expectKeyword("NOT");
                negated = true;
            }
            expectKeyword("NULL");
            return new IsNullExpr(left, negated);
        }
        if (t.isKeyword("LIKE")) {
            expectKeyword("LIKE");
            return new LikeExpr(left, parseOperand(false), false);
        }
        if (t.isKeyword("IN")) {
            expectKeyword("IN");
            return new InExpr(left, parseInList(), false);
        }
        if (t.isKeyword("BETWEEN")) {
            return parseBetween(left, false);
        }
        if (t.isKeyword("NOT")) {
            expectKeyword("NOT");
            if (atKeyword("LIKE")) {
                expectKeyword("LIKE");
                return new LikeExpr(left, parseOperand(false), true);
            }
            if (atKeyword("IN")) {
                expectKeyword("IN");
                return new InExpr(left, parseInList(), true);
            }
            if (atKeyword("BETWEEN")) {
                return parseBetween(left, true);
            }
            throw error("Expected LIKE, IN or BETWEEN after NOT");
        }
        if (!isComparisonOperator(t)) {
            throw error("Expected a comparison operator ('=', '!=', '<>', '<', '<=', '>', '>=') but found '" + t.text() + "'");
        }
        expect(t.kind());
        return new ComparisonExpr(left, t.text(), parseOperand(false));
    }

    /** Parses the {@code (item, ...)} list of an {@code IN} test. */
    private List<Expr> parseInList() {
        expect(TokenKind.LPAREN);
        List<Expr> items = new ArrayList<>();
        items.add(parseOperand(true));
        while (at(TokenKind.COMMA)) {
            expect(TokenKind.COMMA);
            items.add(parseOperand(true));
        }
        expect(TokenKind.RPAREN);
        return items;
    }

    /** Parses {@code BETWEEN low AND high} (the BETWEEN keyword itself is still pending). */
    private Expr parseBetween(Expr value, boolean negated) {
        expectKeyword("BETWEEN");
        Expr low = parseOperand(true);
        expectKeyword("AND");
        Expr high = parseOperand(true);
        return new BetweenExpr(value, low, high, negated);
    }

    private static boolean isComparisonOperator(Token t) {
        return switch (t.kind()) {
            case EQ, NEQ, LT, GT, LTE, GTE -> true;
            default -> false;
        };
    }

    private Expr parseOperand(boolean onLeft) {
        Token t = peek();
        if (t.is(TokenKind.STRING)) {
            expect(TokenKind.STRING);
            return new LiteralExpr(stringValue(t));
        }
        if (t.is(TokenKind.NUMBER)) {
            expect(TokenKind.NUMBER);
            return new LiteralExpr(numberValue(t));
        }
        if (t.is(TokenKind.MINUS) && at(1).is(TokenKind.NUMBER)) {
            expect(TokenKind.MINUS);
            return new LiteralExpr(negate(numberValue(expect(TokenKind.NUMBER))));
        }
        if (t.is(TokenKind.PLUS) && at(1).is(TokenKind.NUMBER)) {
            expect(TokenKind.PLUS);
            return new LiteralExpr(numberValue(expect(TokenKind.NUMBER)));
        }
        if (t.isKeyword("NULL")) {
            expectKeyword("NULL");
            return new LiteralExpr(null);
        }
        if (t.kind() == TokenKind.IDENT) {
            expect(TokenKind.IDENT);
            // On the left of a comparison an identifier is a column; on the right it
            // stays a literal string (matching the legacy WHERE parser).
            return onLeft ? new ColumnExpr(t.text()) : new LiteralExpr(t.text());
        }
        throw error("Expected a value or column but found '" + t.text() + "'");
    }

    /** Decodes a {@link TokenKind#NUMBER} token into a {@link Long} or {@link Double}. */
    static Object numberValue(Token token) {
        String text = token.text();
        boolean decimal = text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0;
        if (!decimal) {
            try {
                return Long.valueOf(text);
            } catch (NumberFormatException ignored) {
                // fall through to Double
            }
        }
        return Double.valueOf(text);
    }

    private static Object negate(Object value) {
        if (value instanceof Long l) {
            return Long.valueOf(-l);
        }
        return Double.valueOf(-(Double) value);
    }

    /** Decodes a {@link TokenKind#STRING} token into its unquoted value. */
    static String stringValue(Token token) {
        String raw = token.text();
        return raw.substring(1, raw.length() - 1).replace("''", "'");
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
