package io.example;

import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ClickEventManualDlqTopologyTest {

    private static final String INPUT_TOPIC  = "click-events";
    private static final String OUTPUT_TOPIC = "click-events-output";

    private TopologyTestDriver driver;
    private TestInputTopic<String, String> inputTopic;
    private TestOutputTopic<String, String> outputTopic;
    private List<Object[]> capturedDlq;

    @BeforeEach
    void setUp() {
        capturedDlq = new ArrayList<>();
        DlqSender dlqSender = (k, v, e) -> capturedDlq.add(new Object[]{k, v, e});

        ClickEventManualDlqTopology topology = new ClickEventManualDlqTopology(dlqSender);

        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, "test-manual-dlq");
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "dummy:9092");
        props.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG,   Serdes.String().getClass());
        props.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.String().getClass());

        driver      = new TopologyTestDriver(topology.build(INPUT_TOPIC, OUTPUT_TOPIC), props);
        inputTopic  = driver.createInputTopic(INPUT_TOPIC,  new StringSerializer(),   new StringSerializer());
        outputTopic = driver.createOutputTopic(OUTPUT_TOPIC, new StringDeserializer(), new StringDeserializer());
    }

    @AfterEach
    void tearDown() {
        driver.close();
    }

    @Test
    void validRecord_goesToOutput() {
        inputTopic.pipeInput("user-1", "{\"ad_id\":\"banner-A\",\"count\":3}");

        List<KeyValue<String, String>> records = outputTopic.readKeyValuesToList();
        assertEquals(1, records.size());
        assertEquals("user=user-1 clicked ad=banner-A count=3", records.get(0).value);
        assertTrue(capturedDlq.isEmpty());
    }

    @Test
    void invalidRecord_routedToDlqSender_notInOutput() {
        inputTopic.pipeInput("user-bad", "NOT_VALID_JSON");

        assertTrue(outputTopic.isEmpty());
        assertEquals(1, capturedDlq.size());
        assertEquals("user-bad",      capturedDlq.get(0)[0]);
        assertEquals("NOT_VALID_JSON", capturedDlq.get(0)[1]);
        assertNotNull(capturedDlq.get(0)[2]);
    }

    @Test
    void mixedRecords_correctRouting() {
        inputTopic.pipeInput("user-1",   "{\"ad_id\":\"banner-A\",\"count\":3}");
        inputTopic.pipeInput("user-2",   "{\"ad_id\":\"video-B\",\"count\":1}");
        inputTopic.pipeInput("user-bad", "NOT_VALID_JSON");

        assertEquals(2, outputTopic.readKeyValuesToList().size());
        assertEquals(1, capturedDlq.size());
        assertEquals("user-bad", capturedDlq.get(0)[0]);
    }
}
