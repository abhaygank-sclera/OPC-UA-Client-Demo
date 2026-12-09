package com.example.opcuademo.client.model;

import java.time.Instant;

/** Result of an explicit Read service call of the Value attribute (not the cached subscription value). */
public record DataValueDto(
    String nodeId,
    Object value,
    String dataType,
    StatusCodeInfo statusCode,
    Quality quality,
    Instant sourceTimestamp,
    Instant serverTimestamp) {}
