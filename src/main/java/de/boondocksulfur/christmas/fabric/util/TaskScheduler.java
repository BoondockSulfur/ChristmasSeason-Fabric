package de.boondocksulfur.christmas.fabric.util;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Tick-based scheduler driven by the server tick, plus a small worker pool for
 * blocking work (database, file I/O).
 *
 * <p>All sync tasks run on the server thread at the end of a tick. Tasks can be
 * scheduled from any thread; they are picked up on the next tick.
 */
public final class TaskScheduler {

    private static final int ASYNC_THREADS = 2;

    private final Queue<Task> incoming = new ConcurrentLinkedQueue<>();
    private final List<Task> tasks = new ArrayList<>();
    private final AtomicInteger threadCounter = new AtomicInteger();
    private ExecutorService async;
    private volatile long currentTick;

    /** Starts the worker pool. Called when the server starts. */
    public void start() {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "ChristmasSeason-Worker-" + threadCounter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        async = Executors.newFixedThreadPool(ASYNC_THREADS, factory);
    }

    /**
     * Cancels all sync tasks and waits up to {@code timeoutSeconds} for running
     * async work, so database writes are not cut off on shutdown.
     */
    public void shutdown(int timeoutSeconds) {
        incoming.clear();
        tasks.forEach(Task::cancel);
        tasks.clear();
        if (async == null) return;
        async.shutdown();
        try {
            if (!async.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                ChristmasSeasonMod.LOGGER.warn("Async tasks did not finish within {} s", timeoutSeconds);
                async.shutdownNow();
            }
        } catch (InterruptedException e) {
            async.shutdownNow();
            Thread.currentThread().interrupt();
        }
        async = null;
    }

    /** Runs all due tasks. Must be called once per server tick on the server thread. */
    public void tick(MinecraftServer server) {
        currentTick++;
        Task added;
        while ((added = incoming.poll()) != null) {
            tasks.add(added);
        }
        Iterator<Task> it = tasks.iterator();
        while (it.hasNext()) {
            Task task = it.next();
            if (task.cancelled) {
                it.remove();
                continue;
            }
            if (currentTick < task.nextRun) continue;
            try {
                task.action.run();
            } catch (Throwable t) {
                ChristmasSeasonMod.LOGGER.error("Error in scheduled task", t);
            }
            if (task.period > 0 && !task.cancelled) {
                task.nextRun = currentTick + task.period;
            } else {
                task.cancelled = true;
                it.remove();
            }
        }
    }

    /** Runs the action on the server thread during the next tick. */
    public Task runSync(Runnable action) {
        return runLater(0, action);
    }

    /** Runs the action once after {@code delayTicks} ticks. */
    public Task runLater(long delayTicks, Runnable action) {
        return schedule(delayTicks, 0, action);
    }

    /** Runs the action after {@code delayTicks} and then every {@code periodTicks}. */
    public Task runTimer(long delayTicks, long periodTicks, Runnable action) {
        if (periodTicks <= 0) throw new IllegalArgumentException("periodTicks must be positive");
        return schedule(delayTicks, periodTicks, action);
    }

    /** Runs blocking work on the worker pool. */
    public CompletableFuture<Void> runAsync(Runnable action) {
        return CompletableFuture.runAsync(wrap(action), executor());
    }

    /** Computes a value on the worker pool. */
    public <T> CompletableFuture<T> supplyAsync(Supplier<T> action) {
        return CompletableFuture.supplyAsync(action, executor());
    }

    /** Current tick count since the server started. */
    public long currentTick() {
        return currentTick;
    }

    private Task schedule(long delayTicks, long periodTicks, Runnable action) {
        // +1 because the task is moved into the active list during the next tick
        Task task = new Task(action, currentTick + Math.max(0, delayTicks) + 1, periodTicks);
        incoming.add(task);
        return task;
    }

    private ExecutorService executor() {
        ExecutorService executor = async;
        if (executor == null) throw new IllegalStateException("Scheduler is not running");
        return executor;
    }

    private static Runnable wrap(Runnable action) {
        return () -> {
            try {
                action.run();
            } catch (Throwable t) {
                ChristmasSeasonMod.LOGGER.error("Error in async task", t);
                throw t;
            }
        };
    }

    /** Handle of a scheduled sync task. */
    public static final class Task {
        private final Runnable action;
        private final long period;
        private volatile long nextRun;
        private volatile boolean cancelled;

        private Task(Runnable action, long nextRun, long period) {
            this.action = action;
            this.nextRun = nextRun;
            this.period = period;
        }

        public void cancel() {
            cancelled = true;
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }
}
