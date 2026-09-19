package personal.projects.sqlite;

import personal.projects.sqlite.execution.ExecutionModeFactory;

public class Main {

    public static void main(String[] args) {
        if (args.length < 1)
            System.exit(1);

        String dbPath = args[0];

        try (AeroSQL app = new AeroSQL(dbPath)) {
            ExecutionModeFactory.create(args).run(app);
        } catch (Exception e) {
            System.err.println("Execution failed: " + e.getMessage());
        }
    }
}
