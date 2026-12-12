package personal.projects.sqlite.parser;

public record DropTableStatement(String table, boolean ifExists) implements Statement {

    @Override
    public String commandName() {
        return "DROP";
    }
}
