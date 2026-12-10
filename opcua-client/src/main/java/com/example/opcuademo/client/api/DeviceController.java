package com.example.opcuademo.client.api;

import com.example.opcuademo.client.device.DeviceService;
import com.example.opcuademo.client.device.DeviceService.DeviceDetails;
import com.example.opcuademo.client.device.DeviceService.DeviceList;
import com.example.opcuademo.client.device.DeviceService.DeviceValues;
import com.example.opcuademo.client.device.DeviceLiveService;
import com.example.opcuademo.client.device.DeviceLiveService.WatchResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Devices: the discovered variables grouped under the Object that owns them. {@code {nodeId}} is the
 * URL-encoded NodeId of the device Object in any accepted form.
 */
@RestController
@RequestMapping("/api/devices")
@Tag(name = "Devices", description = "Discovered devices with their properties and live values")
public class DeviceController {

  /** Body of {@code PUT /api/devices/live/{session}}: the NodeIds of the devices a page shows. */
  public record WatchRequest(@NotNull List<String> devices) {}

  private final DeviceService devices;
  private final DeviceLiveService live;

  public DeviceController(DeviceService devices, DeviceLiveService live) {
    this.devices = devices;
    this.live = live;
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

  @GetMapping(value = "/live", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  @Operation(summary = "Live values for one Devices page (SSE): event hello gives the session id; then reading, "
      + "connection, sensors and keepalive. Only readings of the devices set with PUT /live/{session} are sent.")
  public SseEmitter liveStream() {
    return live.open();
  }

  @PutMapping("/live/{session}")
  @Operation(summary = "Sets the devices a live stream shows; their variables are monitored while it shows them")
  public WatchResult watch(
      @Parameter(description = "Session id from the hello event") @PathVariable String session,
      @RequestBody WatchRequest request) {
    return live.watch(session, request.devices() == null ? List.of() : request.devices());
  }
}
