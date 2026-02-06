package org.example.kstream;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.TopologyTestDriver;
import org.apache.kafka.streams.kstream.Branched;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Produced;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DlqExampleTest {
    private static final String INPUT_TOPIC = "input-topic";
    private static final String ODD_OUTPUT_TOPIC = "odd-output-topic";
    private static final String EVEN_OUTPUT_TOPIC = "event-output-topic";
    private static final String DLQ_OUTPUT_TOPIC = "dlq-output-topic";

    @Test
    void testSplitBranchWithProcessingError() {
        try (var driver = new TopologyTestDriver(buildDlqTopology(), getProps())) {
            var input = driver.createInputTopic(INPUT_TOPIC, Serdes.String().serializer(), Serdes.Integer().serializer());
            var evenOutput = driver.createOutputTopic(EVEN_OUTPUT_TOPIC, Serdes.String().deserializer(), Serdes.Integer().deserializer());
            var oddOutput = driver.createOutputTopic(ODD_OUTPUT_TOPIC, Serdes.String().deserializer(), Serdes.Integer().deserializer());
            var dlqOutput = driver.createOutputTopic(DLQ_OUTPUT_TOPIC, Serdes.String().deserializer(), Serdes.Integer().deserializer());

            input.pipeKeyValueList(List.of(KeyValue.pair("key1", 1), KeyValue.pair("key2", 2), KeyValue.pair("key3", 3), KeyValue.pair("key4", -1)));

            var oddResults = oddOutput.readKeyValuesToList();
            var evenResults = evenOutput.readKeyValuesToList();
            var dlqResults = dlqOutput.readKeyValuesToList();

            assertEquals(oddResults, List.of(KeyValue.pair("key1", 1), KeyValue.pair("key3", 3)));
            assertEquals(evenResults, List.of(KeyValue.pair("key2", 2)));
            assertEquals(dlqResults, List.of(KeyValue.pair("key4", -1)));
        }
    }

    record ProcessingResult<V>(V value, boolean error) {}

    private void processValue(int value) {
        if (value < 0) throw new IllegalArgumentException("Negative value: " + value);
    }

    private Topology buildDlqTopology() {
        var builder = new StreamsBuilder();
        KStream<String, Integer> source = builder.stream(INPUT_TOPIC, Consumed.with(Serdes.String(), Serdes.Integer()));

        source.mapValues(value -> {
            try {
                processValue(value);
                return new ProcessingResult<>(value, false);
            } catch (Exception e) {
                return new ProcessingResult<>(value, true);
            }
        }).split()
                .branch((k, v) -> v.error(), Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::value)
                                .to(DLQ_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.Integer()))))
                .branch((k, v) -> v.value() % 2 != 0, Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::value)
                                .to(ODD_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.Integer()))))
                .defaultBranch(Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::value)
                                .to(EVEN_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.Integer()))));

        return builder.build();
    }

    private Topology buildTopology() {
        var builder = new StreamsBuilder();
        KStream<String, Integer> source = builder.stream(INPUT_TOPIC, Consumed.with(Serdes.String(), Serdes.Integer()));
        source.split()
                .branch(
                        (key, value) -> value % 2 != 0,
                        Branched.withConsumer(ks -> ks.to(ODD_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.Integer()))
                        ))
                .defaultBranch(
                        Branched.withConsumer(ks -> ks.to(EVEN_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.Integer())))
                );
        return builder.build();
    }


    public static Properties getProps() {
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, "dlq-example");
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
        return props;
    }
}