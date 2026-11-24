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

public class AeroSQL implements AutoCloseable {

    private final CommandRegistry registry = CommandRegistry.getInstance();
    private final Database database;
    private final String dbPath;
    public AeroSQL(String dbPath) throws IOException {
        this.dbPath = dbPath;
        this.database = Database.open(dbPath);
    }

    public Database database() {
        return database;
    }
    public String dbPath() {
        return this.dbPath;
    }
    /**
     * Entry point for a single command line (used by REPL).
     */
    public void runCommand(String inputLine) {
        if (inputLine == null || inputLine.trim().isEmpty()) return;

        List<Statement> statements = parseStatements(inputLine);
        if (!statements.isEmpty()) {
            statements.forEach(this::runStatement);
            return;
        }

        // Fallback for non-SQL input (e.g. dot commands such as ".tables").
        String[] tokens = inputLine.trim().split("\\s+");
        run(tokens[0], Arrays.asList(Arrays.copyOfRange(tokens, 1, tokens.length)));
    }

    /** Parses the input line with the SQL parser; returns an empty list when it is not SQL. */
    private List<Statement> parseStatements(String inputLine) {
        try {
            return SqlParser.parse(inputLine);
        } catch (SqlParseException e) {
            return List.of();
        }
    }

    private void runStatement(Statement statement) {
        try {
            CommandResult result = database.execute(statement);
            if (result.isSuccess()) {
                System.out.println(result.output());
            } else {
                System.err.println("Error: " + result.output());
            }
        } catch (Exception e) {
            // Mirror run(): report failures on stderr instead of letting a
            // TableNotFoundException escape and crash non-REPL entry points.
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

            if (result.isSuccess()) {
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
