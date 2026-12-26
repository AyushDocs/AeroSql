package personal.projects.sqlite;

import personal.projects.sqlite.commands.*;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.exceptions.CommandNotFound;
import personal.projects.sqlite.parser.SqlParseException;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

import lombok.Getter;
import lombok.experimental.Accessors;

public class AeroSQL implements AutoCloseable {

    private final CommandRegistry registry = CommandRegistry.getInstance();
    @Getter
    @Accessors(fluent = true)
    private final Database database;
    @Getter
    @Accessors(fluent = true)
    private final String dbPath;

    /**
     * Cache of parsed SQL statements, keyed by the exact input text.
     * <p>
     * Avoids re-lexing and re-parsing the same SQL on repeated calls (e.g. a SELECT *
     * issued many times in a session). INSERT statements with different values are not
     * cache hits, so this does not change bulk-insert complexity; that is handled by the
     * nextRowId cache in TableBTree.
     */
    private final Map<String, List<Statement>> parseCache = new ConcurrentHashMap<>();

    public AeroSQL(String dbPath) throws IOException {
        this.dbPath = dbPath;
        this.database = Database.open(dbPath);
    }

    public void runCommand(String inputLine) {
        if (inputLine == null || inputLine.trim().isEmpty()) return;

        List<Statement> statements = parseStatements(inputLine);
        if (!statements.isEmpty()) {
            statements.forEach(this::runStatement);
            return;
        }

        String[] tokens = inputLine.trim().split("\\s+");
        run(tokens[0], Arrays.asList(Arrays.copyOfRange(tokens, 1, tokens.length)));
    }

    private List<Statement> parseStatements(String inputLine) {
        return parseCache.computeIfAbsent(inputLine, sql -> {
            try {
                return SqlParser.parse(sql);
            } catch (SqlParseException e) {
                return List.of();
            }
        });
    }

    private void runStatement(Statement statement) {
        try {
            CommandResult result = database.execute(statement);
            if (result.success()) {
                System.out.println(result.output());
            } else {
                System.err.println("Error: " + result.output());
            }
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
        }
    }

    public void run(String commandName, List<String> parameters) {
        String baseCommandName = commandName;
        List<String> actualParameters = new ArrayList<>(parameters);

        if (commandName.contains(" ")) {
            String[] parts = commandName.split("\\s+", 2);
            baseCommandName = parts[0];
            actualParameters.addAll(0, Arrays.asList(parts[1].split("\\s+")));
        }

        final String finalCommandName = baseCommandName;
        Command command = registry.get(finalCommandName)
                .orElseThrow(() -> new CommandNotFound("Unknown command: " + finalCommandName));

        try {
            CommandResult result = database.execute(command, actualParameters);

            if (result.success()) {
                System.out.println(result.output());
            } else {
                System.err.println("Error: " + result.output());
            }
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        database.close();
    }
}
