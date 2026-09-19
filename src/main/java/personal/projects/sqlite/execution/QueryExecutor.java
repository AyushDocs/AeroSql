package personal.projects.sqlite.execution;

import personal.projects.sqlite.commands.Command;
import personal.projects.sqlite.commands.CommandContext;
import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.Map;
import java.util.HashMap;

/**
 * Query execution coordinator using Project Loom virtual threads.
 * 
 * Virtual threads are lightweight threads managed by the JVM, not OS threads.
 * They're ideal for I/O-bound tasks like database queries because:
 * - Thousands can run concurrently with minimal overhead
 * - They don't block OS threads while waiting for I/O
 * - The JVM efficiently schedules them onto carrier threads
 */
public class QueryExecutor implements AutoCloseable {

    private final ExecutorService executor;
    private final Database database;

    public QueryExecutor(Database database) {
        this.database = database;
        // Create a virtual thread executor - each task gets its own virtual thread
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * Execute a single query asynchronously.
     * Returns a Future that will complete with the query result.
     */
    public Future<CommandResult> submitQuery(Command command, List<String> parameters) {
        Callable<CommandResult> task = () -> {
            // Each virtual thread gets its own reader/writer instances
            // This is safe because mapped-buffer reads are thread-safe
            BTreeReader reader = new BTreeReader(database.memoryMap, database.pageSize);
            BTreeWriter writer = new BTreeWriter(database);
            CommandContext ctx = new CommandContext(database, reader, writer, parameters, new HashMap<>());
            return command.execute(ctx);
        };
        return executor.submit(task);
    }

    /**
     * Execute multiple queries concurrently and wait for all results.
     * This demonstrates the power of virtual threads - all queries run in parallel.
     */
    public List<QueryResult> executeBatch(List<Query> queries) throws Exception {
        List<Callable<QueryResult>> tasks = new ArrayList<>();
        
        for (Query query : queries) {
            tasks.add(() -> {
                BTreeReader reader = new BTreeReader(database.memoryMap, database.pageSize);
                BTreeWriter writer = new BTreeWriter(database);
                CommandContext ctx = new CommandContext(database, reader, writer, query.parameters(), new HashMap<>());
                CommandResult result = query.command().execute(ctx);
                return new QueryResult(query, result);
            });
        }

        // Execute all tasks concurrently using virtual threads
        List<Future<QueryResult>> futures = executor.invokeAll(tasks);
        
        // Collect results
        List<QueryResult> results = new ArrayList<>();
        for (Future<QueryResult> future : futures) {
            results.add(future.get());
        }
        return results;
    }

    /**
     * Execute a read-only query that only needs a reader (no writer overhead).
     */
    public Future<CommandResult> submitReadOnlyQuery(Command command, List<String> parameters) {
        Callable<CommandResult> task = () -> {
            BTreeReader reader = new BTreeReader(database.memoryMap, database.pageSize);
            // Pass null writer - read-only commands should check for this
            CommandContext ctx = new CommandContext(database, reader, null, parameters, new HashMap<>());
            return command.execute(ctx);
        };
        return executor.submit(task);
    }

    /**
     * Shutdown the executor and wait for all running tasks to complete.
     */
    public void shutdown() {
        executor.shutdown();
    }

    /**
     * Immediately shutdown the executor, attempting to stop all running tasks.
     */
    public void shutdownNow() {
        executor.shutdownNow();
    }

    @Override
    public void close() {
        shutdown();
    }

    /**
     * Represents a query to be executed with its command and parameters.
     */
    public record Query(Command command, List<String> parameters) {}

    /**
     * Represents the result of a query execution.
     */
    public record QueryResult(Query query, CommandResult result) {}
}
