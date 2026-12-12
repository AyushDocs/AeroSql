package personal.projects.sqlite.parser;

import java.util.List;

public record UpdateStatement(String table, List<Assignment> assignments, Expr where) implements Statement {

    public record Assignment(String column, Expr value) {}

    public UpdateStatement {
        assignments = List.copyOf(assignments);
    }

    @Override
    public String commandName() {
        return "UPDATE";
    }
}
