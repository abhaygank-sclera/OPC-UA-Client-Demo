package com.example.opcuademo.client.model;

import java.util.List;

/**
 * One argument of a Method, from its InputArguments or OutputArguments property (an Argument
 * structure, OPC UA Part 3 8.6).
 *
 * @param dataType the DataType's name, e.g. {@code Double}
 * @param dataTypeId the DataType as expanded NodeId, e.g. {@code i=11}
 * @param valueRank -1 for a scalar, 1 or more for an array of that many dimensions (Part 3 5.6.2)
 * @param arrayDimensions the length of each dimension of an array (0: any length); null for a scalar
 */
public record MethodArgument(
    String name,
    String dataType,
    String dataTypeId,
    Integer valueRank,
    List<Long> arrayDimensions,
    String description) {}
