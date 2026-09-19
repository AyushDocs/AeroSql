package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.exceptions.TableNotFoundException;
import personal.projects.sqlite.utils.ConsoleTable;

/**
 * A sophisticated SELECT command with pretty-printed output.
 */
public class SelectCommand implements Command {

    @Override
    public String getName() {
        return "SELECT";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        List<String> params = context.parameters();
        String tableName = null;
        for (int i = 0; i < params.size(); i++) {
            if ("FROM".equalsIgnoreCase(params.get(i)) && i + 1 < params.size()) {
                tableName = params.get(i + 1);
                break;
            }
        }

        if (tableName == null) {
            return CommandResult.FAILURE.output("Could not find table name. Syntax: SELECT * FROM <tableName>");
        }

        final String tblName = tableName;
        requireTableExists(context.reader(), tblName);

        List<BTreeReader.Row> schemaRows = context.reader().readTable(1);
        var tableEntry = schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0)) && tblName.equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElseThrow(() -> new TableNotFoundException(tblName));

        int rootPage = (int) (long) tableEntry.columns().get(3);
        String createSql = (String) tableEntry.columns().get(4);

        List<String> headers = extractHeaders(createSql);
        List<BTreeReader.Row> dataRows = context.reader().readTable(rootPage);

        if (dataRows.isEmpty()) {
            return CommandResult.SUCCESS.output("Empty set.");
        }

        ConsoleTable table = new ConsoleTable(headers);
        for (BTreeReader.Row row : dataRows) {
            List<Object> displayCols = new ArrayList<>();
            displayCols.add(row.rowId());
            displayCols.addAll(row.columns());
            table.addRow(displayCols);
        }

        return CommandResult.SUCCESS.output(table.format());
    }

    private static void requireTableExists(BTreeReader reader, String tableName) {
        boolean exists = reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
        if (!exists) throw new TableNotFoundException(tableName);
    }

    private List<String> extractHeaders(String sql) {
        List<String> headers = new ArrayList<>();
        headers.add("rowid");
        
        try {
            Pattern p = Pattern.compile("\\((.*)\\)", Pattern.DOTALL);
            Matcher m = p.matcher(sql);
            if (m.find()) {
                String columnDefs = m.group(1);
                String[] parts = columnDefs.split(",");
                for (String part : parts) {
                    headers.add(part.trim().split("\\s+")[0]);
                }
            }
        } catch (Exception e) {
            headers.add("data...");
        }
        return headers;
    }
}
