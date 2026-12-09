package com.example.opcuademo.client.activity;

import java.time.Instant;

/**
 * One line of the client's own log, as shown in the web UI.
 *
 * @param seq increasing sequence number, to merge the REST snapshot with the SSE stream
 * @param logger the simple class name of the logger
 * @param error type and message of an attached exception, or null
 */
public record LogEntry(
    long seq, Instant time, String level, String logger, String thread, String message, String error) {}
