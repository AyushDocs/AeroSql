package personal.projects.sqlite.parser;

import java.util.List;

/**
 * A parsed {@code UPDATE} statement:
 * {@code UPDATE <table> SET <column> = <value>, ... [WHERE <expr>]}.
 *
 * @param table       table to update
 * @param assignments column assignments applied to each matching row, in SET order
 * @param where       optional WHERE expression tree
 */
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
