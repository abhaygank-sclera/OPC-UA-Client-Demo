package com.example.opcuademo.client.handler;

import java.time.Instant;
import java.util.List;

/**
 * State of one handler.
 *
 * @param target where it sends to (for HTTP: the URL without user info and query)
 * @param headers the names of the headers it sends; their values are never shown
 * @param matchedSensors sensors whose readings it receives
 * @param sent readings delivered (2xx answer)
 * @param dropped readings given up because the buffer was full
 * @param buffered readings waiting to be sent
 * @param failedAttempts requests that failed (no answer, or not 2xx); each is retried
 * @param failing true from a failed request until the next success
 */
public record HandlerStatus(
    String name,
    String type,
    String target,
    List<String> headers,
    boolean enabled,
    int matchedSensors,
    long sent,
    long batches,
    long dropped,
    int buffered,
    long failedAttempts,
    boolean failing,
    Instant lastSuccessAt,
    Instant lastFailureAt,
    String lastError) {

  public HandlerStatus withMatchedSensors(int count) {
    return new HandlerStatus(name, type, target, headers, enabled, count, sent, batches, dropped, buffered,
        failedAttempts, failing, lastSuccessAt, lastFailureAt, lastError);
  }
}
