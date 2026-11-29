package com.flavors.support;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes a database race deterministic without a single sleep: the test holds a row lock (the one the production code
 * serializes on), starts the competitors one at a time and waits until the database reports each of them blocked on that
 * lock, then lets go. The competitors then run in the order they queued, so "A before B" and "B before A" are both
 * exactly reproducible (EEC-95 P2c).
 *
 * <p>Use it in a try-with-resources: it closes by releasing the lock and stopping its threads.
 */
public final class LockChoreography implements AutoCloseable {

    private final JdbcTemplate jdbc;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch release = new CountDownLatch(1);
    private final Future<?> holder;
    private int started;

    /** Takes {@code SELECT ... FOR UPDATE} on {@code table.id = id} in a transaction that stays open until {@link #open()}. */
    public LockChoreography(JdbcTemplate jdbc, TransactionTemplate tx, String table, long id) {
        this.jdbc = jdbc;
        CountDownLatch locked = new CountDownLatch(1);
        this.holder = threads.submit(() -> tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM " + table + " WHERE id = ? FOR UPDATE", Long.class, id);
            locked.countDown();
            await(release, "the lock holder was never released");
        }));
        await(locked, "the lock was never taken");
    }

    /**
     * Starts {@code work} on its own thread and returns only once the database shows it blocked behind the lock (and the
     * competitors started before it), so the next competitor queues strictly after this one.
     */
    public <T> Future<T> queue(java.util.concurrent.Callable<T> work) {
        Future<T> future = threads.submit(work);
        started++;
        int expected = started;
        until(() -> blockedWaiters() >= expected || future.isDone(), "competitor " + expected + " never blocked on the lock");
        return future;
    }

    /** Lets the lock go: the queued competitors now run, first in line first. */
    public void open() {
        release.countDown();
        try {
            holder.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("The lock holder failed", e);
        }
    }

    private int blockedWaiters() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class);
    }

    @Override
    public void close() {
        release.countDown();
        threads.shutdownNow();
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException(message);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Polls a condition (it does not wait a fixed time: it returns the moment the condition holds). */
    public static void until(BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(new TimeoutException(message));
            }
            Thread.onSpinWait();
            java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }
}
