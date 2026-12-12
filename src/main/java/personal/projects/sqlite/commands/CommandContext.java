package personal.projects.sqlite.commands;

import java.util.List;
import java.util.Map;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;

@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor
public class CommandContext {
    private final Database database;
    private final BTreeReader reader;
    private final BTreeWriter writer;
    private final List<String> parameters;
    private final Map<String, String> flags;
}
