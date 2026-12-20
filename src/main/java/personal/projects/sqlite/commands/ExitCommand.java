package personal.projects.sqlite.commands;

public class ExitCommand implements Command {

    @Override
    public String getName() {
        return ".exit";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        return CommandResult.success("Goodbye!");
    }
}
