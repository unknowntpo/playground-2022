# Kafka 4.2.0 KIP-1034：內建 DLQ，終結手動錯誤處理

## 前言

Kafka Streams 4.2.0 透過 KIP-1034 帶來了內建的 Dead Letter Queue（DLQ）支援。
過去在處理「髒資料」時，開發者需要手動維護一個獨立的 `KafkaProducer`、自己加 error headers，
還要承受 transaction-safety 的風險。現在只需要一行 config，框架就幫你全部搞定。

本文以一個 click event 處理服務為情境：

- 輸入 topic `click-events`，value 是 JSON，可能夾雜格式錯誤的資料
- 正常資料送往 `click-events-output`
- 壞資料送往 `click-events-dlq`，由別的程式補救

完整程式碼在 `before/`（Kafka 3.9.2）與 `after/`（Kafka 4.2.0）兩個子專案。

---

## 問題背景：為什麼需要 DLQ？

Topology 結構如下：

```
click-events  →  [Deserialize]  →  [Process]  →  click-events-output
```

每筆 record 的 value 是這樣的 JSON：

```json
{"ad_id": "banner-A", "count": 3}
```

但如果資料是 `NOT_VALID_JSON`，deserialize 或 process 時就會拋出 exception。
Kafka Streams 預設會讓整個 stream 停下來，這不是我們要的行為。

**DLQ 模式**：把壞資料轉送到獨立的 `click-events-dlq` topic，主流程繼續跑，
再由另一支程式非同步地處理補救（重試、告警、人工審查等）。

---

## Before（Kafka 3.9.x）：手動 DLQ 的兩條路徑

在 3.9.x，錯誤有兩種來源，需要分別處理。

### Path A：Processing Error（在 topology 內）

JSON parsing 在 `flatMap` 裡進行，失敗時手動把壞資料送到 DLQ：

```java
// ClickEventManualDlqTopology.java
stream
    .flatMap((key, value) -> {
        try {
            ClickEvent event = MAPPER.readValue(value, ClickEvent.class);
            String out = "user=" + key + " clicked ad=" + event.adId + " count=" + event.count;
            return Collections.singletonList(KeyValue.pair(key, out));
        } catch (Exception e) {
            sendToDlq(key, value, e);  // ⚠️ 獨立 producer，NOT tx-safe
            return Collections.emptyList();
        }
    })
    .to(outputTopic);
```

> **補充：為什麼用 `flatMap` 而不是 `map`？**
>
> `map` 是 1-to-1 mapping，每一筆輸入**一定**要回傳一筆輸出，沒有「不回傳」的選項。
> 壞資料不應該進 output topic，所以我們需要能回傳 0 筆的 operator。
> `flatMap` 回傳的是 `List`，空 list 就等於把這筆 record 從 output stream 中丟棄。
>
> ```
> valid record   → singletonList(...)  → 輸出 1 筆
> invalid record → emptyList()         → 輸出 0 筆（消失在 output stream）
> ```
>
> `filter` + `map` 理論上也能丟棄，但 `filter` 裡只能做布林判斷，無法同時把 exception 資訊帶給 DLQ，
> 且等於要 parse JSON 兩次。`flatMap` 一次 parse 就能同時完成判斷、轉換、送 DLQ 三件事。

`sendToDlq()` 使用獨立的 `KafkaProducer`，在 Streams 的 transaction 之外送出 DLQ record：

```java
private void sendToDlq(String key, String value, Exception cause) {
    ProducerRecord<String, String> dlqRecord = new ProducerRecord<>(dlqTopic, key, value);
    // 手動加 error metadata headers（4.2.0 會自動加）
    dlqRecord.headers().add("error.message", cause.getMessage().getBytes());
    dlqRecord.headers().add("error.class", cause.getClass().getName().getBytes());
    dlqProducer.send(dlqRecord).get();  // ⚠️ TX 之外
}
```

> **tx-safe 替代方案**：可改用 `Processor` + `context.forward()` 把 DLQ record 路由到
> topology 內定義的 DLQ sink node，這樣走 `RecordCollectorImpl`（同一個 `StreamsProducer`，
> 同一個 TX）→ tx-safe for processing errors。
> 但這個做法有兩個限制：
> 1. 你必須在 topology 裡為每個可能拋錯的節點都預先硬定義一個 DLQ sink。
> 2. 仍然無法處理 **Deserialization Error**（Path B）：deserialization 發生在
>    `consumer.poll()` 之後、任何 `Processor` 執行之前，`context.forward()` 根本來不及介入。

### Path B：Deserialization Error（在 topology 之前）

Deserialization 發生在 `consumer.poll()` 之後、任何 processor 執行之前。
`flatMap`、`split`、`branch` 全部幫不上忙，唯一能介入的是 `DeserializationExceptionHandler`。

