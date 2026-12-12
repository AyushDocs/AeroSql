package personal.projects.sqlite.parser;

import java.util.List;

public record CreateIndexStatement(String name, String table, List<String> columns,
                                  boolean unique, boolean ifNotExists) implements Statement {

    public CreateIndexStatement {
        columns = List.copyOf(columns);
    }

    @Override
    public String commandName() {
        return "CREATE";
    }

    public String toSql() {
        StringBuilder sb = new StringBuilder("CREATE ");
        if (unique) {
            sb.append("UNIQUE ");
        }
        return sb.append("INDEX ").append(name).append(" ON ").append(table)
                .append(" (").append(String.join(", ", columns)).append(")").toString();
    }
}
