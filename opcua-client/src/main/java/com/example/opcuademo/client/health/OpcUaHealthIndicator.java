package com.example.opcuademo.client.health;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.SubscriptionInfo;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * {@code /actuator/health} component "opcua": DOWN without an active session, OUT_OF_SERVICE while
 * the subscription is stale (no data and no keep-alive), UP otherwise.
 */
@Component("opcua")
public class OpcUaHealthIndicator implements HealthIndicator {

  private final OpcUaConnectionManager connection;
  private final SensorSubscriptionService subscription;
  private final SensorRegistry registry;

  public OpcUaHealthIndicator(OpcUaConnectionManager connection, SensorSubscriptionService subscription, SensorRegistry registry) {
    this.connection = connection;
    this.subscription = subscription;
    this.registry = registry;
  }

  @Override
  public Health health() {
    SubscriptionInfo sub = subscription.info();
    ConnectionInfo info = connection.snapshot(sub);
    Health.Builder builder;
    if (info.state() != ConnectionState.CONNECTED) {
      builder = Health.down();
      if (info.lastError() != null) {
        builder.withDetail("lastError", info.lastError());
      }
    } else if (sub.stale()) {
      builder = Health.outOfService().withDetail("reason", "subscription stale: nothing received for more than " + sub.staleThresholdMs() + " ms");
    } else {
      builder = Health.up();
    }
    return builder
        .withDetail("state", info.state())
        .withDetail("endpointUrl", info.endpointUrl() != null ? info.endpointUrl() : info.configuredEndpointUrl())
        .withDetail("security", info.securityPolicy() + "/" + info.securityMode())
        .withDetail("sensors", registry.size())
        .withDetail("monitoredItems", sub.monitoredItems())
        .withDetail("failedItems", sub.failedItems())
        .withDetail("reconnects", info.reconnects())
        .withDetail("lastNotificationAt", String.valueOf(sub.lastNotificationAt()))
        .build();
  }
}
