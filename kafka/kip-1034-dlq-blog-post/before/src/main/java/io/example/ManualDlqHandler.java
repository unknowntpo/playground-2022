package io.example;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.streams.processor.ProcessorContext;
import org.apache.kafka.streams.errors.DeserializationExceptionHandler;

import java.util.HashMap;
import java.util.Map;

/**
 * Path B: Deserialization error DLQ handler for Kafka 3.9.x.
 *
 * <p>Deserialization errors occur after {@code consumer.poll()} but before any processor runs,
 * so {@code flatMap}, {@code split}, and {@code branch} cannot intercept them. This handler
 * is the only way to act on deserialization failures.
 *
 * <p><b>⚠️ NOT TX-SAFE</b>: Because {@code DeserializationExceptionHandler} in 3.9.x cannot
 * return DLQ records to the framework, we must use a standalone {@code KafkaProducer}.
 * This producer operates outside Streams' transaction boundary. If the Streams TX is later
 * aborted and retried, the same bad record will be sent to DLQ again → duplicate DLQ writes.
 *
 * <p>In Kafka 4.2.0 (KIP-1034), the new {@code handleError()} method returns
 * {@code Response.resume(dlqRecords)}, which routes DLQ records through
 * {@code RecordCollectorImpl} using the same {@code StreamsProducer} and the same TX.
 * That makes this entire class unnecessary.
 *
 * <p>Configuration (via {@code StreamsConfig}):
 * <pre>
 *   props.put("dlq.topic.name", "click-events-dlq");
 *   props.put(StreamsConfig.DEFAULT_DESERIALIZATION_EXCEPTION_HANDLER_CLASS_CONFIG,
 *             ManualDlqHandler.class);
 * </pre>
 */
public class ManualDlqHandler implements DeserializationExceptionHandler {

    private static final String DLQ_TOPIC_CONFIG = "dlq.topic.name";

    private KafkaProducer<byte[], byte[]> dlqProducer;
    private String dlqTopic;

    @Override
    public void configure(Map<String, ?> configs) {
        dlqTopic = (String) configs.get(DLQ_TOPIC_CONFIG);
        if (dlqTopic == null) {
            throw new IllegalArgumentException("ManualDlqHandler requires '" + DLQ_TOPIC_CONFIG + "' config");
        }

        String bootstrapServers = (String) configs.get("bootstrap.servers");
        Map<String, Object> producerProps = new HashMap<>();
        producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        dlqProducer = new KafkaProducer<>(producerProps);
    }

    /**
     * Called by Kafka Streams when deserialization of a record fails.
     *
     * <p>Sends the raw (undeserializable) record to the DLQ using a standalone producer.
     * Returns {@code CONTINUE} so the stream keeps running.
     *
     * <p>⚠️ The standalone producer send happens OUTSIDE the current Streams transaction.
     * If the transaction aborts after this point, the DLQ record cannot be rolled back.
     */
    @Override
    public DeserializationHandlerResponse handle(
            ProcessorContext context,
            ConsumerRecord<byte[], byte[]> record,
            Exception exception) {

        System.err.println("[ManualDlqHandler] Deserialization failed for topic=" + record.topic()
                + " partition=" + record.partition()
                + " offset=" + record.offset()
                + ": " + exception.getMessage());

        ProducerRecord<byte[], byte[]> dlqRecord =
                new ProducerRecord<>(dlqTopic, record.key(), record.value());

        // Manually add error metadata — in 4.2.0 these are added automatically
        dlqRecord.headers().add("error.topic",     record.topic().getBytes());
        dlqRecord.headers().add("error.partition", String.valueOf(record.partition()).getBytes());
        dlqRecord.headers().add("error.offset",    String.valueOf(record.offset()).getBytes());
        dlqRecord.headers().add("error.class",     exception.getClass().getName().getBytes());
        String msg = exception.getMessage() != null ? exception.getMessage() : "null";
        dlqRecord.headers().add("error.message",   msg.getBytes());

        try {
            // ⚠️ Sends outside the Streams TX — NOT tx-safe
            dlqProducer.send(dlqRecord).get();
            System.out.println("[ManualDlqHandler] Sent to DLQ (NOT tx-safe): offset=" + record.offset());
        } catch (Exception ex) {
            System.err.println("[ManualDlqHandler] Failed to send to DLQ: " + ex.getMessage());
        }

        return DeserializationHandlerResponse.CONTINUE;
    }
}
