package com.example.opcuademo.client.model;

import java.time.Instant;

/**
 * One value notification of a sensor, mapped from an OPC UA DataValue.
 *
 * @param value the value as a JSON friendly Java object (null when the server sent no value)
 * @param statusCode the DataValue's StatusCode (name + hex)
 * @param sourceTimestamp when the value was sampled at the source (device/gateway)
 * @param serverTimestamp when the server last processed the value
 * @param receivedAt when this client received the notification
 */
public record SensorReading(
    String nodeId,
    String displayName,
    Object value,
    String dataType,
    StatusCodeInfo statusCode,
    Quality quality,
    Instant sourceTimestamp,
    Instant serverTimestamp,
    Instant receivedAt,
    String engineeringUnits) {}
