package com.example.opcuademo.client.device;

/** No device has the requested NodeId (answered with 404). */
public class DeviceNotFoundException extends RuntimeException {

  public DeviceNotFoundException(String nodeId) {
    super("No device with NodeId '" + nodeId + "' (see GET /api/devices)");
  }
}
