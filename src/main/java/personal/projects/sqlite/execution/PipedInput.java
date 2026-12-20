package personal.projects.sqlite.execution;

import personal.projects.sqlite.AeroSQL;

import java.util.Scanner;

public class PipedInput implements ExecutionMode {

    @Override
    public void run(AeroSQL app) {
        try (Scanner scanner = new Scanner(System.in)) {
            while (scanner.hasNextLine()) {
                String line = scanner.nextLine().trim();
                if (line.isEmpty()) continue;
                if (line.equalsIgnoreCase(".exit") || line.equalsIgnoreCase(".quit")) break;
                try {
                    app.runCommand(line);
                } catch (Exception e) {
                    System.err.println("Error: " + e.getMessage());
                }
            }
        }
    }
}
