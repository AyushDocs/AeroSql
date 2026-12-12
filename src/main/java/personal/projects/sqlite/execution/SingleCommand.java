package personal.projects.sqlite.execution;

import lombok.RequiredArgsConstructor;
import personal.projects.sqlite.AeroSQL;

@RequiredArgsConstructor
public class SingleCommand implements ExecutionMode {

    private final String[] commands;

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
