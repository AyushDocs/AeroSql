package personal.projects.sqlite.parser;

import java.util.List;
import java.util.Objects;

/**
 * A parsed {@code SELECT} statement.
 *
 * @param projection projection items: column names, or the single item {@code "*"}
 *                   for "all columns"
 * @param table      the table to select from (required by the grammar)
 * @param where      the optional {@code WHERE} expression tree, {@code null} when absent
 */
public record SelectStatement(List<String> projection, String table, Expr where) implements Statement {

    public SelectStatement {
        projection = projection == null ? List.of() : List.copyOf(projection);
        Objects.requireNonNull(table, "table");
    }

    /** Builder for {@link SelectStatement}; {@link #projection(List)} defaults to {@code []}. */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String commandName() {
        return "SELECT";
    }

    /** True when the projection is the {@code "*"} form, meaning "all columns". */
    public boolean isStarProjection() {
        return projection.size() == 1 && "*".equals(projection.get(0));
    }

    public static final class Builder {
        private List<String> projection = List.of();
        private String table;
        private Expr where;

        private Builder() {}

        /** Projection items; pass {@code List.of("*")} for "all columns". */
        public Builder projection(List<String> projection) {
            this.projection = projection;
            return this;
        }

        public Builder table(String table) {
            this.table = table;
            return this;
        }

        public Builder where(Expr where) {
            this.where = where;
            return this;
        }

        public SelectStatement build() {
            return new SelectStatement(projection, table, where);
        }
    }
}
