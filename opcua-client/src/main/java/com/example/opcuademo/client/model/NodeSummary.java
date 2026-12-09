package com.example.opcuademo.client.model;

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
 * @param referenceType the reference from the parent, e.g. Organizes, HasComponent, HasProperty
 * @param typeDefinition the TypeDefinition of an Object or Variable, e.g. FolderType (null otherwise)
 */
public record NodeSummary(
    String nodeId,
    String browseName,
    String displayName,
    String nodeClass,
    String path,
    String parentNodeId,
    String referenceType,
    String typeDefinition) {}
