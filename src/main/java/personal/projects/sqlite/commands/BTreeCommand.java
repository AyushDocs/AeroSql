package personal.projects.sqlite.commands;

import java.util.List;

import personal.projects.sqlite.entities.BTreeReader;

public class BTreeCommand implements Command {

    @Override
    public String getName() {
        return ".btree";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        List<String> parameters = context.parameters();
        if (parameters.size() > 1) {
            return CommandResult.failure("Usage: .btree [table]");
        }
        BTreeReader reader = context.reader();
        if (parameters.size() == 1) {
            String tableName = parameters.get(0);
            if (!TableSchema.exists(reader, tableName)) {
                return CommandResult.failure("no such table: " + tableName);
            }
            TableSchema schema = TableSchema.resolve(reader, tableName);
            return CommandResult.success(
                    tableName + " (root page " + schema.rootPage() + "):\n" + reader.describe(schema.rootPage()));
        }
        StringBuilder sb = new StringBuilder("sqlite_master (root page 1):\n").append(reader.describe(1));
        for (BTreeReader.Row row : reader.readTable(1)) {
            if (!"table".equals(row.columns().get(0))) {
                continue;
            }
            String tableName = (String) row.columns().get(1);
            int rootPage = (int) (long) row.columns().get(3);
            sb.append("\n\n").append(tableName).append(" (root page ").append(rootPage).append("):\n")
                    .append(reader.describe(rootPage));
        }
        return CommandResult.success(sb.toString().trim());
    }
}
