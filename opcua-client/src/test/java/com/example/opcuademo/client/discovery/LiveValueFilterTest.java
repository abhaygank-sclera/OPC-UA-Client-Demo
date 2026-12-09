package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.junit.jupiter.api.Test;

class LiveValueFilterTest {

  /** A fake server: each node's value is a function of how often it was read. */
  private final Map<String, Function<Integer, DataValue>> server = new HashMap<>();
  private final Map<String, Integer> readCounts = new HashMap<>();
  private final List<Duration> sleeps = new ArrayList<>();
  private final LiveValueFilter filter = new LiveValueFilter(Duration.ofSeconds(3), Duration.ofSeconds(1), sleeps::add);

  private static SensorDefinition sensor(String name, ValueKind kind) {
    return new SensorDefinition("nsu=urn:test;s=" + name, name, name, List.of("Objects/" + name), "Double", "i=11", kind,
        "BaseDataVariableType", "i=63", null, null, List.of("CurrentRead"), null, DetectionRule.ANY_VARIABLE, "test");
  }

  private static DataValue value(Object v, long sourceTime) {
    return new DataValue(new Variant(v), StatusCode.GOOD, new DateTime(sourceTime));
  }

  private LiveValueFilter.Result apply(SensorDefinition... sensors) throws Exception {
    return filter.apply(List.of(sensors), selected -> selected.stream().map(s -> {
      int n = readCounts.merge(s.nodeId(), 1, Integer::sum);
      return server.get(s.nodeId()).apply(n);
    }).toList());
  }

  private static List<String> names(LiveValueFilter.Result result) {
    return result.kept().stream().map(SensorDefinition::browseName).toList();
  }

  @Test
  void keepsChangingValuesAndDropsStaticOnes() throws Exception {
    SensorDefinition counter = sensor("Counter", ValueKind.NUMERIC);
    SensorDefinition constant = sensor("Constant", ValueKind.NUMERIC);
    SensorDefinition sw = sensor("Switch", ValueKind.BOOLEAN);
    server.put(counter.nodeId(), n -> value(n, 1000L * n));
    server.put(constant.nodeId(), n -> value(42.0, 1000));
    server.put(sw.nodeId(), n -> value(n % 2 == 0, 1000L * n));

    LiveValueFilter.Result result = apply(counter, constant, sw);

    assertThat(names(result)).containsExactly("Counter", "Switch");
    assertThat(result.notLive()).isEqualTo(1);
    assertThat(readCounts.get(constant.nodeId())).as("the static value is watched for the whole window").isEqualTo(4);
    assertThat(readCounts.get(counter.nodeId())).as("a live value stops being read once seen changing").isEqualTo(2);
    assertThat(sleeps).allSatisfy(d -> assertThat(d).isLessThanOrEqualTo(Duration.ofSeconds(1)));
  }

  @Test
  void declaredTextIsNeverASensorValueAndNotEvenRead() throws Exception {
    SensorDefinition state = sensor("ActiveState", ValueKind.STRING);
    LiveValueFilter.Result result = apply(state);
    assertThat(result.kept()).isEmpty();
    assertThat(result.notLive()).isEqualTo(1);
    assertThat(result.reads()).as("nothing to read").isZero();
  }

  @Test
  void aGenericallyTypedVariableIsJudgedByTheValueRead() throws Exception {
    // e.g. Prosys "Trial": added without a DataType, its simulation produces Doubles
    SensorDefinition trial = sensor("Trial", ValueKind.OTHER);
    server.put(trial.nodeId(), n -> value(0.2666 * n, 1000L * n));

    LiveValueFilter.Result result = apply(trial);

    assertThat(names(result)).containsExactly("Trial");
    assertThat(result.kept().get(0).detectionReason()).isEqualTo("test; live value (number, generic DataType)");
  }

  @Test
  void aChangingArrayOfNumbersIsKeptAsOneSensor() throws Exception {
    // e.g. Prosys "T3": ValueRank OneDimension, every element simulated
    SensorDefinition t3 = sensor("T3", ValueKind.OTHER);
    server.put(t3.nodeId(), n -> value(new Double[] {1.0 * n, 1.0 * n, 1.0 * n, 1.0 * n}, 1000L * n));

    LiveValueFilter.Result result = apply(t3);

    assertThat(names(result)).containsExactly("T3");
    assertThat(result.kept().get(0).detectionReason()).endsWith("; live value (array of numbers)");
  }

