package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ValueKind;
import java.lang.reflect.Array;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;

/**
 * Keeps only sensors that carry a <b>live value</b>: a number or boolean, single or a 1-D array,
 * whose Value, StatusCode or SourceTimestamp changes. This is what separates sensor readings from
 * the static values most servers also expose (configuration, set points, test and demo data, alarm
 * settings), whatever their path, name, TypeDefinition or properties.
 *
 * <p>What counts as a number or boolean:
 * <ul>
 *   <li>a variable whose declared DataType is numeric or Boolean (scalar ValueRank);</li>
 *   <li>a variable whose declared DataType does not say (BaseDataType, an array ValueRank, ...):
 *       judged by the value actually read, e.g. a Prosys variable added without a DataType whose
 *       simulation produces Doubles, or an array of Doubles. Strings, dates, structures and
 *       multi-dimensional arrays are not sensor values.</li>
 * </ul>
 *
 * <p>How a change is seen:
 * <ul>
 *   <li>a variable not observed before is read, then read again every {@link #pollEvery} for up to
 *       {@link #window}; it is live as soon as one read differs from the previous one;</li>
 *   <li>a variable observed in an earlier run and found static is read once per run and compared
 *       with that earlier read, so slowly changing values, and variables that get a value only
 *       later, are caught by a later rescan;</li>
 *   <li>once live, a variable stays live (and is not read again) for as long as discovery reports
 *       it, so a value that pauses does not make its sensor disappear.</li>
 * </ul>
 * Arrays are compared by content, not by reference.
 *
 * <p>Not thread-safe on its own; discovery runs one at a time.
 */
final class LiveValueFilter {

  /** Reads the Value attribute (with source timestamp) of the given sensors, in the same order. */
  @FunctionalInterface
  interface ValueReader {
    List<DataValue> read(List<SensorDefinition> sensors) throws Exception;
  }

  /** Waits between two polls; replaced in tests. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  /**
   * What a Read returned, reduced to what tells whether the value is updating.
   *
   * @param value the value, with Java arrays turned into lists so that equal content compares equal
   * @param shape what kind of sensor value it is, judged from the value itself
   */
  private record Observation(Object value, long status, Long sourceTime, Shape shape) {

    static Observation of(DataValue dv) {
      if (dv == null) {
        return new Observation(null, -1, null, Shape.NONE);
      }
      Object raw = dv.value() == null ? null : dv.value().value();
      return new Observation(
          comparable(raw),
          dv.statusCode() == null ? 0 : dv.statusCode().value(),
          dv.sourceTime() == null ? null : dv.sourceTime().getUtcTime(),
          Shape.of(raw));
    }
  }

  /** A value as far as sensor readings are concerned. */
  enum Shape {
    /** Not a sensor reading: null, text, date, structure, multi-dimensional array, ... */
    NONE,
    NUMBER,
    BOOLEAN,
    NUMBER_ARRAY,
    BOOLEAN_ARRAY;

    static Shape of(Object value) {
      if (value instanceof Boolean) {
        return BOOLEAN;
      }
      if (value instanceof Number) {
        return NUMBER;
      }
      if (value == null || value instanceof Matrix || !value.getClass().isArray()) {
        return NONE;
      }
      int length = Array.getLength(value);
      boolean anyNumber = false;
      for (int i = 0; i < length; i++) {
        Object element = Array.get(value, i);
        if (element instanceof Number) {
          anyNumber = true;
        } else if (!(element instanceof Boolean)) {
          return NONE;
        }
      }
      return length == 0 ? NONE : anyNumber ? NUMBER_ARRAY : BOOLEAN_ARRAY;
    }

    boolean isSensorValue() {
      return this != NONE;
    }
  }

  /**
   * @param kept the live sensors, in the given order, with the kind of live value appended to their
   *     detection reason
   * @param notLive sensors dropped: static values, or no number/boolean value
   * @param reads read rounds (each one batched Read of the values still being checked)
   */
  record Result(List<SensorDefinition> kept, int notLive, int reads) {}

  private final Duration window;
  private final Duration pollEvery;
  private final Sleeper sleeper;
  private final Map<String, Observation> lastSeen = new HashMap<>();
  /** Live sensors and the note added to their detection reason; stable across rescans. */
  private final Map<String, String> live = new HashMap<>();

  LiveValueFilter(Duration window) {
    this(window, Duration.ofSeconds(1), d -> Thread.sleep(d.toMillis()));
  }

