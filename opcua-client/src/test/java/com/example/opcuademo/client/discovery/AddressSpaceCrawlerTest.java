package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.model.MethodArgument;
import com.example.opcuademo.client.model.ValueKind;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.OpcUaDataType;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.Argument;
import org.junit.jupiter.api.Test;

class AddressSpaceCrawlerTest {

  @Test
  void aMethodArgumentKeepsItsNameTypeShapeAndDescription() {
    NamespaceTable namespaces = new NamespaceTable();
    Argument setpoint = new Argument("Setpoint", NodeIds.Double, -1, null, LocalizedText.english("New setpoint in °C"));
    Argument table = new Argument("Table", NodeIds.Int32, 2, new UInteger[] {uint(3), uint(0)}, null);

    assertThat(AddressSpaceCrawler.argument(setpoint, null, namespaces))
        .isEqualTo(new MethodArgument("Setpoint", "Double", "i=11", -1, null, "New setpoint in °C"));
    assertThat(AddressSpaceCrawler.argument(table, null, namespaces))
        .isEqualTo(new MethodArgument("Table", "Int32", "i=6", 2, List.of(3L, 0L), null));
  }

  /** A vendor DataType in a namespace the session does not know: named by its NodeId, not dropped. */
  @Test
  void aMethodArgumentOfAnUnknownNamespaceKeepsItsNodeId() {
    Argument vendor = new Argument("Mode", new NodeId(5, 3001), -1, null, null);

    MethodArgument argument = AddressSpaceCrawler.argument(vendor, null, new NamespaceTable());

    assertThat(argument.dataTypeId()).isEqualTo("ns=5;i=3001");
    assertThat(argument.dataType()).isEqualTo("ns=5;i=3001");
    assertThat(AddressSpaceCrawler.dimensions(null)).isNull();
  }

  /**
   * DI's Identification folder Organizes the nameplate properties of its device; reached that way
   * they are still properties and must never be monitored.
   */
  @Test
  void aPropertyTypeVariableIsAPropertyWhicheverReferenceLedToIt() {
    assertThat(AddressSpaceCrawler.isPropertyVariable(NodeClass.Variable, NodeIds.PropertyType)).isTrue();
  }

  @Test
  void dataVariablesObjectsAndUnknownTypesAreNotProperties() {
    assertThat(AddressSpaceCrawler.isPropertyVariable(NodeClass.Variable, NodeIds.BaseDataVariableType)).isFalse();
    assertThat(AddressSpaceCrawler.isPropertyVariable(NodeClass.Variable, NodeIds.AnalogItemType)).isFalse();
    assertThat(AddressSpaceCrawler.isPropertyVariable(NodeClass.Object, NodeIds.PropertyType)).isFalse();
    assertThat(AddressSpaceCrawler.isPropertyVariable(NodeClass.Variable, null)).isFalse();
  }

  /**
   * A slow server can take minutes to deliver its DataTypeTree; discovery does not wait for it, so
   * the value kind of built-in types and standard subtypes must not need it.
   */
  @Test
  void withoutTheDataTypeTreeBuiltInTypesAndStandardSubtypesKeepTheirKind() {
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.Double, -1)).isEqualTo(ValueKind.NUMERIC);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.Int32, null)).isEqualTo(ValueKind.NUMERIC);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.Boolean, -1)).isEqualTo(ValueKind.BOOLEAN);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.String, -1)).isEqualTo(ValueKind.STRING);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.Duration, -1)).isEqualTo(ValueKind.NUMERIC);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.UtcTime, -1)).isEqualTo(ValueKind.OTHER);
    assertThat(AddressSpaceCrawler.builtinWithoutTree(NodeIds.UtcTime)).isEqualTo(OpcUaDataType.DateTime);
  }

  @Test
  void withoutTheDataTypeTreeVendorTypesAndArraysAreOther() {
    NodeId vendorType = new NodeId(2, 3001);
    NodeId sameNumberOtherNamespace = new NodeId(2, 11); // i=11 is Double only in namespace 0
    assertThat(AddressSpaceCrawler.valueKind(null, vendorType, -1)).isEqualTo(ValueKind.OTHER);
    assertThat(AddressSpaceCrawler.valueKind(null, sameNumberOtherNamespace, -1)).isEqualTo(ValueKind.OTHER);
    assertThat(AddressSpaceCrawler.valueKind(null, NodeIds.Double, 1)).isEqualTo(ValueKind.OTHER);
    assertThat(AddressSpaceCrawler.valueKind(null, null, -1)).isEqualTo(ValueKind.OTHER);
  }

  /** The name stays the same once the tree is read, so a later run reports no change. */
  @Test
  void withoutTheDataTypeTreeStandardTypesKeepTheirName() {
    assertThat(AddressSpaceCrawler.dataTypeName(null, NodeIds.Double)).isEqualTo("Double");
    assertThat(AddressSpaceCrawler.dataTypeName(null, NodeIds.LocalizedText)).isEqualTo("LocalizedText");
    assertThat(AddressSpaceCrawler.dataTypeName(null, new NodeId(2, 3001))).isEqualTo("ns=2;i=3001");
    assertThat(AddressSpaceCrawler.dataTypeName(null, null)).isNull();
  }
}
