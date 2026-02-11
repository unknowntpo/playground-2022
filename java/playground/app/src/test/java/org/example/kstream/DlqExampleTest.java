package org.example.kstream;

import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.TopologyTestDriver;
import org.apache.kafka.streams.kstream.Branched;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Produced;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DlqExampleTest {
    private static final String INPUT_TOPIC = "employee-input";
    private static final String ENGINEERING_OUTPUT_TOPIC = "engineering-output";
    private static final String SALES_OUTPUT_TOPIC = "sales-output";
    private static final String DLQ_OUTPUT_TOPIC = "dlq-output";

    private final JsonSerde<Employee> employeeSerde = new JsonSerde<>(Employee.class);

    record Employee(String id, String name, String department) {}

    record ProcessingResult(Employee employee, String rawValue, boolean error) {}

    @Test
    void testEmployeeDepartmentRouting() {
        try (var driver = new TopologyTestDriver(buildTopology(), getProps())) {
            var input = driver.createInputTopic(INPUT_TOPIC, Serdes.String().serializer(), employeeSerde.serializer());
            var rawInput = driver.createInputTopic(INPUT_TOPIC, Serdes.String().serializer(), Serdes.String().serializer());
            var engineeringOutput = driver.createOutputTopic(ENGINEERING_OUTPUT_TOPIC, Serdes.String().deserializer(), employeeSerde.deserializer());
            var salesOutput = driver.createOutputTopic(SALES_OUTPUT_TOPIC, Serdes.String().deserializer(), employeeSerde.deserializer());
            var dlqOutput = driver.createOutputTopic(DLQ_OUTPUT_TOPIC, Serdes.String().deserializer(), Serdes.String().deserializer());

            // Valid engineering employee
            input.pipeInput("employee1", new Employee("employee1", "Alice", "engineering"));
            // Valid sales employee
            input.pipeInput("employee2", new Employee("employee2", "Bob", "sales"));
            // Unknown department -> DLQ
            input.pipeInput("employee3", new Employee("employee3", "Charlie", "hr"));
            // Malformed JSON -> DLQ
            rawInput.pipeInput("employee4", "not-json");

            var engineeringResults = engineeringOutput.readKeyValuesToList();
            var salesResults = salesOutput.readKeyValuesToList();
            var dlqResults = dlqOutput.readKeyValuesToList();

            assertEquals(List.of(KeyValue.pair("employee1", new Employee("employee1", "Alice", "engineering"))), engineeringResults);
            assertEquals(List.of(KeyValue.pair("employee2", new Employee("employee2", "Bob", "sales"))), salesResults);
            assertEquals(2, dlqResults.size());
            assertEquals("employee3", dlqResults.get(0).key);
            assertEquals("employee4", dlqResults.get(1).key);
        }
    }

    private Topology buildTopology() {
        var builder = new StreamsBuilder();
        var employeeSerde = new JsonSerde<>(Employee.class);

        KStream<String, String> source = builder.stream(INPUT_TOPIC, Consumed.with(Serdes.String(), Serdes.String()));

        var deserializer = employeeSerde.deserializer();
        source.mapValues(value -> {
            try {
                var employee = deserializer.deserialize(INPUT_TOPIC, value.getBytes());
                return new ProcessingResult(employee, value, false);
            } catch (Exception e) {
                return new ProcessingResult(null, value, true);
            }
        }).split()
                // Serde error -> DLQ
                .branch((k, v) -> v.error(), Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::rawValue)
                                .to(DLQ_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.String()))))
                // Engineering
                .branch((k, v) -> "engineering".equals(v.employee().department()), Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::employee)
                                .to(ENGINEERING_OUTPUT_TOPIC, Produced.with(Serdes.String(), employeeSerde))))
                // Sales
                .branch((k, v) -> "sales".equals(v.employee().department()), Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::employee)
                                .to(SALES_OUTPUT_TOPIC, Produced.with(Serdes.String(), employeeSerde))))
                // Unknown department -> DLQ (default)
                .defaultBranch(Branched.withConsumer(ks ->
                        ks.mapValues(ProcessingResult::rawValue)
                                .to(DLQ_OUTPUT_TOPIC, Produced.with(Serdes.String(), Serdes.String()))));

        return builder.build();
    }

    private static Properties getProps() {
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, "dlq-example");
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
        return props;
    }
}
