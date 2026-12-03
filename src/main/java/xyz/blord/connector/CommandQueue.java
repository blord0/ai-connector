package xyz.blord.connector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Runs everyone's work in turns. All clients together share the time, so more of them do not mean more lag. */
final class CommandQueue {
    /** How much of a tick (50 ms) the work may use, so the server stays playable. */
    private static final long TICK_BUDGET_NANOS = 30_000_000;
    private static final long BATCH_SECONDS = 15;
    private static final long LAST_STEP_SECONDS = 60;

    private static final class Job<T> {
        final String client;
        final List<? extends Callable<T>> steps;
        final BooleanSupplier stillAllowed;
        final List<T> outputs = new ArrayList<>();
        final CompletableFuture<List<T>> result = new CompletableFuture<>();
        volatile boolean stop;

        Job(String client, List<? extends Callable<T>> steps, BooleanSupplier stillAllowed) {
            this.client = client;
            this.steps = steps;
            this.stillAllowed = stillAllowed;
        }

        /** Whether there is nothing left to run. Then the result is set. */
        boolean finished() {
            if (!result.isDone() && outputs.size() < steps.size() && !stop && stillAllowed.getAsBoolean()) {
                return false;
            }
            if (!result.isDone() && !stillAllowed.getAsBoolean() && outputs.isEmpty()) {
                result.completeExceptionally(new CancellationException("the token was removed or turned off"));
                return true;
            }
            result.complete(outputs);
            return true;
        }

        void step() {
            try {
                outputs.add(steps.get(outputs.size()).call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }
    }

    private final ConcurrentLinkedQueue<Job<?>> added = new ConcurrentLinkedQueue<>();
    private final Map<String, ArrayDeque<Job<?>>> jobs = new HashMap<>();
    private final ArrayDeque<String> turns = new ArrayDeque<>();

    /**
     * Waits until the steps ran and returns their results. May stop early when it takes long or is not allowed
     * anymore. Then the list is shorter, and the steps after it did not run.
     */
    <T> List<T> run(String client, List<? extends Callable<T>> steps, BooleanSupplier stillAllowed) throws Exception {
        Job<T> job = new Job<>(client, steps, stillAllowed);
        added.add(job);
        try {
            return job.result.get(BATCH_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            job.stop = true; // nothing new starts after this, so wait for the step that is running now
            return job.result.get(LAST_STEP_SECONDS, TimeUnit.SECONDS);
        } finally {
            job.stop = true;
        }
    }

    /** Called every tick on the main thread. Each client gets one step per turn, however many jobs it has. */
    void tick() {
        for (Job<?> job = added.poll(); job != null; job = added.poll()) {
            ArrayDeque<Job<?>> own = jobs.get(job.client);
            if (own == null) {
                own = new ArrayDeque<>();
                jobs.put(job.client, own);
                turns.add(job.client);
            }
            own.add(job);
        }
        jobs.values().forEach(own -> own.removeIf(Job::finished));
        long end = System.nanoTime() + TICK_BUDGET_NANOS;
        while (!turns.isEmpty()) {
            String client = turns.poll();
            ArrayDeque<Job<?>> own = jobs.get(client);
            Job<?> job = own.poll();
            if (job != null && !job.finished()) {
                job.step();
                if (!job.finished()) {
                    own.add(job);
                }
            }
            if (own.isEmpty()) {
                jobs.remove(client);
            } else {
                turns.add(client);
            }
            if (System.nanoTime() >= end) {
                return;
            }
        }
    }
}
