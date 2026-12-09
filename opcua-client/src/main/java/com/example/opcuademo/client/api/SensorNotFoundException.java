package com.example.opcuademo.client.api;

/** No sensor with the given NodeId was discovered. */
public class SensorNotFoundException extends RuntimeException {

  public SensorNotFoundException(String nodeId) {
    super("No sensor with NodeId '" + nodeId + "' (see GET /api/sensors, or POST /api/discovery/run)");
  }
}
