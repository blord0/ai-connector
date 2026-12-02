package xyz.blord.connector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Runs everyone's commands in turns. All clients together share the time, so more of them do not mean more lag. */
final class CommandQueue {
    /** How much of a tick (50 ms) commands may use, so the server stays playable. */
    private static final long TICK_BUDGET_NANOS = 30_000_000;
    private static final long BATCH_SECONDS = 15;
    private static final long LAST_COMMAND_SECONDS = 60;

    private static final class Job {
        final List<String> commands;
        final Function<String, String> runner;
        final BooleanSupplier stillAllowed;
        final List<String> outputs = new ArrayList<>();
        final CompletableFuture<List<String>> result = new CompletableFuture<>();
        volatile boolean stop;

        Job(List<String> commands, Function<String, String> runner, BooleanSupplier stillAllowed) {
            this.commands = commands;
            this.runner = runner;
            this.stillAllowed = stillAllowed;
        }

        /** Whether there is nothing left to run. Then the result is set. */
        boolean finished() {
            if (outputs.size() < commands.size() && !stop && stillAllowed.getAsBoolean()) {
                return false;
            }
            result.complete(outputs);
            return true;
        }
    }

    private final ConcurrentLinkedQueue<Job> added = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<Job> turns = new ArrayDeque<>();

    /**
     * Waits until the commands ran and returns what each one printed. May stop early when it takes long.
     * Then the list is shorter, and the commands after it did not run.
     */
    List<String> run(List<String> commands, Function<String, String> runner, BooleanSupplier stillAllowed) throws Exception {
        Job job = new Job(commands, runner, stillAllowed);
        added.add(job);
        try {
            return job.result.get(BATCH_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            job.stop = true; // nothing new starts after this, so wait for the command that is running now
            return job.result.get(LAST_COMMAND_SECONDS, TimeUnit.SECONDS);
        } finally {
            job.stop = true;
        }
    }

    /** Called every tick on the main thread. Each client gets one command per turn. */
    void tick() {
        for (Job job = added.poll(); job != null; job = added.poll()) {
            turns.add(job);
        }
        turns.removeIf(Job::finished);
        long end = System.nanoTime() + TICK_BUDGET_NANOS;
        while (!turns.isEmpty()) {
            Job job = turns.poll();
            if (!job.finished()) {
                try {
                    job.outputs.add(job.runner.apply(job.commands.get(job.outputs.size())));
                    if (!job.finished()) {
                        turns.add(job);
                    }
                } catch (Throwable t) {
                    job.result.completeExceptionally(t);
                }
            }
            if (System.nanoTime() >= end) {
                return;
            }
        }
    }
}
