package com.example.opcuademo.client.subscription;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.config.MonitorSelection;
import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionFailureHints;
import com.example.opcuademo.client.connection.ConnectionStateChangedEvent;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaSessionActivatedEvent;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.discovery.SensorsChangedEvent;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.MonitoringInfo;
import com.example.opcuademo.client.model.Quality;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.SensorReading;
import com.example.opcuademo.client.model.SubscriptionInfo;
import com.example.opcuademo.client.model.ValueKind;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.MonitoredItemServiceOperationResult;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Keeps one OPC UA Subscription with one MonitoredItem per sensor: every discovered and claimed one
 * with {@code opcua.subscription.monitor: all}, only the claimed ones (the points of the assets added
 * in VDMS, the variables open Devices pages show) with {@code claimed}. Adding or removing an asset
 * creates or deletes just its items in this one subscription.
 *
 * <p><b>Subscription</b>: the server samples every MonitoredItem at its (revised) sampling
 * interval, queues changes and sends them in a NotificationMessage once per publishing interval
 * in answer to the client's Publish requests. If nothing changed for {@code maxKeepAliveCount}
 * intervals it sends an empty keep-alive message instead; if the client sends no Publish request
 * for {@code lifetimeCount} intervals the server deletes the subscription.
 *
 * <p><b>Reconnects</b>: when the connection drops, Milo reconnects by itself. If it can re-activate
 * the old session the subscription simply continues; if a new session had to be created, Milo
 * calls TransferSubscriptions. When the transfer fails (e.g. the server restarted) or the
 * subscription timed out on the server ({@code Bad_Timeout}), this service creates a new
 * subscription with all items and logs which case happened.
 *
 * <p><b>Address-space changes</b>: when discovery adds, removes or changes sensors, only those
 * MonitoredItems are created or deleted. The subscription also holds one event MonitoredItem on the
 * Server object for the server's model change events (if it supports them), which it forwards as
 * {@link com.example.opcuademo.client.discovery.AddressSpaceChangedEvent} so discovery can rescan.
 *
 * <p><b>Threads</b>: Milo delivers notifications on its own threads, which must never block. The
 * callbacks only enqueue work: subscription and item changes run on the serial
 * "opcua-subscription-control" thread, value mapping and event publishing on "opcua-data".
 */
@Service
public class SensorSubscriptionService implements SmartLifecycle {

  /** Starts after (and stops before) {@link OpcUaConnectionManager}, so the subscription is deleted before the session closes. */
  public static final int PHASE = OpcUaConnectionManager.PHASE + 100;

  private static final Logger log = LoggerFactory.getLogger(SensorSubscriptionService.class);
  private static final int DATA_QUEUE_CAPACITY = 100_000;
  private static final int PER_ITEM_INFO_LOG_LIMIT = 100;
  private static final Set<Long> FILTER_ERRORS =
      Set.of(
          StatusCodes.Bad_MonitoredItemFilterUnsupported,
          StatusCodes.Bad_MonitoredItemFilterInvalid,
          StatusCodes.Bad_DeadbandFilterInvalid,
          StatusCodes.Bad_FilterNotAllowed);

  private final OpcUaClientProperties.Subscription config;
  private final OpcUaConnectionManager connection;
  private final SensorRegistry registry;
  private final ReadingStore store;
  private final ApplicationEventPublisher events;
  private final OpcUaMetrics metrics;

