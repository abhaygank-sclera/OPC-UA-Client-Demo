package com.example.opcuademo.client.api;

import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceDetails;
import com.example.opcuademo.client.device.DeviceService.DeviceList;
import com.example.opcuademo.client.device.DeviceService.DeviceValues;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Devices: the discovered variables grouped under the Object that owns them. {@code {nodeId}} is the
 * URL-encoded NodeId of the device Object in any accepted form.
 */
@RestController
@RequestMapping("/api/devices")
@Tag(name = "Devices", description = "Discovered devices with their properties and live values")
public class DeviceController {

  private final DeviceService devices;

  public DeviceController(DeviceService devices) {
    this.devices = devices;
  }

  @GetMapping
  @Operation(summary = "Every device: the nearest non-folder Object above discovered variables, with counts")
  public DeviceList list() {
    return devices.list();
  }

  @GetMapping("/{nodeId}")
  @Operation(summary = "One device: its attributes, properties and data variables, with values read fresh")
  public DeviceDetails device(@Parameter(description = "URL-encoded NodeId of the device") @PathVariable String nodeId) {
    return devices.details(nodeId);
  }

  @GetMapping("/{nodeId}/values")
  @Operation(summary = "Fresh values of all of a device's properties and data variables, in one batched Read")
  public DeviceValues values(@Parameter(description = "URL-encoded NodeId of the device") @PathVariable String nodeId) {
    return devices.values(nodeId);
  }
}
