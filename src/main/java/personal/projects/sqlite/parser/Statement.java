package personal.projects.sqlite.parser;

/**
 * A parsed SQL statement, the root of every AST node produced by {@link SqlParser}.
 *
 * <p>Each subtype names the command it dispatches to; {@link #commandName()} returns
 * the registered command name, so the engine can look up the execution path
 * (e.g. {@code "CREATE"}, {@code "SELECT"}).
 */
public sealed interface Statement
        permits CreateTableStatement, CreateIndexStatement, SelectStatement, InsertStatement,
        UpdateStatement, DeleteStatement, DropTableStatement, DropIndexStatement {

    /** The name of the command this statement dispatches to, e.g. {@code "CREATE"}. */
    String commandName();
}