但 3.9.x 的 interface 只允許回傳兩種結果：

```java
// Kafka 3.9.x：DeserializationExceptionHandler
DeserializationHandlerResponse handle(
    ProcessorContext context,
    ConsumerRecord<byte[], byte[]> record,
    Exception exception
);
// 只能回傳 CONTINUE 或 FAIL，無法傳出 DLQ records
```

要把壞資料送去 DLQ，只能在 handler 裡自行建立獨立 producer：

```java
// ManualDlqHandler.java
@Override
public DeserializationHandlerResponse handle(
        ProcessorContext context,
        ConsumerRecord<byte[], byte[]> record,
        Exception exception) {

    ProducerRecord<byte[], byte[]> dlqRecord =
            new ProducerRecord<>(dlqTopic, record.key(), record.value());
    dlqRecord.headers().add("error.topic",   record.topic().getBytes());
    dlqRecord.headers().add("error.offset",  String.valueOf(record.offset()).getBytes());
    dlqRecord.headers().add("error.message", exception.getMessage().getBytes());

    dlqProducer.send(dlqRecord).get();  // ⚠️ NOT tx-safe
    return DeserializationHandlerResponse.CONTINUE;
}
```

### 共同痛點：獨立 Producer + EOS = 重複寫入

不管是 Path A 還是 Path B，只要使用獨立的 `KafkaProducer`，就會踩到同一個陷阱。

Kafka Streams 的 EOS（`exactly_once_v2`）transaction 範圍：

```
BEGIN TX
  ← consumer.poll() → deserialize → process
  → RecordCollector.send()          ← output records 在這裡送出（TX 內）
  → sendOffsetsToTransaction()      ← consumer offsets（TX 內）
COMMIT TX  （or ABORT TX on error）
```

獨立 `KafkaProducer.send()` 發生在 Streams TX **之外**。一旦 DLQ record 已 flush，
即使之後 Streams TX abort（rebalance、transient error），DLQ record 無法回滾。
Streams retry 時，同一批壞資料再次觸發 handler → **DLQ 重複寫入**。

```
正常流程（無問題）：
  [BEGIN TX] → poll → process → RecordCollector.send(output) → sendOffsets → [COMMIT TX]
  dlqProducer.send(DLQ)  ← 在 TX 之外，已 flush ✓

TX ABORT 後 retry（問題在這裡）：
  [BEGIN TX] → poll（同一批）→ process → RecordCollector.send(output) → sendOffsets → [COMMIT TX]
  dlqProducer.send(DLQ)  ← 又送了一次！→ DLQ 重複 ❌
```

---

## After（Kafka 4.2.0 / KIP-1034）：一行搞定

### Interface 的改變

KIP-1034 在 4.2.0 擴充了 `DeserializationExceptionHandler`，新增 `handleError()` 方法：

```
Kafka 3.9.2：
  handle(ProcessorContext, ConsumerRecord<byte[], byte[]>, Exception)
    → DeserializationHandlerResponse { CONTINUE | FAIL }

Kafka 4.2.0（KIP-1034）：
  handleError(FailedProcessingMetadata, ConsumerRecord<byte[], byte[]>, Exception)
    → Response.resume(List<ProducerRecord>)  ← 可以回傳 DLQ records 給框架
    → Response.fail(exception)
```

舊的 `handle()` 保留以維持向後相容，但 `handleError()` 才是 4.2.0 的主要路徑。

### 框架自動處理的事

只要在 `StreamsConfig` 設定 `ERRORS_DEAD_LETTER_QUEUE_TOPIC_NAME_CONFIG`，
內建的 `LogAndContinueExceptionHandler` 會自動：

1. 呼叫 `handleError()` → 透過 `ExceptionHandlerUtils` 建立 DLQ record
2. 自動附上 6 個標準 error headers：
   - `__streams.errors.exception`（exception class name）
   - `__streams.errors.message`（exception message）
   - `__streams.errors.stacktrace`（full stack trace）
   - `__streams.errors.topic`（來源 topic）
   - `__streams.errors.partition`（來源 partition）
   - `__streams.errors.offset`（來源 offset）
3. 回傳 `Response.resume(dlqRecords)` 給 `RecordCollectorImpl`
4. `RecordCollectorImpl` 用**同一個** `StreamsProducer`、**同一個 TX** 送出 DLQ record
   → **tx-safe with `exactly_once_v2`**

### 程式碼展示

**`ClickEventTopology.java`**（零 DLQ 相關程式碼）：

```java
public class ClickEventTopology {
    public Topology build(String inputTopic, String outputTopic) {
        StreamsBuilder builder = new StreamsBuilder();

        // 使用 ClickEventSerde 讀取 input topic
        // 若 deserialize 失敗，Streams 呼叫 DeserializationExceptionHandler → DLQ 自動處理
        builder.stream(inputTopic, Consumed.with(Serdes.String(), clickEventSerde()))
               .mapValues(event -> "user clicked ad=" + event.adId + " count=" + event.count)
               .to(outputTopic);

        return builder.build();
    }
}
```

