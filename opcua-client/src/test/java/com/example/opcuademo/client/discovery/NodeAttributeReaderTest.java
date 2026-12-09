package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NodeAttributeReaderTest {

  private static final String[] ACCESS_LEVEL = {
    "CurrentRead", "CurrentWrite", "HistoryRead", "HistoryWrite", "SemanticChange", "StatusWrite", "TimestampWrite"
  };

  @Test
  void eachNodeClassShowsOnlyItsOwnAttributes() {
    assertThat(NodeAttributeReader.attributesOf(NodeClass.Variable))
        .contains(AttributeId.Value, AttributeId.DataType, AttributeId.AccessLevel, AttributeId.ValueRank)
        .doesNotContain(AttributeId.EventNotifier, AttributeId.Executable, AttributeId.IsAbstract);
    assertThat(NodeAttributeReader.attributesOf(NodeClass.Object))
        .contains(AttributeId.EventNotifier)
        .doesNotContain(AttributeId.Value, AttributeId.DataType);
    assertThat(NodeAttributeReader.attributesOf(NodeClass.Method)).contains(AttributeId.Executable, AttributeId.UserExecutable);
    assertThat(NodeAttributeReader.attributesOf(NodeClass.ReferenceType)).contains(AttributeId.Symmetric, AttributeId.InverseName);
    assertThat(NodeAttributeReader.attributesOf(NodeClass.DataType)).contains(AttributeId.DataTypeDefinition);
    assertThat(NodeAttributeReader.attributesOf(NodeClass.View)).contains(AttributeId.ContainsNoLoops);
    assertThat(NodeAttributeReader.attributesOf(null)).hasSize(AttributeId.values().length);
  }

  @Test
  void bitMasksBecomeNamedFlags() {
    assertThat(NodeAttributeReader.flags(3, ACCESS_LEVEL)).containsExactly("CurrentRead", "CurrentWrite");
    assertThat(NodeAttributeReader.flagsText(List.of("CurrentRead", "CurrentWrite"), 3)).isEqualTo("CurrentRead, CurrentWrite (3)");
    assertThat(NodeAttributeReader.flagsText(List.of(), 0)).isEqualTo("None (0)");
    // reserved bits (null names) are ignored
    assertThat(NodeAttributeReader.flags(0b1111, new String[] {"SubscribeToEvents", null, "HistoryRead", "HistoryWrite"}))
        .containsExactly("SubscribeToEvents", "HistoryRead", "HistoryWrite");
  }

  @ParameterizedTest
  @CsvSource({"-3, ScalarOrOneDimension", "-2, Any", "-1, Scalar", "0, OneOrMoreDimensions", "1, OneDimension", "2, 2 dimensions"})
  void valueRanksHaveTheirPart3Names(int rank, String name) {
    assertThat(NodeAttributeReader.valueRankName(rank)).isEqualTo(name);
  }

  @Test
  void attributeDataTypesFollowPart3AndValueUsesTheVariableDataType() {
    assertThat(NodeAttributeReader.typeOf(AttributeId.BrowseName, null)).isEqualTo("QualifiedName");
    assertThat(NodeAttributeReader.typeOf(AttributeId.AccessLevel, null)).isEqualTo("AccessLevelType");
    assertThat(NodeAttributeReader.typeOf(AttributeId.Value, "Double")).isEqualTo("Double");
    assertThat(NodeAttributeReader.typeOf(AttributeId.Value, null)).isEqualTo("BaseDataType");
  }

  @Test
  void compactTextShortensLongArraysAndShowsStructures() {
    List<Integer> many = java.util.stream.IntStream.range(0, 25).boxed().toList();
    assertThat(NodeAttributeReader.compact(many)).startsWith("[0, 1, 2").endsWith("19, ... 25 values]");
    assertThat(NodeAttributeReader.compact(Map.of("Low", 0.0))).isEqualTo("{Low: 0.0}");
    assertThat(NodeAttributeReader.compact(new int[] {1, 2})).isEqualTo("[1, 2]");
    assertThat(NodeAttributeReader.compact(null)).isEqualTo("null");
  }
}
