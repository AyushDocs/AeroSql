package personal.projects.sqlite.commands;

import lombok.Getter;
import lombok.experimental.Accessors;

public enum CommandResult {
    SUCCESS, FAILURE;

    @Getter
    @Accessors(fluent = true)
    private String output;

    public CommandResult output(String output) {
        this.output = output;
        return this;
    }

    public boolean isSuccess() {
        return this == SUCCESS;
    }

    @Override
    public String toString() {
        return output;
    }
}
