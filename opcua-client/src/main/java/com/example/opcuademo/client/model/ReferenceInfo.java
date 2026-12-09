package com.example.opcuademo.client.model;

/**
 * One reference of a node, in either direction.
 *
 * @param referenceType the reference type's name, e.g. {@code HasComponent}
 * @param forward true for a forward reference (this node to the target), false for an inverse one
 * @param nodeId the target's expanded NodeId
 * @param browseName the target's BrowseName as {@code <namespace index>:<name>}
 * @param typeDefinition the target's TypeDefinition, for Object and Variable targets
 */
public record ReferenceInfo(
    String referenceType,
    String referenceTypeId,
    boolean forward,
    String nodeId,
    String browseName,
    String displayName,
    String nodeClass,
    String typeDefinition) {}
