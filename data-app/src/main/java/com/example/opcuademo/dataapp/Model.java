package com.example.opcuademo.dataapp;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The records of the data app's API. */
public final class Model {

  private Model() {}

  /** What a handler of the OPC UA client POSTs. */
  public record IncomingBatch(String handler, String source, Instant sentAt, @NotNull List<@Valid @NotNull IncomingReading> readings) {}

  public record Device(String nodeId, String displayName, String path) {}

  public record Status(String name, String hex) {}

  public record IncomingReading(
      String server,
      @NotBlank String nodeId,
      String path,
      List<String> paths,
      String displayName,
      Device device,
      JsonNode value,
      String dataType,
      String unit,
      String quality,
      Status statusCode,
      Instant sourceTimestamp,
      Instant serverTimestamp,
      Instant receivedAt) {}

  /**
   * A sensor with its latest reading.
   *
   * @param timestamp source timestamp of the latest reading, or the time the client received it
   * @param readings how many readings of it have been received
   */
  public record SensorRow(
      String server, String nodeId, String path, List<String> paths, String displayName, String dataType, String unit,
      Device device, String handler, JsonNode value, Double numeric, String quality, String status,
      Instant timestamp, Instant updatedAt, long readings) {}

  /** One stored reading of a sensor. */
  /**
   * One stored reading. {@code omittedChars} is set, and {@code value} null, when the value was longer than
   * {@code dataapp.max-history-value-chars}: then only its length is kept in the history.
   */
  public record Point(Instant timestamp, JsonNode value, Double numeric, String quality, String status, Integer omittedChars) {}

  public record History(String server, String nodeId, Instant from, int limit, boolean truncated, List<Point> points) {}

  public record HandlerStats(String source, long batches, long readings, Instant lastAt) {}

  public record Stats(
      long sensors, long readings, Instant oldest, Instant newest, Long databaseBytes, int retentionHours, long maxRows,
      Instant lastIngestAt, long received, long stored, Map<String, HandlerStats> handlers) {}

  public record IngestResult(int received, int stored, int duplicates) {}
}
