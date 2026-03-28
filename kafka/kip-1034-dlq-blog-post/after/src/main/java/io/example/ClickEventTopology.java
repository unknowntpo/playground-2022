package io.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;

/**
 * Clean topology with zero DLQ-related code.
 *
 * <p>This topology reads click events from the input topic using a custom {@link ClickEventSerde}.
 * If the raw bytes cannot be deserialized into a {@link ClickEvent} (e.g. malformed JSON),
 * Kafka Streams invokes the configured {@code DeserializationExceptionHandler}.
 *
 * <p>In 4.2.0 with {@code ERRORS_DEAD_LETTER_QUEUE_TOPIC_NAME_CONFIG} set,
 * {@code LogAndContinueExceptionHandler.handleError()} automatically:
 * <ol>
 *   <li>Builds a DLQ {@code ProducerRecord} with 6 {@code __streams.errors.*} headers.</li>
 *   <li>Returns {@code Response.resume(dlqRecords)}.</li>
 *   <li>{@code RecordCollectorImpl} sends the DLQ record via the same {@code StreamsProducer}
 *       and the same transaction — tx-safe with {@code exactly_once_v2}.</li>
 * </ol>
 *
 * <p>No standalone producer. No manual header management. No tx-safety concerns.
 */
public class ClickEventTopology {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public Topology build(String inputTopic, String outputTopic) {
        StreamsBuilder builder = new StreamsBuilder();

        KStream<String, ClickEvent> stream = builder.stream(
                inputTopic, Consumed.with(Serdes.String(), clickEventSerde()));

        stream
            .mapValues(event -> "user clicked ad=" + event.adId + " count=" + event.count)
            .to(outputTopic);

        return builder.build();
    }

    /**
     * Serde for {@link ClickEvent}.
     *
     * <p>Deserialization throws {@link RuntimeException} on malformed JSON, which triggers
     * the Streams {@code DeserializationExceptionHandler} → DLQ routing in 4.2.0.
     */
    private static Serde<ClickEvent> clickEventSerde() {
        return Serdes.serdeFrom(
            (topic, event) -> {
                try {
                    return MAPPER.writeValueAsBytes(event);
                } catch (Exception e) {
                    throw new RuntimeException("Failed to serialize ClickEvent", e);
                }
            },
            (topic, bytes) -> {
                try {
                    return MAPPER.readValue(bytes, ClickEvent.class);
                } catch (Exception e) {
                    throw new RuntimeException("Failed to deserialize ClickEvent", e);
                }
            }
        );
    }
}
