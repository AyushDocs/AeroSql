package personal.projects.sqlite.execution;

import personal.projects.sqlite.AeroSQL;

import java.io.Console;

/**
 * Interactive console REPL using System.console().
 */
public class InteractiveConsole implements ExecutionMode {

    private static final String RESET = "\u001B[0m";
    private static final String GREEN = "\u001B[32m";
    private static final String BLUE = "\u001B[34m";

    @Override
    public void run(AeroSQL app) {
        System.out.println(GREEN + "Welcome to AeroSQL Engine (v1.0)" + RESET);
        System.out.println("Connected to: " + BLUE + app.dbPath() + RESET);
        System.out.println("Type SQL or commands. Press " + GREEN + "Ctrl+D" + RESET + " to exit.");
        System.out.println();

        Console console = System.console();
        while (true) {
            String line = console.readLine("aerosql> ");
            if (line == null) {
                System.out.println("\nGoodbye!");
                break;
            }

            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equalsIgnoreCase(".exit") || line.equalsIgnoreCase(".quit")) {
                break;
            }

            try {
                app.runCommand(line);
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
            }
        }
    }
}
