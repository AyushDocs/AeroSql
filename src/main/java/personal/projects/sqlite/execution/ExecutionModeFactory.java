package personal.projects.sqlite.execution;

import java.util.Arrays;

import lombok.experimental.UtilityClass;

@UtilityClass
public class ExecutionModeFactory {

    public static ExecutionMode create(String[] args) {
        if (args.length <= 1) {
            return (System.console() != null)
                    ? new InteractiveConsole()
                    : new PipedInput();
        }
        return new SingleCommand(Arrays.copyOfRange(args, 1, args.length));
    }
}
