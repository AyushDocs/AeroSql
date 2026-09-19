package personal.projects.sqlite.execution;

import java.util.Arrays;

public final class ExecutionModeFactory {

    private ExecutionModeFactory() {}

    public static ExecutionMode create(String[] args) {
        if (args.length <= 1) {
            return (System.console() != null)
                    ? new InteractiveConsole()
                    : new PipedInput();
        }
        return new SingleCommand(Arrays.copyOfRange(args, 1, args.length));
    }
}
