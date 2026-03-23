package io.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.KStream;

import java.util.Collections;

/**
 * Step 1 + Step 2: Manual DLQ approach using flatMap + try-catch.
 *
 * <p>Pain points shown here:
 * <ol>
 *   <li>We need a separate KafkaProducer to write to DLQ — it is outside Streams' transaction.</li>
 *   <li>If Streams aborts after dlqProducer.send(), the DLQ record is already committed
 *       → duplicate DLQ writes on retry.</li>
 *   <li>No automatic error-metadata headers on DLQ records; we must add them manually.</li>
 *   <li>For Deserialization errors this approach does not even apply — see ManualDlqHandler.</li>
 * </ol>
 *
 * <p>Context.forward() alternative (Step 2 — tx-safe for processing errors only):
 * Instead of calling dlqProducer.send() inside flatMap, use a Processor/Transformer and
 * context.forward() to a DLQ sink defined in the topology. That routes through
 * RecordCollectorImpl (same StreamsProducer → same tx). But:
 * <ul>
 *   <li>You must hard-code a DLQ sink in the topology for every error path.</li>
 *   <li>Still cannot handle Deserialization errors (they happen before any processor runs).</li>
 * </ul>
 */
public class ClickEventManualDlqTopology {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DlqSender dlqSender;

    public ClickEventManualDlqTopology(DlqSender dlqSender) {
        this.dlqSender = dlqSender;
    }

    public Topology build(String inputTopic, String outputTopic) {
        StreamsBuilder builder = new StreamsBuilder();

        KStream<String, String> stream = builder.stream(inputTopic);

        // flatMap: try to parse JSON; on failure, manually send to DLQ (NOT tx-safe)
        stream
            .flatMap((key, value) -> {
                try {
                    ClickEvent event = MAPPER.readValue(value, ClickEvent.class);
                    String processed = "user=" + key + " clicked ad=" + event.adId + " count=" + event.count;
                    return Collections.singletonList(KeyValue.pair(key, processed));
                } catch (Exception e) {
                    System.err.println("[ManualDlq] Parse error for key=" + key + ": " + e.getMessage());
                    dlqSender.send(key, value, e);
                    // Drop the bad record from the main stream
                    return Collections.emptyList();
                }
            })
            .to(outputTopic);

        return builder.build();
    }
}
