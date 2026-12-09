package com.example.opcuademo.client.discovery;

import java.util.Map;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/** Readable names of common namespace-0 reference types, type definitions and modelling rules. */
public final class WellKnownNodes {

  private static final Map<NodeId, String> NAMES =
      Map.ofEntries(
          Map.entry(NodeIds.References, "References"),
          Map.entry(NodeIds.HierarchicalReferences, "HierarchicalReferences"),
          Map.entry(NodeIds.HasChild, "HasChild"),
          Map.entry(NodeIds.Organizes, "Organizes"),
          Map.entry(NodeIds.HasEventSource, "HasEventSource"),
          Map.entry(NodeIds.HasNotifier, "HasNotifier"),
          Map.entry(NodeIds.Aggregates, "Aggregates"),
          Map.entry(NodeIds.HasComponent, "HasComponent"),
          Map.entry(NodeIds.HasOrderedComponent, "HasOrderedComponent"),
          Map.entry(NodeIds.HasProperty, "HasProperty"),
          Map.entry(NodeIds.HasSubtype, "HasSubtype"),
          Map.entry(NodeIds.HasTypeDefinition, "HasTypeDefinition"),
          Map.entry(NodeIds.NonHierarchicalReferences, "NonHierarchicalReferences"),
          Map.entry(NodeIds.HasModellingRule, "HasModellingRule"),
          Map.entry(NodeIds.HasEncoding, "HasEncoding"),
          Map.entry(NodeIds.HasDescription, "HasDescription"),
          Map.entry(NodeIds.GeneratesEvent, "GeneratesEvent"),
          Map.entry(NodeIds.AlwaysGeneratesEvent, "AlwaysGeneratesEvent"),
          Map.entry(NodeIds.HasCondition, "HasCondition"),
          Map.entry(NodeIds.HasCause, "HasCause"),
          Map.entry(NodeIds.HasEffect, "HasEffect"),
          Map.entry(NodeIds.FromState, "FromState"),
          Map.entry(NodeIds.ToState, "ToState"),
          Map.entry(NodeIds.HasSubStateMachine, "HasSubStateMachine"),
          Map.entry(NodeIds.HasHistoricalConfiguration, "HasHistoricalConfiguration"),
          Map.entry(NodeIds.ModellingRule_Mandatory, "Mandatory"),
          Map.entry(NodeIds.ModellingRule_Optional, "Optional"),
          Map.entry(NodeIds.ModellingRuleType, "ModellingRuleType"),
          Map.entry(NodeIds.DataTypeEncodingType, "DataTypeEncodingType"),
          Map.entry(NodeIds.BaseEventType, "BaseEventType"),
          Map.entry(NodeIds.BaseObjectType, "BaseObjectType"),
          Map.entry(NodeIds.FolderType, "FolderType"),
          Map.entry(NodeIds.BaseVariableType, "BaseVariableType"),
          Map.entry(NodeIds.BaseDataVariableType, "BaseDataVariableType"),
          Map.entry(NodeIds.PropertyType, "PropertyType"),
          Map.entry(NodeIds.DataItemType, "DataItemType"),
          Map.entry(NodeIds.BaseAnalogType, "BaseAnalogType"),
          Map.entry(NodeIds.AnalogItemType, "AnalogItemType"),
          Map.entry(NodeIds.AnalogUnitType, "AnalogUnitType"),
          Map.entry(NodeIds.DiscreteItemType, "DiscreteItemType"),
          Map.entry(NodeIds.TwoStateDiscreteType, "TwoStateDiscreteType"),
          Map.entry(NodeIds.MultiStateDiscreteType, "MultiStateDiscreteType"),
          Map.entry(NodeIds.ServerType, "ServerType"));

  private WellKnownNodes() {}

  /** True if {@link #name} knows a readable name for the node. */
  public static boolean isKnown(NodeId nodeId) {
    return nodeId != null && NAMES.containsKey(nodeId);
  }

  /** Name of a well-known node, or its parseable NodeId. */
  public static String name(NodeId nodeId) {
    if (nodeId == null || nodeId.isNull()) {
      return null;
    }
    String name = NAMES.get(nodeId);
    return name != null ? name : nodeId.toParseableString();
  }
}
