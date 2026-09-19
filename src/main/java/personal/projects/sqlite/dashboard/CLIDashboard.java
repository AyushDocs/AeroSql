package personal.projects.sqlite.dashboard;

import personal.projects.sqlite.entities.Database;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Terminal-based dashboard (TUI) for monitoring AeroSQL engine performance.
 * 
 * Displays real-time metrics including:
 * - Query statistics (count, avg time, throughput)
 * - Memory usage and cache performance
 * - Virtual thread telemetry
 * - Page access patterns
 */
public class CLIDashboard implements AutoCloseable {

    // Metrics
    private final AtomicLong totalQueries = new AtomicLong(0);
    private final AtomicLong totalQueryTimeNs = new AtomicLong(0);
    private final AtomicLong failedQueries = new AtomicLong(0);
    private final Map<String, AtomicLong> commandCounts = new ConcurrentHashMap<>();
    
    // Memory metrics
    private long memoryMappedBytes = 0;
    private int pageCount = 0;
    private int pageSize = 0;
    
    // Thread metrics
    private final AtomicLong activeVirtualThreads = new AtomicLong(0);
    private final AtomicLong peakVirtualThreads = new AtomicLong(0);
    
    // Display
    private final StringBuilder logBuffer = new StringBuilder();
    private static final int MAX_LOG_LINES = 20;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    
    private volatile boolean running = false;
    private Thread displayThread;

    public CLIDashboard() {
        // Initialize with default values
    }

    /**
     * Start the dashboard display.
     */
    public void start() {
        running = true;
        displayThread = Thread.startVirtualThread(this::displayLoop);
        log("Dashboard started");
    }

    /**
     * Stop the dashboard display.
     */
    public void stop() {
        running = false;
        if (displayThread != null) {
            displayThread.interrupt();
        }
    }

    /**
     * Record a query execution.
     */
    public void recordQuery(String command, long durationNs, boolean success) {
        totalQueries.incrementAndGet();
        totalQueryTimeNs.addAndGet(durationNs);
        
        if (!success) {
            failedQueries.incrementAndGet();
        }
        
        commandCounts.computeIfAbsent(command, k -> new AtomicLong(0)).incrementAndGet();
    }

    /**
     * Record virtual thread activity.
     */
    public void recordVirtualThread(boolean active) {
        if (active) {
            long current = activeVirtualThreads.incrementAndGet();
            peakVirtualThreads.updateAndGet(peak -> Math.max(peak, current));
        } else {
            activeVirtualThreads.decrementAndGet();
        }
    }

    /**
     * Update memory metrics from database.
     */
    public void updateMemoryMetrics(Database db) {
        if (db != null) {
            memoryMappedBytes = db.memoryMap.capacity();
            pageCount = db.pageCount;
            pageSize = db.pageSize;
        }
    }

    /**
     * Log a message to the dashboard.
     */
    public void log(String message) {
        String timestamp = LocalDateTime.now().format(TIME_FORMAT);
        synchronized (logBuffer) {
            logBuffer.append(String.format("[%s] %s%n", timestamp, message));
            // Keep only last N lines
            String[] lines = logBuffer.toString().split("\n");
            if (lines.length > MAX_LOG_LINES) {
                logBuffer.setLength(0);
                for (int i = lines.length - MAX_LOG_LINES; i < lines.length; i++) {
                    logBuffer.append(lines[i]).append("\n");
                }
            }
        }
    }

    /**
     * Display loop that refreshes the dashboard.
     */
    private void displayLoop() {
        while (running) {
            try {
                clearScreen();
                renderDashboard();
                Thread.sleep(500); // Refresh every 500ms
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log("Display error: " + e.getMessage());
            }
        }
    }

