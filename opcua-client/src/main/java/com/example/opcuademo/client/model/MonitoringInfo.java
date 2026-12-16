package com.example.opcuademo.client.model;

/**
 * State of the MonitoredItem of one sensor.
 *
 * @param status MONITORED, FAILED, NOT_MONITORED, LIMIT_REACHED when {@code
 *     opcua.subscription.max-monitored-items} left the variable out, or NOT_SELECTED when {@code
 *     opcua.subscription.monitor} is {@code claimed} and nothing asked for it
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

  /** Found by discovery, but with {@code opcua.subscription.monitor: claimed} no asset or page asked for it. */
  public static MonitoringInfo notSelected() {
    return new MonitoringInfo("NOT_SELECTED", null, null, null, null);
  }
}
