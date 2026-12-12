package personal.projects.sqlite.parser;

import java.util.List;
import java.util.Objects;

import lombok.Builder;

@Builder
public record SelectStatement(List<String> projection, String table, Expr where, boolean distinct,
                              List<OrderItem> orderBy, Long limit, Long offset) implements Statement {

    public record OrderItem(String column, boolean descending) {}

    public SelectStatement {
        projection = projection == null ? List.of() : List.copyOf(projection);
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        Objects.requireNonNull(table, "table");
    }

    @Override
    public String commandName() {
        return "SELECT";
    }

    public boolean isStarProjection() {
        return projection.size() == 1 && "*".equals(projection.get(0));
    }
}
