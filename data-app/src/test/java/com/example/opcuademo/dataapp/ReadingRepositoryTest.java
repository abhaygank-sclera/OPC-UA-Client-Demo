package com.example.opcuademo.dataapp;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.dataapp.Model.Device;
import com.example.opcuademo.dataapp.Model.History;
import com.example.opcuademo.dataapp.Model.IncomingReading;
import com.example.opcuademo.dataapp.Model.SensorRow;
import com.example.opcuademo.dataapp.Model.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ReadingRepositoryTest {

  private static final String SERVER = "opc.tcp://test:4840";
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private final ReadingRepository repository = new ReadingRepository(
      new DataAppProperties("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", null, 24, 1000, 5000, 40),
      new ObjectMapper().findAndRegisterModules());

  @AfterEach
  void close() {
    repository.destroy();
  }

  private static IncomingReading reading(String id, JsonNode value, Instant ts, Device device) {
    return new IncomingReading(SERVER, "nsu=urn:test;s=" + id, "Objects/Dev/" + id, List.of("Objects/Dev/" + id), id,
        device, value, "Double", "°C", "GOOD", new Status("Good", "0x00000000"), ts, ts, ts);
  }

  @Test
  void storesTheHistoryAndKeepsTheLatestValuePerSensor() {
    Instant t0 = Instant.parse("2026-12-10T10:00:00.123456789Z");
    Device dev = new Device("nsu=urn:test;s=Dev", "Dev", "Objects/Dev");
    repository.store("h", List.of(
        reading("Temp", NODES.numberNode(20.5), t0, dev),
        reading("Temp", NODES.numberNode(21.0), t0.plusSeconds(1), dev),
        reading("Name", NODES.textNode("pump"), t0, null),
        reading("Run", NODES.booleanNode(true), t0, dev)));

    List<SensorRow> sensors = repository.sensors();
    assertThat(sensors).hasSize(3);
    SensorRow temp = sensors.stream().filter(s -> s.displayName().equals("Temp")).findFirst().orElseThrow();
    assertThat(temp.value().asDouble()).isEqualTo(21.0);
    assertThat(temp.numeric()).isEqualTo(21.0);
    assertThat(temp.readings()).isEqualTo(2);
    assertThat(temp.device().displayName()).isEqualTo("Dev");
    assertThat(temp.timestamp()).isEqualTo(t0.plusSeconds(1));
    assertThat(temp.paths()).containsExactly("Objects/Dev/Temp");
    SensorRow run = sensors.stream().filter(s -> s.displayName().equals("Run")).findFirst().orElseThrow();
    assertThat(run.value().asBoolean()).isTrue();
    assertThat(run.numeric()).isEqualTo(1.0);
    SensorRow name = sensors.stream().filter(s -> s.displayName().equals("Name")).findFirst().orElseThrow();
    assertThat(name.value().asText()).isEqualTo("pump");
    assertThat(name.numeric()).isNull();
    assertThat(name.device()).isNull();

    History history = repository.history(SERVER, "nsu=urn:test;s=Temp", t0.minusSeconds(60), 100);
    assertThat(history.points()).extracting(p -> p.numeric()).containsExactly(20.5, 21.0);
    assertThat(history.points().get(0).timestamp()).isEqualTo(t0);
  }

  @Test
  void aReadingSentTwiceIsStoredOnceAndALaterDeviceIsKept() {
    Instant t0 = Instant.parse("2026-12-10T10:00:00Z");
    Device dev = new Device("nsu=urn:test;s=Dev", "Dev", "Objects/Dev");
    var first = repository.store("h", List.of(reading("Temp", NODES.numberNode(20.5), t0, null)));
    var again = repository.store("h", List.of(reading("Temp", NODES.numberNode(20.5), t0, dev)));

    assertThat(first.stored()).isEqualTo(1);
    assertThat(again.stored()).isZero();
    assertThat(again.duplicates()).isEqualTo(1);
    SensorRow temp = repository.sensors().get(0);
    assertThat(temp.readings()).isEqualTo(1);
    assertThat(temp.device().path()).isEqualTo("Objects/Dev");

    // no device in a later reading: the known one stays
    repository.store("h", List.of(reading("Temp", NODES.numberNode(22), t0.plusSeconds(5), null)));
    assertThat(repository.sensors().get(0).device().path()).isEqualTo("Objects/Dev");
  }

  @Test
  void anOlderReadingArrivingLateGoesToTheHistoryButKeepsTheLatestValue() {
    Instant t0 = Instant.now().minusSeconds(60);
    repository.store("h", List.of(reading("Temp", NODES.numberNode(30), t0.plusSeconds(10), null)));
    repository.store("h", List.of(reading("Temp", NODES.numberNode(20), t0, null)));

    SensorRow temp = repository.sensors().get(0);
    assertThat(temp.numeric()).isEqualTo(30.0);
    assertThat(temp.timestamp()).isEqualTo(t0.plusSeconds(10));
    assertThat(temp.readings()).isEqualTo(2);
    assertThat(repository.history(SERVER, "nsu=urn:test;s=Temp", t0.minusSeconds(1), 10).points())
        .extracting(p -> p.numeric()).containsExactly(20.0, 30.0);
  }

  @Test
  void historyGivesTheNewestWithinTheLimitOldestFirst() {
    Instant t0 = Instant.now().minus(Duration.ofMinutes(30));
    for (int i = 0; i < 10; i++) {
      repository.store("h", List.of(reading("Temp", NODES.numberNode(i), t0.plusSeconds(i), null)));
    }
    History history = repository.history(SERVER, "nsu=urn:test;s=Temp", t0.minusSeconds(1), 3);
    assertThat(history.truncated()).isTrue();
    assertThat(history.points()).extracting(p -> p.numeric()).containsExactly(7.0, 8.0, 9.0);
  }

  @Test
  void aVeryLongValueKeepsOnlyItsLengthInTheHistory() {
    Instant t0 = Instant.now().minusSeconds(60);
    String big = "x".repeat(100);
    repository.store("h", List.of(reading("Blob", NODES.textNode(big), t0, null), reading("Small", NODES.textNode("ok"), t0, null)));

    History blob = repository.history(SERVER, "nsu=urn:test;s=Blob", t0.minusSeconds(1), 10);
    assertThat(blob.points()).hasSize(1);
    assertThat(blob.points().get(0).value()).isNull();
    assertThat(blob.points().get(0).omittedChars()).isEqualTo(102); // with the JSON quotes
    assertThat(repository.history(SERVER, "nsu=urn:test;s=Small", t0.minusSeconds(1), 10).points().get(0).omittedChars()).isNull();
    // the latest value is kept in full
    assertThat(repository.sensors().stream().filter(s -> s.displayName().equals("Blob")).findFirst().orElseThrow()
        .value().asText()).isEqualTo(big);
  }

  @Test
  void oldReadingsAndThoseBeyondMaxRowsAreDeleted() {
    Instant t0 = Instant.parse("2026-12-10T10:00:00Z");
    for (int i = 0; i < 30; i++) {
      repository.store("h", List.of(reading("Temp", NODES.numberNode(i), t0.plusSeconds(i), null)));
    }
    assertThat(repository.counts().readings()).isEqualTo(30);

    assertThat(repository.deleteOld(Instant.now().minusSeconds(3600), 20)).isEqualTo(10);
    assertThat(repository.counts().readings()).isEqualTo(20);
    assertThat(repository.history(SERVER, "nsu=urn:test;s=Temp", t0, 100).points().get(0).numeric()).isEqualTo(10.0);

    assertThat(repository.deleteOld(Instant.now().plusSeconds(1), 1000)).isEqualTo(20);
    assertThat(repository.counts().readings()).isZero();
    assertThat(repository.sensors()).hasSize(1); // the latest value stays
  }
}