    /**
     * Render the dashboard.
     */
    private void renderDashboard() {
        StringBuilder sb = new StringBuilder();
        
        // Header
        sb.append("╔══════════════════════════════════════════════════════════════╗\n");
        sb.append("║                    AeroSQL Dashboard                        ║\n");
        sb.append("╚══════════════════════════════════════════════════════════════╝\n\n");

        // Query Statistics
        long queries = totalQueries.get();
        long totalTime = totalQueryTimeNs.get();
        long avgTimeUs = queries > 0 ? totalTime / queries / 1000 : 0;
        long failed = failedQueries.get();
        double successRate = queries > 0 ? (double) (queries - failed) / queries * 100 : 100;

        sb.append("┌─ Query Statistics ──────────────────────────────────────────┐\n");
        sb.append(String.format("│ Total Queries:  %,15d                              │\n", queries));
        sb.append(String.format("│ Failed:         %,15d                              │\n", failed));
        sb.append(String.format("│ Success Rate:   %,14.1f%%                              │\n", successRate));
        sb.append(String.format("│ Avg Query Time: %,12d μs                              │\n", avgTimeUs));
        sb.append(String.format("│ Throughput:     %,12.1f q/s                             │\n", 
            queries > 0 ? queries * 1000.0 / totalTime * 1_000_000 : 0));
        sb.append("└───────────────────────────────────────────────────────────┘\n\n");

        // Memory Metrics
        sb.append("┌─ Memory Metrics ───────────────────────────────────────────┐\n");
        sb.append(String.format("│ Mapped Memory:  %,12d bytes                        │\n", memoryMappedBytes));
        sb.append(String.format("│ Pages:          %,12d                                │\n", pageCount));
        sb.append(String.format("│ Page Size:      %,12d bytes                        │\n", pageSize));
        sb.append(String.format("│ Total Data:     %,12.2f MB                           │\n", 
            (double) pageCount * pageSize / 1024 / 1024));
        sb.append("└───────────────────────────────────────────────────────────┘\n\n");

        // Virtual Thread Telemetry
        sb.append("┌─ Virtual Thread Telemetry ─────────────────────────────────┐\n");
        sb.append(String.format("│ Active:         %,12d                                │\n", activeVirtualThreads.get()));
        sb.append(String.format("│ Peak:           %,12d                                │\n", peakVirtualThreads.get()));
        sb.append("└───────────────────────────────────────────────────────────┘\n\n");

        // Command Distribution
        sb.append("┌─ Command Distribution ─────────────────────────────────────┐\n");
        commandCounts.entrySet().stream()
            .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
            .limit(5)
            .forEach(entry -> sb.append(String.format("│ %-20s %,10d                    │\n", 
                entry.getKey(), entry.getValue().get())));
        if (commandCounts.isEmpty()) {
            sb.append("│ No queries recorded yet                                    │\n");
        }
        sb.append("└───────────────────────────────────────────────────────────┘\n\n");

        // Log
        sb.append("┌─ Activity Log ────────────────────────────────────────────┐\n");
        synchronized (logBuffer) {
            String[] lines = logBuffer.toString().split("\n");
            for (String line : lines) {
                if (!line.trim().isEmpty()) {
                    sb.append(String.format("│ %-58s│\n", truncate(line, 58)));
                }
            }
        }
        sb.append("└───────────────────────────────────────────────────────────┘\n");

        // Footer
        sb.append("\nPress Ctrl+C to exit\n");

        System.out.print(sb.toString());
    }

    private void clearScreen() {
        System.out.print("\033[2J\033[H");
        System.out.flush();
    }

    private String truncate(String s, int maxLen) {
        if (s.length() <= maxLen) return s;
        return s.substring(0, maxLen - 3) + "...";
    }

    /**
     * Get a snapshot of current metrics.
     */
    public DashboardSnapshot getSnapshot() {
        // Convert AtomicLong values to Long for the snapshot
        Map<String, Long> countsMap = new java.util.HashMap<>();
        commandCounts.forEach((k, v) -> countsMap.put(k, v.get()));
        
        return new DashboardSnapshot(
            totalQueries.get(),
            totalQueryTimeNs.get(),
            failedQueries.get(),
            memoryMappedBytes,
            pageCount,
            pageSize,
            activeVirtualThreads.get(),
            peakVirtualThreads.get(),
            Map.copyOf(countsMap)
        );
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Snapshot of dashboard metrics.
     */
    public record DashboardSnapshot(
        long totalQueries,
        long totalQueryTimeNs,
        long failedQueries,
        long memoryMappedBytes,
        int pageCount,
        int pageSize,
        long activeVirtualThreads,
        long peakVirtualThreads,
        Map<String, Long> commandCounts
    ) {}
}
