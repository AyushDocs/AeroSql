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

    /** Renders the statement back as SQL text (used for schema records). */
    public String toSql() {
        StringBuilder sb = new StringBuilder("CREATE TABLE ").append(name).append(" (");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            ColumnDef column = columns.get(i);
            sb.append(column.name());
            if (column.type() != null) {
                sb.append(' ').append(column.type());
            }
            for (String constraint : column.constraints()) {
                sb.append(' ').append(constraint);
            }
        }
        return sb.append(')').toString();
    }
}
