package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.exceptions.TableNotFoundException;
import personal.projects.sqlite.parser.InsertStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

/**
 * Handles INSERT INTO statements.
 */
public class InsertCommand implements Command {

    @Override
    public String getName() {
        return "INSERT";
    }

    /**
     * Legacy entry point: parses the raw command line with {@link SqlParser} and
     * delegates to {@link #execute(CommandContext, Statement)}.
     */
    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof InsertStatement insert)) {
            return CommandResult.FAILURE.output("Invalid INSERT syntax. Use: INSERT INTO <table> (cols)? VALUES (values)");
        }
        return execute(context, insert);
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof InsertStatement insert) {
            return executeInsert(context, insert);
        }
        return execute(context);
    }

    private CommandResult executeInsert(CommandContext context, InsertStatement insert) {
        String tableName = insert.table();
        List<Object> values = new ArrayList<>(insert.values());

        requireTableExists(context.reader(), tableName);

        List<BTreeReader.Row> schemaRows = context.reader().readTable(1);
        BTreeReader.Row tableEntry = findTableEntry(schemaRows, tableName);

        int rootPage = (int) (long) tableEntry.columns().get(3);
        List<String> tableColumns = extractTableColumns((String) tableEntry.columns().get(4));

        // Align values with the table's declared column order.
        List<Object> orderedValues;
        if (!insert.columns().isEmpty()) {
            orderedValues = reorderByColumnList(insert.columns(), values, tableColumns);
        } else if (values.size() < tableColumns.size()) {
            List<Object> padded = new ArrayList<>(values);
            while (padded.size() < tableColumns.size()) padded.add(null);
            orderedValues = padded;
        } else if (values.size() > tableColumns.size()) {
            return CommandResult.FAILURE.output("Table " + tableName + " has " + tableColumns.size()
                    + " columns but " + values.size() + " values were supplied");
        } else {
            orderedValues = values;
        }

        BTreeWriter writer = context.writer();

        // Collect the indexes that must be kept in sync
        List<IndexInfo> indexes = resolveIndexes(schemaRows, tableName, tableColumns);

        // Assign the rowid up front so index entries can be written first.
        long rowId = writer.nextRowId(rootPage);
        for (IndexInfo index : indexes) {
            List<Object> keyValues = new ArrayList<>();
            for (String col : index.columns()) {
                Integer idx = columnIndex(tableColumns, col);
                if (idx == null || idx >= orderedValues.size()) {
                    return CommandResult.FAILURE.output("Cannot maintain index " + index.name()
                            + ": column '" + col + "' missing from INSERT.");
                }
                keyValues.add(orderedValues.get(idx));
            }
            if (index.unique() && writer.indexHasKeyPrefix(index.rootPage(), keyValues)) {
                return CommandResult.FAILURE.output("UNIQUE constraint failed: " + index.name());
            }
            writer.insertIndexKey(index.rootPage(), keyValues, rowId);
        }

        writer.insertRowWithId(rootPage, rowId, orderedValues);
        return CommandResult.SUCCESS.output("1 row inserted into " + tableName);
    }

    private static BTreeReader.Row findTableEntry(List<BTreeReader.Row> schemaRows, String tableName) {
        return schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0)) && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElseThrow(() -> new TableNotFoundException(tableName));
    }

    private static void requireTableExists(BTreeReader reader, String tableName) {
        boolean exists = reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
        if (!exists) throw new TableNotFoundException(tableName);
    }

    private record IndexInfo(String name, int rootPage, boolean unique, List<String> columns) {}

    private List<Object> reorderByColumnList(List<String> namedColumns, List<Object> values, List<String> tableColumns) {
        if (namedColumns.size() != values.size()) {
            throw new IllegalArgumentException("Column list has " + namedColumns.size()
                    + " names but " + values.size() + " values were supplied");
        }
        List<Object> ordered = new ArrayList<>();
        for (String col : tableColumns) {
            Integer idx = columnIndex(namedColumns, col);
            ordered.add(idx == null ? null : values.get(idx));
        }
        return ordered;
    }

    private List<IndexInfo> resolveIndexes(List<BTreeReader.Row> schemaRows, String tableName, List<String> tableColumns) {
        List<IndexInfo> indexes = new ArrayList<>();
        for (BTreeReader.Row row : schemaRows) {
            if (!"index".equals(row.columns().get(0))) continue;
            String tblName = (String) row.columns().get(2);
            if (!tableName.equalsIgnoreCase(tblName)) continue;
            String sql = (String) row.columns().get(4);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\w+\\s+ON\\s+\\w+\\s*\\((.+)\\)",
                    java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL).matcher(sql);
            if (!m.find()) {
                throw new IllegalStateException("Cannot parse CREATE INDEX statement: " + sql);
            }
            boolean unique = m.group(1) != null;
            List<String> columns = new ArrayList<>();
            for (String part : m.group(2).split(",")) {
                String col = part.trim();
                if (!col.matches("\\w+")) {
                    throw new IllegalStateException(
                            "Index " + row.columns().get(1) + " uses an expression; unsupported for INSERT.");
                }
                columns.add(col);
            }
            indexes.add(new IndexInfo((String) row.columns().get(1), (int) (long) row.columns().get(3), unique, columns));
        }
        return indexes;
    }

    private Integer columnIndex(List<String> tableColumns, String col) {
        for (int i = 0; i < tableColumns.size(); i++) {
            if (tableColumns.get(i).equalsIgnoreCase(col)) return i;
        }
        return null;
    }

    private List<String> extractTableColumns(String createSql) {
        List<String> columns = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\((.*)\\)", java.util.regex.Pattern.DOTALL).matcher(createSql);
        if (m.find()) {
            for (String part : m.group(1).split(",")) {
                String[] tokens = part.trim().split("\\s+");
                if (tokens.length > 0) columns.add(tokens[0]);
            }
        }
        return columns;
    }
}
