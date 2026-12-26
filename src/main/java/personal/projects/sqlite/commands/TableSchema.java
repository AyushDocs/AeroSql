package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.exceptions.TableNotFoundException;

public record TableSchema(String name, int rootPage, List<String> columns, List<Index> indexes) {

    public record Index(String name, int rootPage, boolean unique, List<String> columns) {}

    private static final Pattern COLUMN_LIST = Pattern.compile("\\((.*)\\)", Pattern.DOTALL);
    private static final Pattern INDEX_SQL = Pattern.compile(
            "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\w+\\s+ON\\s+\\w+\\s*\\((.+)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public static TableSchema resolve(BTreeReader reader, String tableName) {
        List<BTreeReader.Row> schemaRows = reader.readTable(1);
        BTreeReader.Row entry = schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0))
                        && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElse(null);
        if (entry == null) {
            boolean isView = schemaRows.stream().anyMatch(row -> "view".equals(row.columns().get(0))
                    && tableName.equalsIgnoreCase((String) row.columns().get(1)));
            if (isView) {
                throw new personal.projects.sqlite.exceptions.UnsupportedFeatureException(
                        "views are not supported (object " + tableName + " is a view)");
            }
            throw new TableNotFoundException(tableName, schemaRows.isEmpty());
        }
        int rootPage = (int) (long) entry.columns().get(3);
        String createSql = (String) entry.columns().get(4);
        String upper = createSql == null ? "" : createSql.toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("GENERATED")) {
            throw new personal.projects.sqlite.exceptions.UnsupportedFeatureException(
                    "generated columns are not supported (table " + tableName + ")");
        }
        List<String> columns = parseTableColumns(createSql);
        return new TableSchema(tableName, rootPage, columns, resolveIndexes(schemaRows, tableName));
    }

    public static boolean exists(BTreeReader reader, String tableName) {
        return reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
    }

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

    static List<Index> resolveIndexes(List<BTreeReader.Row> schemaRows, String tableName) {
        List<Index> indexes = new ArrayList<>();
        for (BTreeReader.Row row : schemaRows) {
            if (!"index".equals(row.columns().get(0))) continue;
            if (!tableName.equalsIgnoreCase((String) row.columns().get(2))) continue;
            Object sqlObj = row.columns().get(4);
            if (!(sqlObj instanceof String sql)) {
                // auto-index (NULL sql) or non-text: not usable, not corruption
                continue;
            }
            Matcher m = INDEX_SQL.matcher(sql);
            if (!m.find()) {
                // unsupported index form (expression/partial/etc.) - skip, do not mislabel as corruption
                continue;
            }
            boolean unique = m.group(1) != null;
            List<String> indexColumns = new ArrayList<>();
            boolean supported = true;
            for (String part : m.group(2).split(",")) {
                String col = part.trim();
                if (!col.matches("\\w+")) {
                    supported = false; // expression index
                    break;
                }
                indexColumns.add(col);
            }
            if (!supported || indexColumns.isEmpty()) {
                continue;
            }
            indexes.add(new Index((String) row.columns().get(1),
                    (int) (long) row.columns().get(3), unique, indexColumns));
        }
        return indexes;
    }
}
