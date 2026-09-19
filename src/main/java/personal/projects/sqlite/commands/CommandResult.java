package personal.projects.sqlite.commands;

/**
 * Enum-based command result: SUCCESS or FAILURE, each carrying an output string.
 * Use {@code CommandResult.SUCCESS.output("msg")} to create results.
 */
public enum CommandResult {
    SUCCESS, FAILURE;

    private String output;

    public CommandResult output(String output) {
        this.output = output;
        return this;
    }

    public String output() {
        return output;
    }

    public boolean isSuccess() {
        return this == SUCCESS;
    }

    @Override
    public String toString() {
        return output;
    }
}
