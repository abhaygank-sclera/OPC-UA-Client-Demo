package com.example.opcuademo.dataapp;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * {@code dataapp.*} settings.
 *
 * @param databaseUrl H2 JDBC URL; a file database keeps the readings across restarts
 * @param apiKey when set, {@code POST /api/readings} needs it in the {@code X-Api-Key} header
 * @param retentionHours readings older than this are deleted
 * @param maxRows beyond this many readings the oldest are deleted
 * @param maxBatch largest number of readings accepted in one request
 */
@Validated
@ConfigurationProperties(prefix = "dataapp")
public record DataAppProperties(
    @NotBlank @DefaultValue("jdbc:h2:file:./data/app/readings") String databaseUrl,
    String apiKey,
    @Min(1) @DefaultValue("24") int retentionHours,
    @Min(1000) @DefaultValue("5000000") long maxRows,
    @Min(1) @DefaultValue("5000") int maxBatch,
    @Min(0) @DefaultValue("16384") int maxHistoryValueChars) {

  public boolean apiKeyRequired() {
    return apiKey != null && !apiKey.isBlank();
  }

  @Override
  public String toString() {
    return "DataAppProperties[databaseUrl=%s, apiKey=%s, retentionHours=%d, maxRows=%d, maxBatch=%d, maxHistoryValueChars=%d]"
        .formatted(databaseUrl, apiKeyRequired() ? "****" : "none", retentionHours, maxRows, maxBatch, maxHistoryValueChars);
  }
}
