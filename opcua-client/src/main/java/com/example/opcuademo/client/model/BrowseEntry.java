package com.example.opcuademo.client.model;

/** One reference returned by {@code GET /api/browse} (one level of the address space). */
public record BrowseEntry(
    String nodeId,
    String browseName,
    String displayName,
    String nodeClass,
    String referenceType,
    String typeDefinition,
    boolean hasChildren,
    boolean sensor) {}
