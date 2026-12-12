package personal.projects.sqlite.commands;

import java.nio.file.Path;

import personal.projects.sqlite.recovery.DatabaseRecovery;

public class RecoverCommand implements Command {

    @Override
    public String getName() {
        return ".recover";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        String source = context.database().path();
        String target = context.parameters().isEmpty() ? source + ".recovered" : context.parameters().get(0);
        Path sourcePath = Path.of(source).toAbsolutePath().normalize();
        Path targetPath = Path.of(target).toAbsolutePath().normalize();
        if (sourcePath.equals(targetPath)) {
            return CommandResult.FAILURE.output(
                    "Refusing to overwrite the open database. Choose another output path.");
        }
        try {
            context.database().memoryMap.force();
            DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(sourcePath, targetPath);
            return CommandResult.SUCCESS.output("Recovered to " + targetPath + "\n" + report.summary());
        } catch (Exception e) {
            return CommandResult.FAILURE.output("Recovery failed: " + e.getMessage());
        }
    }
}
