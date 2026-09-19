package personal.projects.sqlite.commands;

import java.util.List;
import java.util.Map;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;

/**
 * Encapsulates the environment in which a command runs.
 */
public class CommandContext {
    private final Database database;
    private final BTreeReader reader;
    private final BTreeWriter writer;
    private final List<String> parameters;
    private final Map<String, String> flags;

    public CommandContext(Database database, BTreeReader reader, BTreeWriter writer,
                          List<String> parameters, Map<String, String> flags) {
        this.database = database;
        this.reader = reader;
        this.writer = writer;
        this.parameters = parameters;
        this.flags = flags;
    }

    public Database database() {
        return database;
    }

    public BTreeReader reader() {
        return reader;
    }

    public BTreeWriter writer() {
        return writer;
    }

    public List<String> parameters() {
        return parameters;
    }

    public Map<String, String> flags() {
        return flags;
    }
}
