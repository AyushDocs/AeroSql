package personal.projects.sqlite.commands;

public record CommandResult(boolean success, String output) {

    public CommandResult {
        if (output == null) {
            output = "";
        }
    }

    public static CommandResult success(String output) {
        return new CommandResult(true, output);
    }

    public static CommandResult failure(String output) {
        return new CommandResult(false, output);
    }

    @Override
    public String toString() {
        return output;
    }
}
