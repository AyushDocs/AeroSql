package personal.projects.sqlite.parser;

import java.util.List;

/**
 * A parsed {@code CREATE TABLE} statement.
 *
 * @param name        table name
 * @param columns     column definitions in declaration order
 * @param ifNotExists true when {@code IF NOT EXISTS} was given
 */
public record CreateTableStatement(String name, List<ColumnDef> columns, boolean ifNotExists)
        implements Statement {

    public CreateTableStatement {
        columns = List.copyOf(columns);
    }

    @Override
    public String commandName() {
        return "CREATE";
    }
}
