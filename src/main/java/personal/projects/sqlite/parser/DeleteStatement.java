package personal.projects.sqlite.parser;

public record DeleteStatement(String table, Expr where) implements Statement {

    @Override
    public String commandName() {
        return "DELETE";
    }
}
