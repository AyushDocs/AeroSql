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
 * @param distinct   true for {@code SELECT DISTINCT}: only distinct result rows are returned
 * @param orderBy    {@code ORDER BY} items in key order, empty when absent
 * @param limit      maximum number of rows to return, or {@code null} for no limit
 * @param offset     number of leading matched rows to skip, or {@code null} for none
 */
public record SelectStatement(List<String> projection, String table, Expr where, boolean distinct,
                              List<OrderItem> orderBy, Long limit, Long offset) implements Statement {

    /** One {@code ORDER BY} key: a column name (or {@code rowid}) and its direction. */
    public record OrderItem(String column, boolean descending) {}

    public SelectStatement {
        projection = projection == null ? List.of() : List.copyOf(projection);
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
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
        private boolean distinct;
        private List<OrderItem> orderBy = List.of();
        private Long limit;
        private Long offset;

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

        public Builder distinct(boolean distinct) {
            this.distinct = distinct;
            return this;
        }

        public Builder orderBy(List<OrderItem> orderBy) {
            this.orderBy = orderBy;
            return this;
        }

        public Builder limit(Long limit) {
            this.limit = limit;
            return this;
        }

        public Builder offset(Long offset) {
            this.offset = offset;
            return this;
        }

        public SelectStatement build() {
            return new SelectStatement(projection, table, where, distinct, orderBy, limit, offset);
        }
    }
}
