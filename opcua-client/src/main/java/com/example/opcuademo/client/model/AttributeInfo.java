package com.example.opcuademo.client.model;

/**
 * One attribute of a node, as returned by the Read service.
 *
 * @param name the attribute name, e.g. {@code AccessLevel}
 * @param attributeId the numeric AttributeId (1 NodeId ... 27 AccessLevelEx)
 * @param dataType the attribute's data type, e.g. {@code LocalizedText}; for Value the Variable's DataType
 * @param value the value as JSON (numbers, booleans, strings, lists, objects for structures)
 * @param text the value as a person reads it, e.g. {@code CurrentRead, CurrentWrite (3)}
 * @param status the StatusCode of the read when it is not Good (null when Good)
 */
public record AttributeInfo(String name, int attributeId, String dataType, Object value, String text, StatusCodeInfo status) {}
