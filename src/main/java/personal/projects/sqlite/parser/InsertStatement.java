package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A parsed {@code INSERT INTO} statement.
 *
 * @param table   table to insert into
 * @param columns column names the values correspond to, in order (empty when the
 *                values are positional, as in {@code INSERT INTO t VALUES (...)})
 * @param values  the values to insert, in order; {@code null} entries are SQL NULL
 */
public record InsertStatement(String table, List<String> columns, List<Object> values)
        implements Statement {

    public InsertStatement {
        columns = columns == null ? List.of() : List.copyOf(columns);
        values = values == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(values));
    }

    @Override
    public String commandName() {
        return "INSERT";
    }
}
