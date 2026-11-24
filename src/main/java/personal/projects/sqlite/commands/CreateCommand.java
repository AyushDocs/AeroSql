package personal.projects.sqlite.commands;

import personal.projects.sqlite.parser.CreateIndexStatement;
import personal.projects.sqlite.parser.CreateTableStatement;
import personal.projects.sqlite.parser.Statement;

/**
 * Handles CREATE TABLE and CREATE INDEX statements via factory delegation.
 */
public class CreateCommand implements Command {

    private final CreateTableHandler tableHandler = new CreateTableHandler();
    private final CreateIndexHandler indexHandler = new CreateIndexHandler();
    private final String TABLE_REGEX = "(?is)CREATE\\s+TABLE.*";
    private final String INDEX_REGEX = "(?is)CREATE\\s+(UNIQUE\\s+)?INDEX.*";

    @Override
    public String getName() {
        return "CREATE";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        String fullCommand = "CREATE " + String.join(" ", context.parameters());
        try {
            if (fullCommand.matches(TABLE_REGEX))
                return tableHandler.execute(context, fullCommand);
            else if (fullCommand.matches(INDEX_REGEX))
                return indexHandler.execute(context, fullCommand);
            return CommandResult.FAILURE.output("Unsupported CREATE statement. Use CREATE TABLE or CREATE INDEX.");
        } catch (Exception e) {
            return CommandResult.FAILURE.output(e.getMessage());
        }
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof CreateTableStatement tableStatement) {
            return tableHandler.execute(context, tableStatement);
        }
        if (statement instanceof CreateIndexStatement indexStatement) {
            return indexHandler.execute(context, indexStatement);
        }
        return execute(context);
    }
}
