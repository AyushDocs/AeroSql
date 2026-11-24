package personal.projects.sqlite.parser;

/**
 * A parsed {@code DELETE FROM <table> [WHERE <expr>]} statement.
 *
 * @param table table to delete rows from
 * @param where optional WHERE expression tree
 */
public record DeleteStatement(String table, Expr where) implements Statement {

    @Override
    public String commandName() {
        return "DELETE";
    }
}
