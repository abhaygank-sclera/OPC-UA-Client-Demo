package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.junit.jupiter.api.Test;

class AddressSpaceCrawlerTest {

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
}
