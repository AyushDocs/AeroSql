package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.parser.ColumnDef;
import personal.projects.sqlite.parser.CreateTableStatement;

public class CreateTableHandler {

    private static final Pattern TABLE_PATTERN = Pattern.compile(
            "CREATE\\s+TABLE\\s+(IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)\\s*\\((.+)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public CommandResult execute(CommandContext context, String fullCommand) {
        Matcher m = TABLE_PATTERN.matcher(fullCommand);
        if (!m.find()) {
            return CommandResult.FAILURE.output("Invalid CREATE TABLE syntax. Use: CREATE TABLE <name> (col type, ...)");
        }

        boolean ifNotExists = m.group(1) != null;
        String tableName = m.group(2);
        List<String> columnNames = parseColumnNames(m.group(3));
        if (columnNames.isEmpty()) {
            return CommandResult.FAILURE.output("CREATE TABLE requires at least one column.");
        }

        String existingSql = findTableSql(context.reader(), tableName);
        if (existingSql != null) {
            if (ifNotExists) return CommandResult.SUCCESS.output("Table " + tableName + " already exists (no-op).");
            return CommandResult.FAILURE.output("Table already exists: " + tableName);
        }

        BTreeWriter writer = context.writer();
        int rootPage = writer.createTableRoot();
        long rowId = writer.nextRowId(1);
        List<Object> schemaRecord = List.of("table", tableName, tableName, (long) rootPage, fullCommand);
        writer.insertRowWithId(1, rowId, schemaRecord);
        return CommandResult.SUCCESS.output("Table " + tableName + " created.");
    }

    /**
     * Executes a parsed {@link CreateTableStatement} produced by
     * {@link personal.projects.sqlite.parser.SqlParser}.
     */
    public CommandResult execute(CommandContext context, CreateTableStatement statement) {
        String tableName = statement.name();
        List<String> columnNames = new ArrayList<>();
        for (ColumnDef column : statement.columns()) {
            columnNames.add(column.name());
        }
        if (columnNames.isEmpty()) {
            return CommandResult.FAILURE.output("CREATE TABLE requires at least one column.");
        }

        String existingSql = findTableSql(context.reader(), tableName);
        if (existingSql != null) {
            if (statement.ifNotExists()) {
                return CommandResult.SUCCESS.output("Table " + tableName + " already exists (no-op).");
            }
            return CommandResult.FAILURE.output("Table already exists: " + tableName);
        }

        BTreeWriter writer = context.writer();
        int rootPage = writer.createTableRoot();
        long rowId = writer.nextRowId(1);
        List<Object> schemaRecord = List.of("table", tableName, tableName, (long) rootPage, statement.toSql());
        writer.insertRowWithId(1, rowId, schemaRecord);
        return CommandResult.SUCCESS.output("Table " + tableName + " created.");
    }

    private static String findTableSql(BTreeReader reader, String tableName) {
        return reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)) && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .map(row -> (String) row.columns().get(4))
                .findFirst()
                .orElse(null);
    }

    static List<String> parseColumnNames(String columnDefs) {
        List<String> names = new ArrayList<>();
        for (String part : columnDefs.split(",")) {
            String[] tokens = part.trim().split("\\s+");
            if (tokens.length > 0 && tokens[0].matches("\\w+")) {
                names.add(tokens[0]);
            }
        }
        return names;
    }
}
