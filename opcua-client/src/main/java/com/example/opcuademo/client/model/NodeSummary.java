package com.example.opcuademo.client.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * One node found by discovery, of any NodeClass: Objects and folders, Variables (including
 * properties), Methods, Views. Discovery records every node it reaches below the browse roots,
 * whether or not it can be monitored.
 *
 * <p>The last four components are onboarding attributes: they describe the node to an application
 * that stores it (e.g. an edge's asset list), and nothing in this client acts on them. They are
 * null (the argument lists empty) when they were not read or the read failed.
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
 * @param description the Description attribute of an Object, a Method or a Variable that may be
 *     monitored (not of properties)
 * @param eventNotifier the EventNotifier flags of an Object, e.g. {@code [SubscribeToEvents]}: it
 *     raises events or alarms when SubscribeToEvents is set
 * @param inputArguments the arguments of a Method (its InputArguments property); empty otherwise
 * @param outputArguments the results of a Method (its OutputArguments property); empty otherwise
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
    List<String> interfaces,
    String description,
    List<String> eventNotifier,
    List<MethodArgument> inputArguments,
    List<MethodArgument> outputArguments) {

  public NodeSummary {
    parentNodeIds = parentNodeIds == null || parentNodeIds.isEmpty()
        ? (parentNodeId == null ? List.of() : List.of(parentNodeId))
        : List.copyOf(parentNodeIds);
    interfaces = interfaces == null ? List.of() : List.copyOf(interfaces);
    eventNotifier = eventNotifier == null ? null : List.copyOf(eventNotifier);
    inputArguments = inputArguments == null ? List.of() : List.copyOf(inputArguments);
    outputArguments = outputArguments == null ? List.of() : List.copyOf(outputArguments);
  }

  /** A node without onboarding attributes. */
  public NodeSummary(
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
    this(nodeId, browseName, displayName, nodeClass, path, parentNodeId, parentNodeIds, referenceType, typeDefinition,
        typeDefinitionId, interfaces, null, null, null, null);
  }

  /** The IdType of the NodeId: Numeric, String, Guid or Opaque. */
  @JsonProperty(value = "identifierType", access = JsonProperty.Access.READ_ONLY)
  public String identifierType() {
    return IdentifierTypes.of(nodeId);
  }
}
