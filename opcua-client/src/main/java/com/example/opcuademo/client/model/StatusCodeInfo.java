package com.example.opcuademo.client.model;

/**
 * An OPC UA StatusCode as symbolic name and 32-bit hex value, e.g. {@code Bad_CommunicationError /
 * 0x80050000}.
 */
public record StatusCodeInfo(String name, String hex) {}
