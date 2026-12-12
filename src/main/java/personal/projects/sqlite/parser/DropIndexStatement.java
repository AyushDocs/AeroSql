package personal.projects.sqlite.parser;

public record DropIndexStatement(String name, boolean ifExists) implements Statement {

    @Override
    public String commandName() {
        return "DROP";
    }
}
