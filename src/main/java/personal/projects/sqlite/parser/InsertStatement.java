package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A parsed {@code INSERT INTO} statement. Multi-row inserts
 * ({@code VALUES (...), (...), ...)}) are represented as several value tuples.
 *
 * @param table   table to insert into
 * @param columns column names the values correspond to, in order (empty when the
 *                values are positional, as in {@code INSERT INTO t VALUES (...)})
 * @param rows    the value tuples to insert, in order; {@code null} entries are SQL NULL
 */
public record InsertStatement(String table, List<String> columns, List<List<Object>> rows)
        implements Statement {

    public InsertStatement {
        columns = columns == null ? List.of() : List.copyOf(columns);
        rows = rows == null ? List.of()
                : rows.stream().map(tuple -> tuple == null ? List.<Object>of()
                        : Collections.unmodifiableList(new ArrayList<>(tuple))).toList();   // List.copyOf rejects SQL NULLs
    }

    /** The first value tuple — the single-row form of the statement. */
    public List<Object> values() {
        return rows.isEmpty() ? List.of() : rows.get(0);
    }

    @Override
    public String commandName() {
        return "INSERT";
    }
}
