package org.example.concurrency;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

class CompletableFutureExampleTest {
    @Test
    void testJoin() {
        CompletableFuture.runAsync(
                () -> System.out.println("Run"),
                CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS)
        ).thenRun(() -> System.out.println("ok")).join();
    }
}