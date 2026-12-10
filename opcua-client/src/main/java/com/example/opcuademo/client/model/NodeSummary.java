package com.example.opcuademo.client.model;

import java.util.List;

/**
 * One node found by discovery, of any NodeClass: Objects and folders, Variables (including
 * properties), Methods, Views. Discovery records every node it reaches below the browse roots,
 * whether or not it can be monitored.
 *
 * @param nodeId expanded NodeId with namespace URI ({@code nsu=...;s=...}), stable across namespace
 *     index changes
 * @param browseName the BrowseName as {@code <namespace index>:<name>}
 * @param nodeClass Object, Variable, Method, View, ObjectType, VariableType, ReferenceType or DataType
 * @param path the first (shortest) browse path from a browse root
 * @param parentNodeId the node whose reference led here
 * @param parentNodeIds every node with a hierarchical reference to this one, in the order discovery
 *     met them (the first is {@code parentNodeId}); more than one when the node is reachable on
 *     several paths, e.g. a variable of a device that a Favorites folder also organizes
 * @param referenceType the reference from the parent, e.g. Organizes, HasComponent, HasProperty
 * @param typeDefinition the TypeDefinition of an Object or Variable, e.g. FolderType (null otherwise)
 * @param typeDefinitionId the TypeDefinition as expanded NodeId (null when there is none)
 * @param interfaces Interfaces of an Object (HasInterface, OPC UA Part 3 4.10), from the Object and
 *     its type and supertypes, as expanded NodeIds; empty for other nodes and when they were not read
 */
public record NodeSummary(
    String nodeId,
    String browseName,
    String displayName,
    String nodeClass,
    String path,
    String parentNodeId,
    List<String> parentNodeIds,
    String referenceType,
    String typeDefinition,
    String typeDefinitionId,
    List<String> interfaces) {

  public NodeSummary {
    parentNodeIds = parentNodeIds == null || parentNodeIds.isEmpty()
        ? (parentNodeId == null ? List.of() : List.of(parentNodeId))
        : List.copyOf(parentNodeIds);
    interfaces = interfaces == null ? List.of() : List.copyOf(interfaces);
  }
}
