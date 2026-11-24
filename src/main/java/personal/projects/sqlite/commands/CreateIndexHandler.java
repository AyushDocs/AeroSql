package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.exceptions.TableNotFoundException;
import personal.projects.sqlite.parser.CreateIndexStatement;

/**
 * Handles CREATE INDEX statements.
 */
public class CreateIndexHandler {

    private static final Pattern INDEX_PATTERN = Pattern.compile(
            "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)\\s+ON\\s+(\\w+)\\s*\\((.+)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public CommandResult execute(CommandContext context, String fullCommand) {
        Matcher m = INDEX_PATTERN.matcher(fullCommand);
        if (!m.find()) {
            return CommandResult.FAILURE.output("Invalid CREATE INDEX syntax. Use: CREATE INDEX <name> ON <table> (col, ...)");
        }

        boolean unique = m.group(1) != null;
        boolean ifNotExists = m.group(2) != null;
        String indexName = m.group(3);
        String tableName = m.group(4);
        List<String> columns = CreateTableHandler.parseColumnNames(m.group(5));
        if (columns.isEmpty()) {
            return CommandResult.FAILURE.output("CREATE INDEX requires at least one column.");
        }

        requireTableExists(context.reader(), tableName);

        if (indexExists(context.reader(), indexName)) {
            if (ifNotExists) return CommandResult.SUCCESS.output("Index " + indexName + " already exists (no-op).");
            return CommandResult.FAILURE.output("Index already exists: " + indexName);
        }

        String tableSql = findTableSql(context.reader(), tableName);
        List<String> tableColumns = extractTableColumns(tableSql);
        requireColumnsExist(tableColumns, columns, tableName);

        BTreeWriter writer = context.writer();
        int rootPage = writer.createIndexRoot();
        long rowId = writer.nextRowId(1);
        List<Object> schemaRecord = List.of("index", indexName, tableName, (long) rootPage, fullCommand);
        writer.insertRowWithId(1, rowId, schemaRecord);

        backfillIndex(context, writer, rootPage, tableName, columns);

        return CommandResult.SUCCESS.output((unique ? "UNIQUE index " : "Index ") + indexName + " created on " + tableName + ".");
    }

    /**
     * Executes a parsed {@link CreateIndexStatement} produced by
     * {@link personal.projects.sqlite.parser.SqlParser}.
     */
    public CommandResult execute(CommandContext context, CreateIndexStatement statement) {
        String tableName = statement.table();
        List<String> columns = statement.columns();
        if (columns.isEmpty()) {
            return CommandResult.FAILURE.output("CREATE INDEX requires at least one column.");
        }

        requireTableExists(context.reader(), tableName);

        if (indexExists(context.reader(), statement.name())) {
            if (statement.ifNotExists()) {
                return CommandResult.SUCCESS.output("Index " + statement.name() + " already exists (no-op).");
            }
            return CommandResult.FAILURE.output("Index already exists: " + statement.name());
        }

        String tableSql = findTableSql(context.reader(), tableName);
        List<String> tableColumns = extractTableColumns(tableSql);
        requireColumnsExist(tableColumns, columns, tableName);

        BTreeWriter writer = context.writer();
        int rootPage = writer.createIndexRoot();
        long rowId = writer.nextRowId(1);
        List<Object> schemaRecord = List.of("index", statement.name(), tableName, (long) rootPage, statement.toSql());
        writer.insertRowWithId(1, rowId, schemaRecord);

        backfillIndex(context, writer, rootPage, tableName, columns);

        return CommandResult.SUCCESS.output((statement.unique() ? "UNIQUE index " : "Index ")
                + statement.name() + " created on " + tableName + ".");
    }

    /**
     * Populates the freshly created index with every existing row of the table,
     * mirroring how SQLite builds an index over already-present data.
     */
    private void backfillIndex(CommandContext context, BTreeWriter writer, int rootPage, String tableName, List<String> columns) {
        String tableSql = findTableSql(context.reader(), tableName);
        List<String> tableColumns = extractTableColumns(tableSql);
        for (BTreeReader.Row row : context.reader().readTable((int) (long) findTableRootPage(context.reader(), tableName))) {
            List<Object> keyValues = new ArrayList<>();
            for (String col : columns) {
                int idx = columnIndex(tableColumns, col);
                keyValues.add(idx >= 0 && idx < row.columns().size() ? row.columns().get(idx) : null);
            }
            writer.insertIndexKey(rootPage, keyValues, row.rowId());
        }
    }

    private static long findTableRootPage(BTreeReader reader, String tableName) {
        return reader.readTable(1).stream()
                .filter(r -> "table".equals(r.columns().get(0)) && tableName.equalsIgnoreCase((String) r.columns().get(1)))
                .findFirst()
                .map(r -> (long) r.columns().get(3))
                .orElseThrow(() -> new TableNotFoundException(tableName));
    }

    private int columnIndex(List<String> columns, String col) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(col)) return i;
        }
        return -1;
    }

    private static void requireTableExists(BTreeReader reader, String tableName) {
        boolean exists = reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
        if (!exists) throw new TableNotFoundException(tableName);
    }

    private static void requireColumnsExist(List<String> tableColumns, List<String> requiredColumns, String tableName) {
        for (String col : requiredColumns) {
            boolean found = tableColumns.stream().anyMatch(c -> c.equalsIgnoreCase(col));
            if (!found) throw new IllegalArgumentException("Column not found: " + col + " (table " + tableName + ")");
        }
    }

    private static String findTableSql(BTreeReader reader, String tableName) {
        return reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)) && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .map(row -> (String) row.columns().get(4))
                .findFirst()
                .orElse(null);
    }

    private boolean indexExists(BTreeReader reader, String indexName) {
        return reader.readTable(1).stream()
                .filter(row -> "index".equals(row.columns().get(0)))
                .anyMatch(row -> indexName.equalsIgnoreCase((String) row.columns().get(1)));
    }

    private List<String> extractTableColumns(String createSql) {
        List<String> columns = new ArrayList<>();
        if (createSql == null) return columns;
        Matcher m = Pattern.compile("\\((.*)\\)", Pattern.DOTALL).matcher(createSql);
        if (m.find()) {
            for (String part : m.group(1).split(",")) {
                String[] tokens = part.trim().split("\\s+");
                if (tokens.length > 0) columns.add(tokens[0]);
            }
        }
        return columns;
    }
}
