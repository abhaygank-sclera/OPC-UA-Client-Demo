package com.example.opcuademo.client.handler;

import com.example.opcuademo.client.device.DeviceService.DeviceRef;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.StatusCodeInfo;
import java.time.Instant;
import java.util.List;

/**
 * One reading as handlers pass it on: the reading plus where it comes from (OPC UA server, browse
 * path, device), so the receiving application needs nothing else to show and store it.
 *
 * @param server endpoint URL of the OPC UA server the client was connected to
 * @param path the sensor's browse path, e.g. {@code Objects/Boilers/Boiler #1/PipeX001/FTX001/Output}: the
 *     one below its device when there is one, else the shortest
 * @param paths every browse path that reaches the sensor (a server may link it from several folders)
 * @param device the device the sensor belongs to, or null (variables below folders only)
 * @param value the value as JSON: number, boolean, text, list or object
 */
public record ForwardedReading(
    String server,
    String nodeId,
    String path,
    List<String> paths,
    String displayName,
    DeviceRef device,
    Object value,
    String dataType,
    String unit,
    Quality quality,
    StatusCodeInfo statusCode,
    Instant sourceTimestamp,
    Instant serverTimestamp,
    Instant receivedAt) {

  public static ForwardedReading of(String server, SensorReading reading, SensorDefinition sensor, DeviceRef device) {
    return new ForwardedReading(server, reading.nodeId(), path(sensor, device), sensor.paths(), reading.displayName(),
        device, reading.value(),
        reading.dataType(), reading.engineeringUnits(), reading.quality(), reading.statusCode(),
        reading.sourceTimestamp(), reading.serverTimestamp(), reading.receivedAt());
  }

  private static String path(SensorDefinition sensor, DeviceRef device) {
    if (sensor.paths().isEmpty()) {
      return sensor.browseName();
    }
    if (device != null && device.path() != null) {
      String prefix = device.path() + "/";
      for (String path : sensor.paths()) {
        if (path.startsWith(prefix)) {
          return path;
        }
      }
    }
    return sensor.paths().get(0);
  }
}
