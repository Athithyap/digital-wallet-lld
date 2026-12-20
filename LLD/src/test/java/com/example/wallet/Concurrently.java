package com.example.wallet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Starts tasks on virtual threads, releases them all at the same instant, and collects one
 * outcome string each: whatever the task returned, or the exception's class name.
 */
public final class Concurrently {

    private Concurrently() {
    }

    public static List<String> run(int times, Callable<String> task) throws InterruptedException {
        return run(Collections.nCopies(times, task));
    }

    public static List<String> run(List<Callable<String>> tasks) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Callable<String> task : tasks) {
                futures.add(pool.submit(() -> {
                    go.await();
                    try {
                        return task.call();
                    } catch (Exception e) {
                        return describe(e);
                    }
                }));
            }
            go.countDown();
        } // close() waits for every task to finish
        return futures.stream().map(Future::resultNow).toList();
    }

    /** An ApiException's code (e.g. "IDEMPOTENCY_KEY_REUSED"), "SQLSTATE 40P01" for a database error, else the class name. */
    public static String describe(Throwable e) {
        if (e instanceof com.example.wallet.error.ApiException api) {
            return api.code();
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
                return "SQLSTATE " + sql.getSQLState();
            }
        }
        return e.getClass().getSimpleName();
    }

    public static Map<String, Long> count(List<String> outcomes) {
        return outcomes.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }
}
