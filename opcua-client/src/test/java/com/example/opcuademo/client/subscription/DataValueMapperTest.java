package com.example.opcuademo.client.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.model.DetectionRule;
import com.example.opcuademo.client.model.EngineeringUnitsInfo;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.StatusCodeInfo;
import com.example.opcuademo.client.model.ValueKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DataValueMapperTest {

  @ParameterizedTest(name = "{0} -> {1}")
  @CsvSource({
    "0x00000000, GOOD",          // Good
    "0x00A20000, GOOD",          // Good_Clamped
    "0x40900000, UNCERTAIN",     // Uncertain_LastUsableValue
    "0x408F0000, UNCERTAIN",     // Uncertain_NoCommunicationLastUsableValue
    "0x80050000, BAD",           // Bad_CommunicationError
    "0x80340000, BAD",           // Bad_NodeIdUnknown
    "0x808A0000, BAD",           // Bad_WaitingForInitialData
  })
  void statusCodeSeverityGivesQuality(String hex, Quality expected) {
    StatusCode statusCode = new StatusCode(Long.decode(hex));
    assertThat(DataValueMapper.quality(statusCode)).isEqualTo(expected);
  }

  @Test
  void missingStatusCodeMeansGood() {
    assertThat(DataValueMapper.quality(null)).isEqualTo(Quality.GOOD);
  }

  @Test
  void statusCodeInfoHasSymbolicNameAndHex() {
    assertThat(DataValueMapper.statusCodeInfo(new StatusCode(StatusCodes.Bad_CommunicationError)))
        .isEqualTo(new StatusCodeInfo("Bad_CommunicationError", "0x80050000"));
    assertThat(DataValueMapper.statusCodeInfo(StatusCode.GOOD)).isEqualTo(new StatusCodeInfo("Good", "0x00000000"));
    assertThat(DataValueMapper.statusCodeInfo(new StatusCode(StatusCodes.Uncertain_LastUsableValue)).name())
        .isEqualTo("Uncertain_LastUsableValue");
  }

  @Test
  void badValueBecomesBadReadingWithoutValue() {
    Instant source = Instant.parse("2025-01-01T10:00:00Z");
    DataValue value = new DataValue(Variant.NULL_VALUE, new StatusCode(StatusCodes.Bad_CommunicationError), new DateTime(source), new DateTime(source));

    SensorReading reading = DataValueMapper.toReading(sensor(), value, Instant.now(), null);

    assertThat(reading.quality()).isEqualTo(Quality.BAD);
    assertThat(reading.statusCode().name()).isEqualTo("Bad_CommunicationError");
    assertThat(reading.value()).isNull();
    assertThat(reading.sourceTimestamp()).isEqualTo(source);
    assertThat(reading.engineeringUnits()).isEqualTo("%RH");
  }

  @Test
  void goodValueKeepsValueAndTimestamps() {
    Instant source = Instant.parse("2025-01-01T10:00:00Z");
    Instant server = source.plusMillis(15);
    DataValue value = new DataValue(new Variant(42.5), StatusCode.GOOD, new DateTime(source), new DateTime(server));

    SensorReading reading = DataValueMapper.toReading(sensor(), value, Instant.now(), null);

    assertThat(reading.quality()).isEqualTo(Quality.GOOD);
    assertThat(reading.value()).isEqualTo(42.5);
    assertThat(reading.sourceTimestamp()).isEqualTo(source);
    assertThat(reading.serverTimestamp()).isEqualTo(server);
  }

  @Test
  void valuesBecomeJsonFriendly() {
    assertThat(DataValueMapper.toJsonValue(new Variant(uint(7)), null)).isEqualTo(7L);
    assertThat(DataValueMapper.toJsonValue(new Variant(LocalizedText.english("Running")), null)).isEqualTo("Running");
    assertThat(DataValueMapper.toJsonValue(new Variant(new DateTime(Instant.parse("2025-01-01T00:00:00Z"))), null))
        .isEqualTo(Instant.parse("2025-01-01T00:00:00Z"));
    assertThat(DataValueMapper.toJsonValue(new Variant(new Double[] {1.0, 2.0}), null)).isEqualTo(List.of(1.0, 2.0));
    assertThat(DataValueMapper.toJsonValue(new Variant(true), null)).isEqualTo(true);
    assertThat(DataValueMapper.toJsonValue(Variant.NULL_VALUE, null)).isNull();
  }

  @Test
  void structuresBecomeObjectsWithTheirTypeAndFields() {
    Object json = DataValueMapper.toJsonObject(new Range(0.0, 50.0), null);

    assertThat(json).isInstanceOf(Map.class);
    assertThat(asMap(json)).containsEntry("@type", "Range").containsEntry("Low", 0.0).containsEntry("High", 50.0);
  }

  @Test
  void undecodableStructureKeepsItsEncodingIdAndRawBody() {
    ExtensionObject xo = ExtensionObject.of(ByteString.of(new byte[] {1, 2, 3}), new NodeId(2, 5001));

    Object json = DataValueMapper.toJsonValue(new Variant(xo), DataValueMapper.Decoder.of(null));

    assertThat(asMap(json))
        .containsEntry("@encodingId", "ns=2;i=5001")
        .containsEntry("@encoding", "binary")
        .containsEntry("@body", "AQID");
  }

  @Test
  void matrixBecomesNestedLists() {
    Matrix matrix = new Matrix(new Double[][] {{1.0, 2.0}, {3.0, 4.0}});

    assertThat(DataValueMapper.toJsonValue(new Variant(matrix), null)).isEqualTo(List.of(List.of(1.0, 2.0), List.of(3.0, 4.0)));
  }

  @Test
  void nullOrMinimumDateTimeHasNoInstant() {
    assertThat(DataValueMapper.instant(null)).isNull();
    assertThat(DataValueMapper.instant(DateTime.MIN_VALUE)).isNull();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object json) {
    return (Map<String, Object>) json;
  }

  private static SensorDefinition sensor() {
    return new SensorDefinition(
        "nsu=urn:demo:opcua:sensors;s=BACnet/Device_1002/Zone3/Humidity", "Humidity", "Humidity",
        List.of("Objects/BACnet/Device_1002/Zone3/Humidity"), "Double", "i=11", ValueKind.NUMERIC,
        "AnalogItemType", "i=2368", new EngineeringUnitsInfo("%RH", "percent relative humidity", 0, null), null,
        List.of("CurrentRead"), null, DetectionRule.TYPE_DEFINITION, "TypeDefinition is AnalogItemType");
  }
}
