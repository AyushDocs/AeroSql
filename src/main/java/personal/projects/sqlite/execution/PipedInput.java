package personal.projects.sqlite.execution;

import personal.projects.sqlite.AeroSQL;

import java.util.Scanner;

/**
 * Non-interactive REPL fallback using Scanner (for piped stdin / no console).
 */
public class PipedInput implements ExecutionMode {

    @Override
    public void run(AeroSQL app) {
        Scanner scanner = new Scanner(System.in);
        while (true) {
            System.out.print("aerosql> ");
            if (!scanner.hasNextLine()) break;
            String line = scanner.nextLine().trim();
            if (line.isEmpty()) continue;
            if (line.equalsIgnoreCase(".exit") || line.equalsIgnoreCase(".quit")) break;
            for (String cmd : line.split(";")) {
                cmd = cmd.trim();
                if (!cmd.isEmpty()) {
                    try {
                        app.runCommand(cmd);
                    } catch (Exception e) {
                        System.err.println("Error: " + e.getMessage());
                    }
                }
            }
        }
    }
}
