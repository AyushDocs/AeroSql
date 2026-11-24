package personal.projects.sqlite.parser;

/**
 * A parsed {@code DROP INDEX [IF EXISTS] <name>} statement.
 *
 * @param name index name
 * @param ifExists true when {@code IF EXISTS} was given
 */
public record DropIndexStatement(String name, boolean ifExists) implements Statement {

    @Override
    public String commandName() {
        return "DROP";
    }
}
