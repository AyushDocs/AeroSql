package personal.projects.sqlite.commands;

import personal.projects.sqlite.parser.Statement;

public interface Command {
    String getName();
    CommandResult execute(CommandContext context);

    default CommandResult execute(CommandContext context, Statement statement) {
        return execute(context);
    }
}
