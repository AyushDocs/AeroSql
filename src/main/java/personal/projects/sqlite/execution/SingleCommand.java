package personal.projects.sqlite.execution;

import lombok.RequiredArgsConstructor;
import personal.projects.sqlite.AeroSQL;

@RequiredArgsConstructor
public class SingleCommand implements ExecutionMode {

    private final String[] commands;

    @Override
    public void run(AeroSQL app) {
        app.runCommand(String.join(" ", commands));
    }
}
