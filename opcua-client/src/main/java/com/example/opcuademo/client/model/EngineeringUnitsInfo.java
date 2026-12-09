package com.example.opcuademo.client.model;

/**
 * The EUInformation structure of an EngineeringUnits property. When {@code namespaceUri} is the
 * UNECE CEFACT namespace, {@code unitId} is the packed UNECE common code.
 */
public record EngineeringUnitsInfo(String displayName, String description, Integer unitId, String namespaceUri) {}
