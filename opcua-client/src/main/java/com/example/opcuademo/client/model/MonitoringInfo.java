package com.example.opcuademo.client.model;

/**
 * State of the MonitoredItem of one sensor.
 *
 * @param status MONITORED, FAILED, NOT_MONITORED, or LIMIT_REACHED when {@code
 *     opcua.subscription.max-monitored-items} left the variable out
 * @param revisedSamplingIntervalMs sampling interval granted by the server
 * @param revisedQueueSize queue size granted by the server
 * @param filter the DataChangeFilter that was requested
 * @param error StatusCode of a failed CreateMonitoredItems operation
 */
public record MonitoringInfo(
    String status,
    Double revisedSamplingIntervalMs,
    Long revisedQueueSize,
    String filter,
    StatusCodeInfo error) {

  public static MonitoringInfo notMonitored() {
    return new MonitoringInfo("NOT_MONITORED", null, null, null, null);
  }

  public static MonitoringInfo limitReached() {
    return new MonitoringInfo("LIMIT_REACHED", null, null, null, null);
  }
}
