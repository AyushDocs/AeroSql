package personal.projects.sqlite.parser;

import java.util.List;

public record ColumnDef(String name, String type, List<String> constraints) {

    public ColumnDef {
        constraints = constraints == null ? List.of() : List.copyOf(constraints);
    }

    public ColumnDef(String name, String type) {
        this(name, type, List.of());
    }
}
