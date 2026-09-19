package personal.projects.sqlite.commands;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

public final class CommandRegistry {
    private static final CommandRegistry INSTANCE = new CommandRegistry();
    private final Map<String, Command> commands;

    private CommandRegistry() {
        Map<String, Command> map = new HashMap<>();
        ServiceLoader<Command> loader = ServiceLoader.load(Command.class);
        for (Command cmd : loader)
            map.put(cmd.getName().toLowerCase(), cmd);
        commands = Collections.unmodifiableMap(map);
    }

    public static CommandRegistry getInstance() {
        return INSTANCE;
    }

    public Optional<Command> get(String name) {
        return Optional.ofNullable(commands.get(name.toLowerCase()));
    }

    public Map<String, Command> getCommands() {
        return commands;
    }
}
