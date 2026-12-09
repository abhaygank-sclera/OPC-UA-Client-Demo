package com.example.opcuademo.client.api;

import com.example.opcuademo.client.discovery.SensorDiscoveryService;
import com.example.opcuademo.client.model.DiscoverySummary;
import com.example.opcuademo.client.model.SubscriptionInfo;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.concurrent.TimeUnit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/discovery")
@Tag(name = "Discovery", description = "Address-space crawl that finds the sensors")
public class DiscoveryController {

  /** Result of a discovery run and the subscription after its MonitoredItems were updated. */
  public record DiscoveryRunResponse(DiscoverySummary summary, SubscriptionInfo subscription) {}

  /**
   * Last discovery result, where the current sensors came from, and how added or removed nodes are
   * noticed.
   */
  public record DiscoveryStatus(
      boolean running,
      String sensorSource,
      DiscoverySummary lastSummary,
      String lastFailure,
      ChangeDetectionStatus changeDetection) {}

  /**
   * @param modelChangeEvents whether the server accepted the model change event subscription
   */
  public record ChangeDetectionStatus(String modelChangeEvents, SensorDiscoveryService.ChangeDetection details) {}

  private final SensorDiscoveryService discovery;
  private final SensorSubscriptionService subscription;

  public DiscoveryController(SensorDiscoveryService discovery, SensorSubscriptionService subscription) {
    this.discovery = discovery;
    this.subscription = subscription;
  }

  @PostMapping("/run")
  @Operation(
      summary = "Crawl the address space again and add/remove MonitoredItems accordingly",
      description = "Runs by itself every opcua.discovery.rescan-interval and after model change events; "
          + "waits for a running background rescan to finish first.")
  public DiscoveryRunResponse run() throws Exception {
    DiscoverySummary summary = discovery.runDiscovery("api");
    SubscriptionInfo info = subscription.synchronize().get(60, TimeUnit.SECONDS);
    return new DiscoveryRunResponse(summary, info);
  }

  @GetMapping
  @Operation(summary = "Status and summary of the last discovery run")
  public DiscoveryStatus status() {
    return new DiscoveryStatus(
        discovery.isRunning(),
        discovery.sensorSource(),
        discovery.lastSummary().orElse(null),
        discovery.lastFailure().orElse(null),
        new ChangeDetectionStatus(subscription.modelChangeWatch(), discovery.changeDetection()));
  }
}
