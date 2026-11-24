package personal.projects.sqlite.parser;

import java.util.List;

/**
 * A parsed {@code SELECT} statement.
 *
 * @param projection projection items: column names, or the single item {@code "*"}
 *                  for "all columns"
 * @param table      the table to select from (required by the grammar)
 * @param where      the optional {@code WHERE} expression tree, {@code null} when absent
 */
public record SelectStatement(List<String> projection, String table, Expr where) implements Statement {

    public SelectStatement {
        projection = List.copyOf(projection);
    }

    @Override
    public String commandName() {
        return "SELECT";
    }

    /** True when the projection is the {@code "*"} form, meaning "all columns". */
    public boolean isStarProjection() {
        return projection.size() == 1 && "*".equals(projection.get(0));
    }
}
