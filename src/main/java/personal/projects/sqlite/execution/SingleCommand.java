package personal.projects.sqlite.execution;

import personal.projects.sqlite.AeroSQL;

/**
 * Single/batch command execution from CLI arguments.
 */
public class SingleCommand implements ExecutionMode {

    private final String[] commands;

    public SingleCommand(String[] commands) {
        this.commands = commands;
    }

    @Override
    public void run(AeroSQL app) {
        String input = String.join(" ", commands);
        for (String cmd : input.split(";")) {
            cmd = cmd.trim();
            if (!cmd.isEmpty()) {
                app.runCommand(cmd);
            }
        }
    }
}
