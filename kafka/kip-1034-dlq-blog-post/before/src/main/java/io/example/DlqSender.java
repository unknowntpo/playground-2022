package io.example;

/**
 * Abstraction over DLQ delivery, extracted from ManualDlqTopology to allow unit-testing
 * without a live broker. The production implementation wraps a KafkaProducer; tests use a
 * simple in-memory capture lambda.
 */
@FunctionalInterface
public interface DlqSender {
    void send(String key, String value, Exception cause);
}