**`App.java`** 只需一行 config：

```java
// KIP-1034: 一行取代 ClickEventManualDlqTopology + ManualDlqHandler
props.put(StreamsConfig.ERRORS_DEAD_LETTER_QUEUE_TOPIC_NAME_CONFIG, "click-events-dlq");
props.put(StreamsConfig.DESERIALIZATION_EXCEPTION_HANDLER_CLASS_CONFIG,
          LogAndContinueExceptionHandler.class);
```

不需要獨立 DLQ producer，不需要手動管理 headers，也不用擔心 tx-safety。

---

## Before vs After 對比表

| 項目 | Kafka 3.9.x（手動）| Kafka 4.2.0（KIP-1034）|
|------|---------------------|------------------------|
| Processing error DLQ | `flatMap` try-catch + 獨立 producer | 自動（同 TX） |
| Deserialization error DLQ | `DeserializationExceptionHandler` + 獨立 producer | 內建 `LogAndContinueExceptionHandler` |
| Tx-safe（EOS）| ❌ 獨立 producer 在 TX 之外 | ✅ 同一 `StreamsProducer`，同一 TX |
| Error headers 自動加 | ❌ 手動 | ✅ 6 個 `__streams.errors.*` headers |
| 程式碼量 | 大量樣板程式碼 | 1 行 config |

---

## 用測試驗證行為（不需要 broker）

兩個子專案都用 `TopologyTestDriver` 在 unit test 中跑，不需要真實的 Kafka broker。

### Before：`ClickEventManualDlqTopologyTest`

用 `@Mock KafkaProducer` 替換真實 producer，再用 `ArgumentCaptor` 捕捉送出的 DLQ record：

```java
@Test
void invalidRecord_routedToDlq_notInOutput() {
    inputTopic.pipeInput("user-bad", "NOT_VALID_JSON");

    assertTrue(outputTopic.isEmpty());  // 不進 output

    ArgumentCaptor<ProducerRecord<String, String>> captor =
            ArgumentCaptor.forClass(ProducerRecord.class);
    verify(mockProducer).send(captor.capture());  // 確認 DLQ producer 被呼叫

    ProducerRecord<String, String> dlqRecord = captor.getValue();
    assertEquals(DLQ_TOPIC,        dlqRecord.topic());
    assertEquals("user-bad",       dlqRecord.key());
    assertEquals("NOT_VALID_JSON", dlqRecord.value());
}
```

### After：`ClickEventTopologyTest`

直接透過 `ERRORS_DEAD_LETTER_QUEUE_TOPIC_NAME_CONFIG` 啟用 DLQ，
再從 driver 讀出 DLQ topic 的 records 來驗證：

```java
@Test
void dlqRecord_hasStreamsErrorHeaders() {
    inputTopic.pipeInput("user-bad", "NOT_VALID_JSON");

    TestRecord<byte[], byte[]> dlqRecord = dlqTopic.readRecord();
    Set<String> headerNames = new HashSet<>();
    for (Header h : dlqRecord.headers()) headerNames.add(h.key());

    // 驗證 6 個自動加入的 headers
    assertTrue(headerNames.contains("__streams.errors.exception"));
    assertTrue(headerNames.contains("__streams.errors.message"));
    assertTrue(headerNames.contains("__streams.errors.stacktrace"));
    assertTrue(headerNames.contains("__streams.errors.topic"));
    assertTrue(headerNames.contains("__streams.errors.partition"));
    assertTrue(headerNames.contains("__streams.errors.offset"));

    // 確認 topic header 正確記錄來源
    assertEquals("click-events",
            new String(dlqRecord.headers().lastHeader("__streams.errors.topic").value()));
}
```

執行兩個子專案的所有測試：

```bash
gradle test
```

---

## 結語

KIP-1034 是 Kafka Streams 4.2.0 一個小而美的改進：透過擴充 `DeserializationExceptionHandler`
的 interface，讓 DLQ record 能夠在同一個 Streams transaction 內送出，
從根本解決了過去手動做法的 transaction-safety 問題。

**適用版本**：需要 Kafka 4.2.0 或以上（`kafka-streams:4.2.0`）。

**下一步**：可以開啟 `processing.guarantee=exactly_once_v2`，搭配 Testcontainers 啟動真實 broker，
模擬 transaction abort 場景，驗證 DLQ 確實不會重複寫入。

**參考**：
- [KIP-1034: Add Dead Letter Queue to Kafka Streams](https://cwiki.apache.org/confluence/display/KAFKA/KIP-1034%3A+Add+Dead+Letter+Queue+to+Kafka+Streams)
