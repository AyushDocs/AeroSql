package personal.projects.sqlite.commands;

import personal.projects.sqlite.parser.Statement;

public interface Command {
    String getName();
    CommandResult execute(CommandContext context);

    /**
     * Executes a statement parsed by {@link personal.projects.sqlite.parser.SqlParser}.
     *
     * <p>The default delegates to {@link #execute(CommandContext)}; commands that
     * support the parser override this to run their parsed form.
     */
    default CommandResult execute(CommandContext context, Statement statement) {
        return execute(context);
    }
}
