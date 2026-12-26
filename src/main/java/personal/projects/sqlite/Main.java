package personal.projects.sqlite;

import java.nio.file.Path;

import personal.projects.sqlite.execution.ExecutionModeFactory;
import personal.projects.sqlite.recovery.DatabaseRecovery;

public class Main {

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("Usage: aerosql <database> [command...]");
            System.err.println("       aerosql --recover <database> [output]");
            System.exit(1);
        }

        if ("--recover".equals(args[0]) || "recover".equalsIgnoreCase(args[0])) {
            recover(args);
            return;
        }

        String dbPath = args[0];

        try (AeroSQL app = new AeroSQL(dbPath)) {
            ExecutionModeFactory.create(args).run(app);
        } catch (Exception e) {
            System.err.println("Execution failed: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void recover(String[] args) {
        if (args.length < 2) {
            System.err.println("Usage: aerosql --recover <database> [output]");
            System.exit(1);
        }
        Path source = Path.of(args[1]);
        boolean explicitOutput = args.length > 2;
        Path target = explicitOutput ? Path.of(args[2]) : Path.of(source.toString() + ".recovered");
        try {
            DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(source, target);
            if (report.healthy()) {
                if (explicitOutput) {
                    java.nio.file.Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    System.out.println("Database is not damaged; wrote byte-identical copy: " + target);
                } else {
                    System.out.println("Database is not damaged; no recovery file written: " + source);
                }
                System.out.println(report.summary());
            } else {
                System.out.println("Recovered " + source + " -> " + target);
                System.out.println(report.summary());
            }
        } catch (Exception e) {
            System.err.println("Recovery failed: " + e.getMessage());
            System.exit(1);
        }
    }
}