  private final ExecutorService control = Executors.newSingleThreadExecutor(named("opcua-subscription-control"));
  private final ThreadPoolExecutor data =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(DATA_QUEUE_CAPACITY), named("opcua-data"));
  private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(named("opcua-subscription-watchdog"));

  /** Created MonitoredItems by sensor NodeId; changed only on the control thread. */
  private final Map<String, OpcUaMonitoredItem> items = new ConcurrentHashMap<>();
  private final Map<String, MonitoringInfo> monitoring = new ConcurrentHashMap<>();
  /** The filter each item was created for; a sensor whose DataType changes needs a different one. */
  private final Map<String, String> requestedFilters = new ConcurrentHashMap<>();
  private volatile DataValueMapper.Decoder decoder;
  private volatile OpcUaClient decoderClient;
  /** Variables selected by discovery but not monitored because of max-monitored-items. */
  private volatile int overLimit;
  private final boolean watchModelChanges;
  private volatile String modelChangeWatch = "not subscribed yet";
  private final AtomicLong recreations = new AtomicLong();
  private final AtomicLong transfers = new AtomicLong();
  private final AtomicLong droppedNotifications = new AtomicLong();

  private volatile OpcUaSubscription subscription;
  private volatile Long subscriptionId;
  private volatile Instant createdAt;
  private volatile Instant lastActivationAt;
  private volatile Instant lastKeepAliveAt;
  private volatile Instant lastNotificationAt;
  private volatile boolean stale;
  private volatile String pendingRecreateReason;
  private volatile boolean running;

  public SensorSubscriptionService(
      OpcUaClientProperties props,
      OpcUaConnectionManager connection,
      SensorRegistry registry,
      ReadingStore store,
      ApplicationEventPublisher events,
      OpcUaMetrics metrics) {
    this.config = props.subscription();
    this.watchModelChanges = props.discovery().watchModelChanges();
    this.connection = connection;
    this.registry = registry;
    this.store = store;
    this.events = events;
    this.metrics = metrics;
    data.setRejectedExecutionHandler((task, executor) -> {
      if (droppedNotifications.incrementAndGet() % 1000 == 1) {
        log.warn("Data queue full ({} entries): notifications are being dropped ({} so far)",
            DATA_QUEUE_CAPACITY, droppedNotifications.get());
      }
    });
    metrics.gauge("opcua.monitored.items", "MonitoredItems created on the server", items::size);
  }

  // region lifecycle

  @Override
  public void start() {
    running = true;
    watchdog.scheduleAtFixedRate(this::checkStale, config.staleCheckIntervalMs(), config.staleCheckIntervalMs(), TimeUnit.MILLISECONDS);
  }

  /** Deletes the subscription (and with it all MonitoredItems) on the server. */
  @Override
  public void stop() {
    running = false;
    try {
      control.submit(this::deleteSubscription).get(5, TimeUnit.SECONDS);
    } catch (Exception e) {
      log.debug("Subscription cleanup did not finish: {}", e.toString());
    }
    control.shutdownNow();
    watchdog.shutdownNow();
    data.shutdown();
    try {
      data.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return PHASE;
  }

  private void deleteSubscription() {
    OpcUaSubscription s = subscription;
    subscription = null;
    items.clear();
    if (s == null) {
      return;
    }
    s.setSubscriptionListener(null);
    if (s.getSyncState() != OpcUaSubscription.SyncState.INITIAL && connection.getClient().isPresent()) {
      try {
        s.delete();
        log.info("Deleted subscription {} and its MonitoredItems", subscriptionId);
      } catch (UaException e) {
        log.info("Could not delete subscription {}: {}", subscriptionId, ConnectionFailureHints.describe(e));
      }
    }
  }

  // endregion

  // region events (published on other threads; only enqueue here)

  @EventListener
  public void onSessionActivated(OpcUaSessionActivatedEvent event) {
    lastActivationAt = Instant.now();
    submit(() -> handleSessionActivated(event));
  }

  @EventListener
  public void onSensorsChanged(SensorsChangedEvent event) {
    submit(() -> synchronizeItems("sensors changed (" + event.getTrigger() + ")"));
  }

  /**
   * No session any more: disconnected on request from the web page, or no endpoint matched. The
   * server deleted the subscription with the session, so it is dropped here too.
   */
  @EventListener
  public void onConnectionState(ConnectionStateChangedEvent event) {
    if (event.getCurrent() == ConnectionState.DISCONNECTED && event.getPrevious() != ConnectionState.DISCONNECTED) {
      submit(() -> dropSubscription("the session was closed"));
    }
  }

  /**
   * The web page connects the client elsewhere; the old session is already closed, and with it the
   * server deleted the subscription. It is dropped here before discovery changes the sensors
   * ({@code @Order(1)}), and a new one is created when the new session is active.
   */
  @EventListener
  @Order(1)
  public void onTargetChanged(ConnectionTargetChangedEvent event) {
    String reason = event.isServerChanged()
        ? "the client was switched to " + event.getCurrent().endpointUrl()
        : "the connection settings changed (" + event.getCurrent().describe() + ")";
    submit(() -> dropSubscription(reason));
  }

  /**
   * Completes once every change requested so far (e.g. by a discovery run) has been applied to the
   * subscription; the control thread is serial, so this task runs after them.
   */
  public CompletableFuture<SubscriptionInfo> synchronize() {
    try {
      return CompletableFuture.supplyAsync(this::info, control);
    } catch (RejectedExecutionException e) {
      return CompletableFuture.completedFuture(info());
    }
  }

  private void submit(Runnable task) {
    try {
      control.execute(() -> {
        try {
          task.run();
        } catch (RuntimeException e) {
          log.warn("Subscription task failed: {}", ConnectionFailureHints.describe(e), e);
        }
      });
    } catch (RejectedExecutionException ignored) {
      // shutting down
    }
  }

  // endregion

  // region subscription management (control thread)

  private void handleSessionActivated(OpcUaSessionActivatedEvent event) {
    if (!running && subscription == null && event.isReconnect()) {
      return;
    }
    if (!event.isSameSession()) {
      decoder = null; // the server may have restarted with other structure types
    }
    OpcUaClient client = event.getClient();
    OpcUaSubscription s = subscription;
    if (s == null || s.getClient() != client) {
      createSubscription(client, "initial subscription");
      return;
    }
    if (s.getSyncState() == OpcUaSubscription.SyncState.INITIAL) {
      String reason = pendingRecreateReason;
      if (reason == null) {
        if (event.isSameSession()) {
          reason = "the subscription no longer exists on the server";
        } else if (event.isServerRestarted()) {
          reason = "the server restarted, so subscription " + subscriptionId + " is gone; NodeIds are resolved "
              + "against the new NamespaceArray and discovery rescans for changed identifiers";
        } else {
          reason = "the server could not transfer subscription " + subscriptionId
              + " to the new session (TransferSubscriptions failed)";
        }
      }
      recreate(client, reason);
      return;
    }
    if (event.isSameSession()) {
      log.info("Session re-activated: subscription {} continues; missed notifications are republished by the server", subscriptionId);
    } else {
      transfers.incrementAndGet();
      log.info("Subscription {} was transferred to the new session {} (TransferSubscriptions succeeded)",
          subscriptionId, event.getSessionId());
    }
  }

  /** Forgets the subscription of a closed session without any service call. */
  private void dropSubscription(String reason) {
    OpcUaSubscription s = subscription;
    subscription = null;
    if (s != null) {
      s.setSubscriptionListener(null);
      log.info("Dropped subscription {} with {} MonitoredItems because {}; a new one is created when the new session "
          + "is active", subscriptionId, items.size(), reason);
    }
    subscriptionId = null;
    createdAt = null;
    stale = false;
    pendingRecreateReason = null;
    items.clear();
    monitoring.clear();
    requestedFilters.clear();
    overLimit = 0;
    decoder = null;
    decoderClient = null;
    modelChangeWatch = "not subscribed yet";
  }

  private void recreate(OpcUaClient client, String reason) {
    recreations.incrementAndGet();
    log.warn("Recreating the subscription with {} MonitoredItems because {}", items.size(), reason);
    OpcUaSubscription old = subscription;
    if (old != null) {
      old.setSubscriptionListener(null);
    }
    createSubscription(client, "recreated");
  }

  /** Called from Milo callbacks via the control thread when the subscription is gone. */
  private void recreateIfGone(OpcUaSubscription affected, String reason) {
    OpcUaSubscription s = subscription;
    if (s != affected) {
      log.info("Ignoring '{}' for a subscription that was already replaced", reason);
      return;
    }
    Optional<OpcUaClient> client = connection.getClient();
    if (client.isEmpty()) {
      log.debug("{}; the subscription is recreated when the session is active again", reason);
      return;
    }
    if (s.getSyncState() == OpcUaSubscription.SyncState.INITIAL) {
      recreate(client.get(), reason);
    }
  }

  private void createSubscription(OpcUaClient client, String reason) {
    pendingRecreateReason = null;
    items.clear();
    monitoring.clear();
    requestedFilters.clear();

    OpcUaSubscription s = new OpcUaSubscription(client, config.publishingIntervalMs());
    s.setLifetimeAndKeepAliveCalculated(false); // use the configured counts as they are
    s.setLifetimeCount(uint(config.lifetimeCount()));
    s.setMaxKeepAliveCount(uint(config.maxKeepAliveCount()));
    s.setMaxNotificationsPerPublish(uint(config.maxNotificationsPerPublish()));
    s.setPriority(ubyte(config.priority()));
    s.setMaxMonitoredItemsPerCall(uint(config.batchSize()));
    s.setSubscriptionListener(new Listener(s));
    try {
      s.create();
    } catch (UaException e) {
      log.error("CreateSubscription failed: {}. It is retried on the next session activation.", ConnectionFailureHints.describe(e));
      subscription = null;
      return;
    }
    subscription = s;
    subscriptionId = s.getSubscriptionId().map(Number::longValue).orElse(null);
    createdAt = Instant.now();
    stale = false;

    log.info(
        "Subscription {} created ({}): publishing interval {} ms (requested {}), lifetime count {} (requested {}), "
            + "max keep-alive count {} (requested {}), max notifications per publish {}, priority {}; "
            + "stale threshold {} ms",
        subscriptionId, reason,
        s.getRevisedPublishingInterval().orElse(null), config.publishingIntervalMs(),
        s.getRevisedLifetimeCount().orElse(null), config.lifetimeCount(),
        s.getRevisedMaxKeepAliveCount().orElse(null), config.maxKeepAliveCount(),
        config.maxNotificationsPerPublish(), config.priority(), staleThresholdMs());

    synchronizeItems(reason);
    watchModelChanges(s);
  }

  /**
   * Brings the MonitoredItems in line with the registry: creates items for new sensors, deletes
   * those of removed sensors, and re-creates the items of sensors whose filter has to change (e.g.
   * a variable whose DataType became numeric now gets the deadband). Unchanged items are left alone,
   * so their values keep flowing.
   */
  private void synchronizeItems(String reason) {
    OpcUaSubscription s = subscription;
    if (s == null || s.getSyncState() == OpcUaSubscription.SyncState.INITIAL) {
      log.debug("No subscription yet; {} sensors are monitored once it exists", registry.size());
      return;
    }
    // On-demand variables first (a user is looking at them), then the discovered ones by browse path;
    // beyond max-monitored-items nothing is monitored, so one very large server cannot exhaust the
    // client or the server. With monitor: claimed only the on-demand ones (assets added in VDMS, open
    // Devices pages): adding an asset appends its items to this subscription, removing it deletes them.
    List<SensorDefinition> selected = config.monitor() == MonitorSelection.CLAIMED
        ? registry.claimed()
        : registry.prioritized();
    int max = config.maxMonitoredItems();
    Map<String, SensorDefinition> desired = new LinkedHashMap<>();
    selected.stream().limit(max).forEach(d -> desired.put(d.nodeId(), d));
    List<String> beyondLimit = selected.stream().skip(max).map(SensorDefinition::nodeId).toList();

    List<String> toRemove = items.keySet().stream().filter(k -> !desired.containsKey(k)).toList();
    List<SensorDefinition> toRecreate = desired.values().stream()
        .filter(d -> items.containsKey(d.nodeId()))
        .filter(d -> !describe(filterFor(d)).equals(requestedFilters.get(d.nodeId())))
        .toList();
    List<SensorDefinition> toAdd = desired.values().stream().filter(d -> !items.containsKey(d.nodeId())).toList();
    if (toRemove.isEmpty() && toAdd.isEmpty() && toRecreate.isEmpty()) {
      markBeyondLimit(beyondLimit, max);
      return;
    }
    removeItems(s, toRemove, "no longer selected");
    removeItems(s, toRecreate.stream().map(SensorDefinition::nodeId).toList(), "to be re-created with a new filter");
    List<SensorDefinition> create = new ArrayList<>(toAdd);
    create.addAll(toRecreate);
    int failed = addItems(s, create);
    markBeyondLimit(beyondLimit, max);
    log.info(
        "Subscription {}: {} MonitoredItems ({} added, {} removed, {} re-created, {} failed) - {}",
        subscriptionId, items.size(), toAdd.size(), toRemove.size(), toRecreate.size(), failed, reason);
  }

  /**
   * Records the variables left unmonitored by {@code max-monitored-items}, and forgets the state of
   * variables discovery no longer reports.
   */
  private void markBeyondLimit(List<String> beyondLimit, int max) {
    monitoring.keySet().removeIf(k -> !items.containsKey(k) && !registry.contains(k));
    beyondLimit.forEach(k -> monitoring.put(k, MonitoringInfo.limitReached()));
    if (beyondLimit.size() != overLimit) {
      if (beyondLimit.isEmpty()) {
        log.info("All selected variables are monitored again (opcua.subscription.max-monitored-items={})", max);
      } else {
        log.warn("{} of {} selected variables are not monitored: opcua.subscription.max-monitored-items={}. "
                + "Raise the limit, or narrow opcua.discovery.browse-roots / exclude-paths.",
            beyondLimit.size(), registry.size(), max);
      }
      overLimit = beyondLimit.size();
    }
  }

  private void removeItems(OpcUaSubscription s, List<String> keys, String why) {
    if (keys.isEmpty()) {
      return;
    }
    List<OpcUaMonitoredItem> removed = new ArrayList<>();
    for (String key : keys) {
      OpcUaMonitoredItem item = items.remove(key);
      monitoring.remove(key);
      requestedFilters.remove(key);
      if (item != null) {
        removed.add(item);
      }
    }
    s.removeMonitoredItems(removed);
    for (MonitoredItemServiceOperationResult r : s.deleteMonitoredItems()) {
      if (!r.isGood()) {
        log.warn("DeleteMonitoredItems for {} failed: {}", r.monitoredItem().getUserObject().orElse("?"),
            ConnectionFailureHints.statusName(status(r)));
      }
    }
    log.info("Deleted the MonitoredItems of {} sensors {}: {}", keys.size(), why, keys);
  }

  /**
   * Adds an event MonitoredItem on the Server object that receives the server's model change
   * events, so discovery can rescan as soon as nodes are added or deleted. Servers that do not
   * support it reject the item; the periodic rescan covers them.
   */
  private void watchModelChanges(OpcUaSubscription s) {
    if (!watchModelChanges) {
      modelChangeWatch = "off (opcua.discovery.watch-model-changes=false)";
      return;
    }
    OpcUaMonitoredItem item = OpcUaMonitoredItem.newEventItem(NodeIds.Server, ModelChangeEvents.filter());
    item.setQueueSize(uint(100));
    item.setDiscardOldest(true);
    s.addMonitoredItem(item);
    MonitoredItemServiceOperationResult result;
    try {
      List<MonitoredItemServiceOperationResult> results = s.createMonitoredItems(i -> i == item);
      result = results.isEmpty() ? null : results.get(0);
    } catch (RuntimeException e) {
      result = null;
      log.debug("CreateMonitoredItems for the model change events failed: {}", e.getMessage());
    }
    if (result != null && result.isGood()) {
      modelChangeWatch = "subscribed";
      log.info("Subscription {}: listening for model change events on the Server object; added or removed nodes "
          + "trigger a rescan right away", subscriptionId);
      return;
    }
    String status = result == null ? "no result" : ConnectionFailureHints.statusName(status(result));
    modelChangeWatch = "not supported by the server (" + status + ")";
    log.info("The server does not accept a model change event subscription ({}); added or removed nodes are found "
        + "by the periodic rescan", status);
    s.removeMonitoredItem(item);
    s.deleteMonitoredItems();
  }

  /** "subscribed", "not supported by the server (...)", "off (...)" or "not subscribed yet". */
  public String modelChangeWatch() {
    return modelChangeWatch;
  }

  /** @return the number of sensors that could not be monitored */
  private int addItems(OpcUaSubscription s, List<SensorDefinition> sensors) {
    int failed = 0;
    boolean verbose = sensors.size() <= PER_ITEM_INFO_LOG_LIMIT;
    for (int from = 0; from < sensors.size(); from += config.batchSize()) {
      List<SensorDefinition> batch = sensors.subList(from, Math.min(sensors.size(), from + config.batchSize()));
      List<SensorDefinition> retry = new ArrayList<>();
      failed += createBatch(s, batch, true, retry, verbose);
      if (!retry.isEmpty()) {
        log.info("Retrying {} MonitoredItems without a deadband filter", retry.size());
        failed += createBatch(s, retry, false, new ArrayList<>(), verbose);
      }
    }
    return failed;
  }

  private int createBatch(OpcUaSubscription s, List<SensorDefinition> batch, boolean withFilter,
      List<SensorDefinition> retry, boolean verbose) {
    Map<OpcUaMonitoredItem, SensorDefinition> pending = new HashMap<>();
    int failed = 0;
    for (SensorDefinition sensor : batch) {
      NodeId nodeId;
      try {
        nodeId = NodeIdMapper.toNodeId(sensor.nodeId(), s.getClient().getNamespaceTable());
      } catch (IllegalArgumentException e) {
        failed++;
        monitoring.put(sensor.nodeId(), new MonitoringInfo("FAILED", null, null, null,
            DataValueMapper.statusCodeInfo(new StatusCode(StatusCodes.Bad_NodeIdUnknown))));
        log.warn("Cannot monitor {}: {}", sensor.nodeId(), e.getMessage());
        continue;
      }
      OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(nodeId, MonitoringMode.Reporting);
      item.setSamplingInterval(config.samplingIntervalMs());
      item.setQueueSize(uint(config.queueSize()));
      item.setDiscardOldest(config.discardOldest());
      item.setFilter(withFilter ? filterFor(sensor) : null);
      item.setUserObject(sensor.nodeId());
      pending.put(item, sensor);
    }
    if (pending.isEmpty()) {
      return failed;
    }
    s.addMonitoredItems(List.copyOf(pending.keySet()));
    List<MonitoredItemServiceOperationResult> results = s.createMonitoredItems(pending::containsKey);

    List<OpcUaMonitoredItem> rejected = new ArrayList<>();
    for (MonitoredItemServiceOperationResult r : results) {
      OpcUaMonitoredItem item = r.monitoredItem();
      SensorDefinition sensor = pending.get(item);
      if (sensor == null) {
        continue;
      }
      String filter = describe(item.getFilter());
      if (r.isGood()) {
        Double sampling = item.getRevisedSamplingInterval().orElse(null);
        Long queue = item.getRevisedQueueSize().map(Number::longValue).orElse(null);
        items.put(sensor.nodeId(), item);
        requestedFilters.put(sensor.nodeId(), describe(filterFor(sensor)));
        monitoring.put(sensor.nodeId(), new MonitoringInfo("MONITORED", sampling, queue, filter, null));
        String message = "Monitoring {} ({}): sampling interval {} ms (requested {}), queue size {} (requested {}), {}";
        Object[] args = {firstPath(sensor), sensor.nodeId(), sampling, config.samplingIntervalMs(), queue, config.queueSize(), filter};
        if (verbose) {
          log.info(message, args);
        } else {
          log.debug(message, args);
        }
        continue;
      }
      StatusCode status = status(r);
      rejected.add(item);
      if (withFilter && item.getFilter() != null && FILTER_ERRORS.contains(status.value() & 0xFFFF0000L)) {
        log.info("Server rejected the filter for {} ({}): {}", firstPath(sensor), filter, ConnectionFailureHints.statusName(status));
        retry.add(sensor);
      } else {
        failed++;
        monitoring.put(sensor.nodeId(), new MonitoringInfo("FAILED", null, null, filter, DataValueMapper.statusCodeInfo(status)));
        log.warn("CreateMonitoredItems failed for {} ({}): {}", firstPath(sensor), sensor.nodeId(), ConnectionFailureHints.statusName(status));
      }
    }
    if (!rejected.isEmpty()) {
      // Items that were never created are only dropped locally; no service call is made.
      s.removeMonitoredItems(rejected);
      s.deleteMonitoredItems();
    }
    return failed;
  }

  /**
   * DataChangeFilter of a sensor. The trigger applies to all items; a deadband only to numeric
   * values. A Percent deadband is relative to the EURange, so it is only requested when the
   * sensor has one.
   */
  DataChangeFilter filterFor(SensorDefinition sensor) {
    DeadbandType type = config.deadbandType();
    boolean numeric = sensor.valueKind() == ValueKind.NUMERIC;
    if (!numeric || type == DeadbandType.None || (type == DeadbandType.Percent && sensor.euRange() == null)) {
      return new DataChangeFilter(config.trigger(), uint(DeadbandType.None.getValue()), 0.0);
    }
    return new DataChangeFilter(config.trigger(), uint(type.getValue()), config.deadbandValue());
  }

  private static String describe(Object filter) {
    if (filter instanceof DataChangeFilter dcf) {
      DeadbandType type = DeadbandType.from(dcf.getDeadbandType().intValue());
      String deadband = type == null || type == DeadbandType.None ? "no deadband" : type + " deadband " + dcf.getDeadbandValue();
      return "trigger " + dcf.getTrigger() + ", " + deadband;
    }
    return "server default filter";
  }

  private static StatusCode status(MonitoredItemServiceOperationResult r) {
    StatusCode service = r.serviceResult();
    if (service != null && !service.isGood()) {
      return service;
    }
    return r.operationResult().orElse(StatusCode.BAD);
  }

  private static String firstPath(SensorDefinition sensor) {
    return sensor.paths().isEmpty() ? sensor.browseName() : sensor.paths().get(0);
  }

  // endregion

  // region notifications (Milo threads -> data thread)

  /** Milo callbacks; each only records a timestamp or enqueues work. */
  private final class Listener implements OpcUaSubscription.SubscriptionListener {

    private final OpcUaSubscription owner;

    Listener(OpcUaSubscription owner) {
      this.owner = owner;
    }

    @Override
    public void onDataReceived(OpcUaSubscription s, List<OpcUaMonitoredItem> notified, List<DataValue> values) {
      Instant receivedAt = Instant.now();
      List<String> keys = new ArrayList<>(notified.size());
      for (OpcUaMonitoredItem item : notified) {
        keys.add((String) item.getUserObject().orElse(null));
      }
      List<DataValue> copy = List.copyOf(values);
      try {
        data.execute(() -> handleData(owner, keys, copy, receivedAt));
      } catch (RejectedExecutionException ignored) {
        // counted by the rejection handler, or shutting down
      }
    }

    @Override
    public void onEventReceived(OpcUaSubscription s, List<OpcUaMonitoredItem> notified, List<Variant[]> fields) {
      List<Variant[]> copy = List.copyOf(fields);
      OpcUaClient client = s.getClient();
      try {
        data.execute(() -> copy.forEach(f -> events.publishEvent(ModelChangeEvents.toEvent(SensorSubscriptionService.this, f, client))));
      } catch (RejectedExecutionException ignored) {
        // shutting down; the periodic rescan still finds the change
      }
    }

    @Override
    public void onKeepAliveReceived(OpcUaSubscription s) {
      lastKeepAliveAt = Instant.now();
      markActive();
    }

    @Override
    public void onStatusChanged(OpcUaSubscription s, StatusCode status) {
      long code = status.value() & 0xFFFF0000L;
      if (code == StatusCodes.Bad_Timeout) {
        String reason = "subscription " + subscriptionId + " expired on the server (Bad_Timeout: no Publish requests "
            + "arrived within lifetimeCount x publishingInterval)";
        pendingRecreateReason = reason;
        submit(() -> recreateIfGone(owner, reason));
      } else if (code == StatusCodes.Good_SubscriptionTransferred) {
        log.info("Subscription {} was transferred to another session", subscriptionId);
      } else {
        log.info("Subscription {} status changed: {}", subscriptionId, ConnectionFailureHints.statusName(status));
      }
    }

    @Override
    public void onTransferFailed(OpcUaSubscription s, StatusCode status) {
      String reason = "transferring subscription " + subscriptionId + " to the new session failed with "
          + ConnectionFailureHints.statusName(status) + " (the old session and its subscription are gone, e.g. after a server restart)";
      log.warn("Transfer failed: {}", reason);
      pendingRecreateReason = reason;
      submit(() -> recreateIfGone(owner, reason));
    }

    @Override
    public void onWatchdogTimerElapsed(OpcUaSubscription s) {
      log.warn("Subscription {}: no Publish response within the keep-alive watchdog time; the server may have problems", subscriptionId);
    }

    @Override
    public void onNotificationDataLost(OpcUaSubscription s) {
      log.warn("Subscription {}: notifications were lost (Republish failed); values may have been missed", subscriptionId);
    }
  }

  private void handleData(OpcUaSubscription owner, List<String> keys, List<DataValue> values, Instant receivedAt) {
    if (owner != subscription) {
      return;
    }
    lastNotificationAt = receivedAt;
    markActive();
    DataValueMapper.Decoder context = decoder(owner.getClient());
    for (int i = 0; i < keys.size() && i < values.size(); i++) {
      String key = keys.get(i);
      Optional<SensorDefinition> sensor = key == null ? Optional.empty() : registry.get(key);
      if (sensor.isEmpty()) {
        continue; // removed by a discovery run while the notification was in flight
      }
      SensorReading reading = DataValueMapper.toReading(sensor.get(), values.get(i), receivedAt, context);
      SensorReading previous = store.latest(key).orElse(null);
      store.add(reading);
      metrics.readingReceived(reading.quality());
      logQualityTransition(sensor.get(), previous, reading);
      events.publishEvent(new SensorReadingEvent(this, reading, previous));
    }
  }

  /**
   * One decoder per client and session, so the dynamic codecs of a server are only built once. A
   * new session starts a new decoder (see {@link #handleSessionActivated}), so one that gave up on
   * the dynamic codecs does not wait out its retry delay after a server restart.
   */
  private DataValueMapper.Decoder decoder(OpcUaClient client) {
    DataValueMapper.Decoder current = decoder;
    if (current == null || decoderClient != client) {
      current = DataValueMapper.Decoder.forClient(client);
      decoder = current;
      decoderClient = client;
    }
    return current;
  }

  private static void logQualityTransition(SensorDefinition sensor, SensorReading previous, SensorReading reading) {
    if (previous == null) {
      log.debug("Initial value of {}: {} {} ({})", firstPath(sensor), reading.value(),
          reading.engineeringUnits() == null ? "" : reading.engineeringUnits(), reading.statusCode().name());
      return;
    }
    if (previous.quality() != reading.quality()) {
      if (reading.quality() == Quality.GOOD) {
        log.info("{} quality {} -> GOOD", firstPath(sensor), previous.quality());
      } else {
        log.warn("{} quality {} -> {} ({})", firstPath(sensor), previous.quality(), reading.quality(), reading.statusCode().name());
      }
    }
  }

  // endregion

  // region staleness

  private void markActive() {
    if (stale) {
      stale = false;
      log.info("Subscription {} is receiving data again", subscriptionId);
    }
  }

  /** publishingInterval x maxKeepAliveCount x 2, using the server-revised values. */
  private Long staleThresholdMs() {
    OpcUaSubscription s = subscription;
    double interval = s == null ? config.publishingIntervalMs() : s.getRevisedPublishingInterval().orElse(config.publishingIntervalMs());
    long keepAlive = s == null ? config.maxKeepAliveCount() : s.getRevisedMaxKeepAliveCount().map(Number::longValue).orElse(config.maxKeepAliveCount());
    return (long) (interval * keepAlive * 2);
  }

  private void checkStale() {
    try {
      OpcUaSubscription s = subscription;
      if (s == null || stale || s.getSyncState() == OpcUaSubscription.SyncState.INITIAL || connection.getClient().isEmpty()) {
        return;
      }
      Instant last = latest(createdAt, lastActivationAt, lastKeepAliveAt, lastNotificationAt);
      long silentMs = last == null ? 0 : Duration.between(last, Instant.now()).toMillis();
      long threshold = staleThresholdMs();
      if (silentMs > threshold) {
        stale = true;
        log.warn(
            "Subscription {} is STALE: neither data nor keep-alive received for {} ms (threshold = publishing interval x "
                + "max keep-alive count x 2 = {} ms). Values shown may be outdated.",
            subscriptionId, silentMs, threshold);
      }
    } catch (RuntimeException e) {
      log.debug("Stale check failed: {}", e.toString());
    }
  }

  private static Instant latest(Instant... instants) {
    Instant result = null;
    for (Instant i : instants) {
      if (i != null && (result == null || i.isAfter(result))) {
        result = i;
      }
    }
    return result;
  }

  // endregion

  // region queries

  /**
   * True while neither data nor keep-alive messages arrived for publishingInterval x
   * maxKeepAliveCount x 2. A healthy subscription always sends one of them: the server sends a
   * keep-alive at the latest after maxKeepAliveCount empty publishing intervals.
   */
  public boolean isStale() {
    return stale;
  }

  /** Requested filter, revised sampling interval and queue size, or the StatusCode of a failed item. */
  public MonitoringInfo monitoringInfo(String nodeId) {
    MonitoringInfo info = monitoring.get(nodeId);
    if (info != null) {
      return info;
    }
    return config.monitor() == MonitorSelection.CLAIMED && !registry.isClaimed(nodeId)
        ? MonitoringInfo.notSelected()
        : MonitoringInfo.notMonitored();
  }

  /** Which variables get a MonitoredItem ({@code opcua.subscription.monitor}). */
  public MonitorSelection monitorSelection() {
    return config.monitor();
  }

  /**
   * Requested and server-revised subscription parameters (the server may change the publishing
   * interval and the counts in its CreateSubscription response) plus runtime state.
   */
  public SubscriptionInfo info() {
    OpcUaSubscription s = subscription;
    boolean exists = s != null && s.getSyncState() != OpcUaSubscription.SyncState.INITIAL;
    int failed = (int) monitoring.values().stream().filter(m -> "FAILED".equals(m.status())).count();
    return new SubscriptionInfo(
        exists ? subscriptionId : null,
        config.publishingIntervalMs(),
        exists ? s.getRevisedPublishingInterval().orElse(null) : null,
        config.lifetimeCount(),
        exists ? s.getRevisedLifetimeCount().map(Number::longValue).orElse(null) : null,
        config.maxKeepAliveCount(),
        exists ? s.getRevisedMaxKeepAliveCount().map(Number::longValue).orElse(null) : null,
        config.maxNotificationsPerPublish(),
        config.samplingIntervalMs(),
        config.queueSize(),
        config.discardOldest(),
        config.trigger().name(),
        config.deadbandType().name(),
        config.deadbandValue(),
        exists ? items.size() : 0,
        failed,
        exists ? createdAt : null,
        lastKeepAliveAt,
        lastNotificationAt,
        stale,
        staleThresholdMs(),
        recreations.get(),
        transfers.get(),
        (long) metrics.notificationCount(),
        config.maxMonitoredItems(),
        overLimit);
  }

  // endregion

  private static ThreadFactory named(String name) {
    return r -> {
      Thread t = new Thread(r, name);
      t.setDaemon(true);
      return t;
    };
  }
}