  @Test
  void aStaticArrayIsDroppedAlthoughEveryReadReturnsANewArrayInstance() throws Exception {
    SensorDefinition samples = sensor("StaticArray", ValueKind.OTHER);
    server.put(samples.nodeId(), n -> value(new Double[] {1.0, 2.0, 3.0}, 1000));

    LiveValueFilter.Result result = apply(samples);

    assertThat(result.kept()).as("compared by content, not by reference").isEmpty();
    assertThat(readCounts.get(samples.nodeId())).as("a number array is watched for the whole window").isEqualTo(4);
  }

  @Test
  void changingTextDatesOrMatricesInAGenericVariableAreNotSensorValues() throws Exception {
    SensorDefinition text = sensor("Message", ValueKind.OTHER);
    SensorDefinition time = sensor("LastEventTime", ValueKind.OTHER);
    SensorDefinition matrix = sensor("Image", ValueKind.OTHER);
    server.put(text.nodeId(), n -> value("message " + n, 1000L * n));
    server.put(time.nodeId(), n -> value(new DateTime(1000L * n), 1000L * n));
    server.put(matrix.nodeId(), n -> value(new Matrix(new double[][] {{n, 1}, {2, 3}}), 1000L * n));

    LiveValueFilter.Result result = apply(text, time, matrix);

    assertThat(result.kept()).isEmpty();
    assertThat(readCounts.values()).as("read once, not watched during the window").containsOnly(1);
    sleeps.clear();
    assertThat(apply(text, time, matrix).kept()).as("not even after a rescan sees them change").isEmpty();
  }

  @Test
  void aVariableThatGetsANumberLaterIsPickedUpByTheNextRescan() throws Exception {
    // e.g. Prosys "Test": created with value null, a simulation is attached afterwards
    SensorDefinition test = sensor("Test", ValueKind.OTHER);
    server.put(test.nodeId(), n -> n == 1 ? new DataValue(Variant.NULL_VALUE, StatusCode.GOOD, new DateTime(1000)) : value(1.5 * n, 1000L * n));

    assertThat(apply(test).kept()).isEmpty();
    assertThat(sleeps).as("a null value is not watched").isEmpty();

    assertThat(names(apply(test))).as("the rescan reads a number where null was").containsExactly("Test");
  }

  @Test
  void aNewSourceTimestampOrStatusAloneCountsAsLive() throws Exception {
    SensorDefinition stable = sensor("StableTemp", ValueKind.NUMERIC);
    SensorDefinition flaky = sensor("FlakyLevel", ValueKind.NUMERIC);
    server.put(stable.nodeId(), n -> value(21.5, 1000L * n));
    server.put(flaky.nodeId(), n -> new DataValue(new Variant(3.0),
        n == 1 ? StatusCode.GOOD : new StatusCode(StatusCodes.Bad_CommunicationError), new DateTime(1000)));

    assertThat(names(apply(stable, flaky))).containsExactly("StableTemp", "FlakyLevel");
  }

  @Test
  void aSlowValueIsPickedUpByALaterRescanAndThenStays() throws Exception {
    SensorDefinition slow = sensor("Slow", ValueKind.NUMERIC);
    // static during the first run's window (reads 1-4), changes before the rescan (read 5), then static again
    server.put(slow.nodeId(), n -> value(n <= 4 ? 1.0 : 2.0, n <= 4 ? 1000 : 5000));

    assertThat(apply(slow).kept()).isEmpty();
    sleeps.clear();

    LiveValueFilter.Result rescan = apply(slow);
    assertThat(names(rescan)).containsExactly("Slow");
    assertThat(sleeps).as("seen before: compared with the last run, no waiting").isEmpty();

    LiveValueFilter.Result later = apply(slow);
    assertThat(names(later)).as("live sensors stay, even while their value pauses").containsExactly("Slow");
    assertThat(later.reads()).as("and are not read again").isZero();
  }

  @Test
  void aDeletedNodeIsForgotten() throws Exception {
    SensorDefinition counter = sensor("Counter", ValueKind.NUMERIC);
    server.put(counter.nodeId(), n -> value(n, 1000L * n));
    assertThat(names(apply(counter))).containsExactly("Counter");

    assertThat(apply().kept()).isEmpty();

    // Re-created later with a static value: checked from scratch, not remembered as live.
    server.put(counter.nodeId(), n -> value(0, 1000));
    assertThat(apply(counter).kept()).isEmpty();
  }
}
