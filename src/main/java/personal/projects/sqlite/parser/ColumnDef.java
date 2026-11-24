package personal.projects.sqlite.parser;

import java.util.List;

/**
 * A parsed column definition: the column name, its type name (when given) and the
 * parsed constraint keywords that follow it, e.g. {@code PRIMARY KEY}.
 *
 * @param name        column name
 * @param type        type name as written, or {@code null} when omitted
 * @param constraints parsed constraint keywords in order (e.g. {@code ["PRIMARY KEY"]})
 */
public record ColumnDef(String name, String type, List<String> constraints) {

    public ColumnDef {
        constraints = constraints == null ? List.of() : List.copyOf(constraints);
    }

    public ColumnDef(String name, String type) {
        this(name, type, List.of());
    }
}
