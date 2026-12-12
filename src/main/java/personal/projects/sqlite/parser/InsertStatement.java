package personal.projects.sqlite.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public record InsertStatement(String table, List<String> columns, List<List<Object>> rows)
        implements Statement {

    public InsertStatement {
        columns = columns == null ? List.of() : List.copyOf(columns);
        rows = rows == null ? List.of()
                : rows.stream().map(tuple -> tuple == null ? List.<Object>of()
                        : Collections.unmodifiableList(new ArrayList<>(tuple))).toList();
    }

    public List<Object> values() {
        return rows.isEmpty() ? List.of() : rows.get(0);
    }

    @Override
    public String commandName() {
        return "INSERT";
    }
}