  LiveValueFilter(Duration window, Duration pollEvery, Sleeper sleeper) {
    this.window = window;
    this.pollEvery = pollEvery;
    this.sleeper = sleeper;
  }

  /** Declared as text: never a sensor value. Everything else is read and judged. */
  private static boolean candidate(SensorDefinition sensor) {
    return sensor.valueKind() != ValueKind.STRING;
  }

  /** The declared DataType already says number or boolean. */
  private static boolean declaredSensorKind(SensorDefinition sensor) {
    return sensor.valueKind() == ValueKind.NUMERIC || sensor.valueKind() == ValueKind.BOOLEAN;
  }

  Result apply(List<SensorDefinition> selected, ValueReader reader) throws Exception {
    Map<String, SensorDefinition> candidates = new LinkedHashMap<>();
    selected.stream().filter(LiveValueFilter::candidate).forEach(s -> candidates.put(s.nodeId(), s));
    lastSeen.keySet().retainAll(candidates.keySet()); // forget deleted nodes
    live.keySet().retainAll(candidates.keySet());

    List<SensorDefinition> toCheck = candidates.values().stream().filter(s -> !live.containsKey(s.nodeId())).toList();
    int reads = 0;
    if (!toCheck.isEmpty()) {
      List<SensorDefinition> neverSeen = toCheck.stream().filter(s -> !lastSeen.containsKey(s.nodeId())).toList();
      compare(toCheck, reader.read(toCheck));
      reads++;

      // New nodes have nothing to compare with yet: watch them for up to the window. Values that
      // are not numbers or booleans (a structure, a text in a generically typed variable) are not
      // watched; the next rescan reads them again in case that changes.
      List<SensorDefinition> pending = new ArrayList<>(neverSeen);
      pending.removeIf(s -> live.containsKey(s.nodeId()) || !worthWatching(s));
      // The window is counted in waiting time; the reads in between add a little to it.
      Duration left = window;
      while (!pending.isEmpty() && left.isPositive()) {
        Duration step = left.compareTo(pollEvery) < 0 ? left : pollEvery;
        sleeper.sleep(step);
        left = left.minus(step);
        compare(pending, reader.read(pending));
        reads++;
        pending.removeIf(s -> live.containsKey(s.nodeId()));
      }
    }

    List<SensorDefinition> kept = selected.stream()
        .filter(s -> live.containsKey(s.nodeId()))
        .map(s -> s.withDetectionReason(s.detectionReason() + "; " + live.get(s.nodeId())))
        .toList();
    return new Result(kept, selected.size() - kept.size(), reads);
  }

  private boolean worthWatching(SensorDefinition sensor) {
    Observation seen = lastSeen.get(sensor.nodeId());
    return declaredSensorKind(sensor) || (seen != null && seen.shape().isSensorValue());
  }

  /**
   * Records the new observations. A sensor is live when its observation differs from the last one
   * and it is a number or boolean, by declaration or by the value read now.
   */
  private void compare(List<SensorDefinition> sensors, List<DataValue> values) {
    for (int i = 0; i < sensors.size(); i++) {
      SensorDefinition sensor = sensors.get(i);
      Observation now = Observation.of(i < values.size() ? values.get(i) : null);
      Observation before = lastSeen.put(sensor.nodeId(), now);
      boolean sensorValue = declaredSensorKind(sensor) || now.shape().isSensorValue();
      if (before != null && !before.equals(now) && sensorValue) {
        live.put(sensor.nodeId(), note(sensor, now.shape()));
      }
    }
  }

  /** Appended to the detection reason; depends only on the declaration and the kind of value. */
  private static String note(SensorDefinition sensor, Shape shape) {
    if (declaredSensorKind(sensor)) {
      return "live value";
    }
    return switch (shape) {
      case NUMBER -> "live value (number, generic DataType)";
      case BOOLEAN -> "live value (boolean, generic DataType)";
      case NUMBER_ARRAY -> "live value (array of numbers)";
      case BOOLEAN_ARRAY -> "live value (array of booleans)";
      case NONE -> "live value";
    };
  }

  /** Java arrays compare by reference; lists of their elements compare by content. */
  private static Object comparable(Object value) {
    if (value == null || !value.getClass().isArray()) {
      return value;
    }
    int length = Array.getLength(value);
    List<Object> list = new ArrayList<>(length);
    for (int i = 0; i < length; i++) {
      list.add(comparable(Array.get(value, i)));
    }
    return list;
  }
}
