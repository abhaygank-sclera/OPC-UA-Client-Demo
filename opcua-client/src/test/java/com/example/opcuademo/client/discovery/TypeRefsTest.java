package com.example.opcuademo.client.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectType;
import org.eclipse.milo.opcua.sdk.core.typetree.ObjectTypeTree;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.util.Tree;
import org.junit.jupiter.api.Test;

class TypeRefsTest {

  private record Type(NodeId getNodeId, QualifiedName getBrowseName) implements ObjectType {
    @Override
    public Boolean isAbstract() {
      return false;
    }
  }

  private final NamespaceTable namespaces = new NamespaceTable();
  private final NodeId alarmType;
  private final NodeId pumpType;
  private final ObjectTypeTree tree;

  TypeRefsTest() {
    int vendor = namespaces.add("urn:vendor").intValue();
    alarmType = new NodeId(0, 9482); // ExclusiveLevelAlarmType, a BaseEventType subtype
    pumpType = new NodeId(vendor, 1);
    Tree<ObjectType> root = new Tree<>(null, new Type(NodeIds.BaseObjectType, new QualifiedName(0, "BaseObjectType")));
    root.addChild(new Type(NodeIds.ServerType, new QualifiedName(0, "ServerType")));
    root.addChild(new Type(NodeIds.BaseEventType, new QualifiedName(0, "BaseEventType")))
        .addChild(new Type(alarmType, new QualifiedName(0, "ExclusiveLevelAlarmType")));
    root.addChild(new Type(pumpType, new QualifiedName(vendor, "PumpType")))
        .addChild(new Type(new NodeId(vendor, 2), new QualifiedName(vendor, "DosingPumpType")));
    tree = new ObjectTypeTree(root);
  }

  @Test
  void nodeIdsMatchTheTypeAndWithTheTreeItsSubtypes() {
    TypeRefs refs = TypeRefs.resolve(List.of("i=2004", "i=2041"), namespaces, tree);

    assertThat(refs.matches(NodeIds.ServerType)).isTrue();
    assertThat(refs.matches(alarmType)).as("subtype of BaseEventType").isTrue();
    assertThat(refs.matches(pumpType)).isFalse();
    assertThat(refs.matches(null)).isFalse();
  }

  @Test
  void withoutTheTreeOnlyTheListedTypesMatchAndNamesAreComparedAsNames() {
    TypeRefs refs = TypeRefs.resolve(List.of("i=2041", "PumpType"), namespaces, null);

    assertThat(refs.matches(NodeIds.BaseEventType)).isTrue();
    assertThat(refs.matches(alarmType)).isFalse();
    assertThat(refs.matches(pumpType)).isFalse();
    assertThat(refs.matchesName("PumpType")).isTrue();
    assertThat(refs.matchesName("DosingPumpType")).isFalse();
  }

  @Test
  void namesAndNamespaceUrisAreResolvedAgainstTheServer() {
    TypeRefs byName = TypeRefs.resolve(List.of("PumpType"), namespaces, tree);
    assertThat(byName.matches(pumpType)).isTrue();
    assertThat(byName.matches(new NodeId(pumpType.getNamespaceIndex(), 2))).as("DosingPumpType").isTrue();

    TypeRefs byUri = TypeRefs.resolve(List.of("nsu=urn:vendor;i=1", "nsu=urn:unknown;i=1"), namespaces, tree);
    assertThat(byUri.matches(pumpType)).isTrue();
    assertThat(byUri.isEmpty()).isFalse();
  }

  @Test
  void anEmptyListMatchesNothingAndInvalidNodeIdsAreRejected() {
    assertThat(TypeRefs.resolve(List.of(), namespaces, tree).matches(NodeIds.ServerType)).isFalse();
    assertThat(TypeRefs.resolve(List.of(), namespaces, tree).isEmpty()).isTrue();
    assertThat(TypeRefs.isValid(List.of("i=2004", "nsu=urn:x;s=Pump", "PumpType"))).isTrue();
    assertThat(TypeRefs.isValid(List.of("i=notanumber"))).isFalse();
  }
}
