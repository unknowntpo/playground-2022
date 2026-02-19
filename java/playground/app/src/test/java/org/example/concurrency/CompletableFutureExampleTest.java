package org.example.concurrency;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

class CompletableFutureExampleTest {
    @Test
    void testSupplyThenApply() {
        var res = CompletableFuture.supplyAsync(() -> "HELLO").thenApply(String::toLowerCase).join();
        Assertions.assertThat(res).isEqualTo("hello");
    }
}