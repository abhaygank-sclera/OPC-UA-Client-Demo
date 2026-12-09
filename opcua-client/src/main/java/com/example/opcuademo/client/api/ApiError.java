package com.example.opcuademo.client.api;

import com.example.opcuademo.client.model.StatusCodeInfo;
import java.time.Instant;

/**
 * Error body of every failed API call.
 *
 * @param opcUaStatus the OPC UA StatusCode behind the error, when there is one
 */
public record ApiError(
    Instant timestamp, int status, String error, String message, String path, StatusCodeInfo opcUaStatus) {}
