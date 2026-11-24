package personal.projects.sqlite.parser;

/**
 * A parsed {@code DROP TABLE [IF EXISTS] <name>} statement.
 *
 * @param table table name
 * @param ifExists true when {@code IF EXISTS} was given
 */
public record DropTableStatement(String table, boolean ifExists) implements Statement {

    @Override
    public String commandName() {
        return "DROP";
    }
}
