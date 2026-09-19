package personal.projects.sqlite.execution;

import personal.projects.sqlite.AeroSQL;

/**
 * Strategy interface for different database execution modes
 * (interactive console, piped input, single command).
 */
public interface ExecutionMode {
    void run(AeroSQL app);
}
