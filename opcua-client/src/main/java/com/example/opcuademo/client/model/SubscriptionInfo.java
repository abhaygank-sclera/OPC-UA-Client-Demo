package com.example.opcuademo.client.model;

import java.time.Instant;

/**
 * Requested and server-revised subscription settings plus runtime health of the subscription.
 *
 * @param maxMonitoredItems opcua.subscription.max-monitored-items
 * @param notMonitoredBeyondLimit variables selected by discovery but left unmonitored by that limit
 */
public record SubscriptionInfo(
    Long subscriptionId,
    double requestedPublishingIntervalMs,
    Double revisedPublishingIntervalMs,
    long requestedLifetimeCount,
    Long revisedLifetimeCount,
    long requestedMaxKeepAliveCount,
    Long revisedMaxKeepAliveCount,
    long maxNotificationsPerPublish,
    double samplingIntervalMs,
    long queueSize,
    boolean discardOldest,
    String trigger,
    String deadbandType,
    double deadbandValue,
    int monitoredItems,
    int failedItems,
    Instant createdAt,
    Instant lastKeepAliveAt,
    Instant lastNotificationAt,
    boolean stale,
    Long staleThresholdMs,
    long recreations,
    long transfers,
    long notificationsReceived,
    int maxMonitoredItems,
    int notMonitoredBeyondLimit) {}
