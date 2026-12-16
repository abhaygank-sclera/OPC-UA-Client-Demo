package com.example.opcuademo.client.vdms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.vdms.VdmsWriter.WriteRequest;
import com.fasterxml.jackson.databind.node.TextNode;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong;
import org.junit.jupiter.api.Test;

/** The text of "Write new value" becomes the variable's type, and only onboarded points are written. */
class VdmsWriterTest {

  @Test
  void textBecomesTheBuiltInType() {
    assertThat(VdmsWriter.convert(OpcUaDataType.Double, " 52.5 ", null)).isEqualTo(52.5);
    assertThat(VdmsWriter.convert(OpcUaDataType.Float, "18.375", null)).isEqualTo(18.375f);
    assertThat(VdmsWriter.convert(OpcUaDataType.Int16, "-912", null)).isEqualTo((short) -912);
    assertThat(VdmsWriter.convert(OpcUaDataType.Byte, "187", null)).isEqualTo(UByte.valueOf(187));
    assertThat(VdmsWriter.convert(OpcUaDataType.UInt32, "3881204", null)).isEqualTo(UInteger.valueOf(3881204L));
    assertThat(VdmsWriter.convert(OpcUaDataType.UInt64, "918273645", null)).isEqualTo(ULong.valueOf(918273645L));
    assertThat(VdmsWriter.convert(OpcUaDataType.Boolean, "TRUE", null)).isEqualTo(true);
    assertThat(VdmsWriter.convert(OpcUaDataType.Boolean, "0", null)).isEqualTo(false);
    assertThat(VdmsWriter.convert(OpcUaDataType.String, " keep spaces ", null)).isEqualTo(" keep spaces ");
    assertThat(VdmsWriter.convert(OpcUaDataType.DateTime, "2026-12-16T10:15:30Z", null))
        .isEqualTo(new DateTime(Instant.parse("2026-12-16T10:15:30Z")));
    assertThat(VdmsWriter.convert(OpcUaDataType.LocalizedText, "Pump", new LocalizedText("en", "Fan")))
        .isEqualTo(new LocalizedText("en", "Pump"));
  }

  @Test
  void aValueThatDoesNotFitIsRefusedWithTheReason() {
    assertThatThrownBy(() -> VdmsWriter.convert(OpcUaDataType.Byte, "300", null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0 to 255");
    assertThatThrownBy(() -> VdmsWriter.convert(OpcUaDataType.Double, "abc", null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Double");
    assertThatThrownBy(() -> VdmsWriter.convert(OpcUaDataType.Double, "NaN", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> VdmsWriter.convert(OpcUaDataType.Boolean, "yes", null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("true or false");
    assertThatThrownBy(() -> VdmsWriter.convert(OpcUaDataType.Guid, "x", null))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not supported");
  }

  @Test
  void theTypeComesFromTheDataTypeOrElseFromTheCurrentValue() {
    assertThat(VdmsWriter.builtinType(new NodeId(0, 11), null)).isEqualTo(OpcUaDataType.Double);
    // An enumeration (not built in) holding an Int32, and UtcTime holding a DateTime.
    assertThat(VdmsWriter.builtinType(new NodeId(0, 852), 2)).isEqualTo(OpcUaDataType.Int32);
    assertThat(VdmsWriter.builtinType(new NodeId(0, 294), DateTime.now())).isEqualTo(OpcUaDataType.DateTime);
    assertThatThrownBy(() -> VdmsWriter.builtinType(new NodeId(0, 11), new double[] {1, 2}))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Arrays");
    assertThatThrownBy(() -> VdmsWriter.builtinType(new NodeId(2, 5000), null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyAnOnboardedPointOfAServedConfigurationIsWritten() {
    VdmsLink link = mock(VdmsLink.class);
    OpcUaConnectionManager connection = mock(OpcUaConnectionManager.class);
    VdmsWriter writer = new VdmsWriter(link, connection);
    when(link.linked("cfg-1")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> writer.write(new WriteRequest("cfg-1", "nsu=urn:a;s=1", TextNode.valueOf("1"))))
        .isInstanceOf(VdmsNotLinkedException.class);

    when(link.linked("cfg-1")).thenReturn(Optional.of(new VdmsLink.Linked("cfg-1", null, "http://v/d", "opc.tcp://p:1",
        true, 1, null)));
    when(link.activeNodeIds("cfg-1")).thenReturn(List.of("nsu=urn:a;s=1"));
    assertThatThrownBy(() -> writer.write(new WriteRequest("cfg-1", "nsu=urn:a;s=2", TextNode.valueOf("1"))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("onboarded");
    assertThatThrownBy(() -> writer.write(new WriteRequest("cfg-1", "nsu=urn:a;s=1", null)))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("value");
    verifyNoInteractions(connection);
  }
}
