package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.exceptions.TableNotFoundException;

/**
 * Metadata resolved from sqlite_master (page 1) for one table: its b-tree root
 * page, declared columns, and every index defined on it. Shared by the commands
 * that read or modify table data (INSERT, SELECT, UPDATE, DELETE, DROP).
 */
public record TableSchema(String name, int rootPage, List<String> columns, List<Index> indexes) {

    /** An index defined on the table, as recorded in sqlite_master. */
    public record Index(String name, int rootPage, boolean unique, List<String> columns) {}

    private static final Pattern COLUMN_LIST = Pattern.compile("\\((.*)\\)", Pattern.DOTALL);
    private static final Pattern INDEX_SQL = Pattern.compile(
            "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\w+\\s+ON\\s+\\w+\\s*\\((.+)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Resolves {@code tableName} in sqlite_master.
     *
     * @throws TableNotFoundException when no such table exists
     */
    public static TableSchema resolve(BTreeReader reader, String tableName) {
        List<BTreeReader.Row> schemaRows = reader.readTable(1);
        BTreeReader.Row entry = schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0))
                        && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElseThrow(() -> new TableNotFoundException(tableName));
        int rootPage = (int) (long) entry.columns().get(3);
        List<String> columns = parseTableColumns((String) entry.columns().get(4));
        return new TableSchema(tableName, rootPage, columns, resolveIndexes(schemaRows, tableName));
    }

    /** True when a table entry exists in sqlite_master. */
    public static boolean exists(BTreeReader reader, String tableName) {
        return reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
    }

    /** Extracts the declared column names from a stored {@code CREATE TABLE} statement. */
    static List<String> parseTableColumns(String createSql) {
        List<String> columns = new ArrayList<>();
        Matcher m = COLUMN_LIST.matcher(createSql);
        if (m.find()) {
            for (String part : CreateTableHandler.parseColumnNames(m.group(1))) {
                columns.add(part);
            }
        }
        return columns;
    }

    /** Collects the index entries in sqlite_master that belong to {@code tableName}. */
    static List<Index> resolveIndexes(List<BTreeReader.Row> schemaRows, String tableName) {
        List<Index> indexes = new ArrayList<>();
        for (BTreeReader.Row row : schemaRows) {
            if (!"index".equals(row.columns().get(0))) continue;
            if (!tableName.equalsIgnoreCase((String) row.columns().get(2))) continue;
            Matcher m = INDEX_SQL.matcher((String) row.columns().get(4));
            if (!m.find()) {
                throw new IllegalStateException("Cannot parse CREATE INDEX statement: " + row.columns().get(4));
            }
            boolean unique = m.group(1) != null;
            List<String> indexColumns = new ArrayList<>();
            for (String part : m.group(2).split(",")) {
                String col = part.trim();
                if (!col.matches("\\w+")) {
                    throw new IllegalStateException("Index " + row.columns().get(1)
                            + " uses an expression; unsupported.");
                }
                indexColumns.add(col);
            }
            indexes.add(new Index((String) row.columns().get(1),
                    (int) (long) row.columns().get(3), unique, indexColumns));
        }
        return indexes;
    }
}
