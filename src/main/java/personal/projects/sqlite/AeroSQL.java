package personal.projects.sqlite;

import personal.projects.sqlite.commands.*;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.exceptions.CommandNotFound;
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

        String[] tokens = inputLine.trim().split("\\s+");
        String firstToken = tokens[0];
        List<String> remainingTokens = new ArrayList<>(Arrays.asList(tokens).subList(1, tokens.length));

        run(firstToken, remainingTokens);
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
