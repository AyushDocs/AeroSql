package personal.projects.sqlite.parser;

import java.util.List;

/**
 * A parsed {@code CREATE [UNIQUE] INDEX [IF NOT EXISTS]} statement.
 *
 * @param name    index name
 * @param table   table the index is on
 * @param columns indexed columns, in order
 * @param unique  true when the index is unique
 * @param ifNotExists true when {@code IF NOT EXISTS} was given
 */
public record CreateIndexStatement(String name, String table, List<String> columns,
                                  boolean unique, boolean ifNotExists) implements Statement {

    public CreateIndexStatement {
        columns = List.copyOf(columns);
    }

    @Override
    public String commandName() {
        return "CREATE";
    }
}
