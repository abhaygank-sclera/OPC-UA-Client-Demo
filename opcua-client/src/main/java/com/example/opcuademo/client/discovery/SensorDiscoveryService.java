package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.config.DeviceDetection;
import com.example.opcuademo.client.config.DeviceRule;
import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.connection.ConnectionTargetChangedEvent;
import com.example.opcuademo.client.connection.NodeIdMapper;
import com.example.opcuademo.client.connection.NotConnectedException;
import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.connection.OpcUaServiceException;
import com.example.opcuademo.client.connection.OpcUaSessionActivatedEvent;
import com.example.opcuademo.client.model.DiscoverySummary;
import com.example.opcuademo.client.model.SensorDefinition;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Finds the sensor variables of the server and keeps the set up to date.
 *
 * <p>On startup the sensors of the last run are loaded from the JSON cache, so the client can
 * subscribe immediately. A crawl runs:
 *
 * <ul>
 *   <li>when the first session becomes active, if {@code opcua.discovery.run-on-startup} is true (or
 *       no cache exists);
 *   <li>every {@code opcua.discovery.rescan-interval} (default 30 s) while connected, so nodes that
 *       are added to or removed from the server are noticed without a restart;
 *   <li>about a second after the server reports a model change event ({@link
 *       AddressSpaceChangedEvent}, if {@code opcua.discovery.watch-model-changes} is true and the
 *       server sends them);
 *   <li>on demand via {@link #runDiscovery(String)} ({@code POST /api/discovery/run}).
 * </ul>
 *
 * Every run replaces the registry; the registry publishes a {@link SensorsChangedEvent} only when a
 * sensor was added, removed or changed, which makes the subscription add or delete just those
 * MonitoredItems and tells the browsers to reload. Only one crawl executes at a time.
 *
 * <p>When the web page connects the client to another server ({@link ConnectionTargetChangedEvent}),
 * the sensors of the old server are dropped (or replaced by the cache of the new one), a crawl that
 * still runs against the old server is discarded, and the first session of the new server runs the
 * startup discovery again.
 */
@Service
public class SensorDiscoveryService {

  private static final Logger log = LoggerFactory.getLogger(SensorDiscoveryService.class);

  /** Above this many variables, the per-variable lines of a discovery run are logged at DEBUG. */
  private static final int PER_SENSOR_INFO_LOG_LIMIT = 50;

  /** Model change events often come in bursts (one per node); one rescan covers them all. */
  static final Duration MODEL_CHANGE_DEBOUNCE = Duration.ofSeconds(1);
  /** How long an API-triggered run waits for a background rescan to finish. */
  private static final Duration API_LOCK_WAIT = Duration.ofSeconds(60);

  /**
   * How long a crawl waits, in all, for the server's type trees (read in the background by
   * {@link TypeTrees}). Longer than a web request may wait, but bounded: Milo reads a tree with one
   * Browse per type, which on a slow server takes minutes.
   */
  static final Duration TYPE_TREE_WAIT = Duration.ofSeconds(15);

  /** How the sensor set is kept up to date, for the API and the web page. */
  public record ChangeDetection(
      long rescanIntervalSeconds,
      Instant lastRescanAt,
      Instant nextRescanAt,
      long rescans,
      long reconnectRescans,
      boolean watchModelChanges,
      long modelChangeEventsReceived,
      Instant lastModelChangeAt,
      List<String> lastModelChanges) {}

  private final OpcUaConnectionManager connection;
  private final OpcUaClientProperties.Discovery config;
  private final SensorRegistry registry;
  private final NodeRegistry nodes;
  private final OnDemandSensors onDemand;
  private final DiscoveryCacheStore cache;
  private final SensorDetector detector;
  private final LiveValueFilter liveFilter;
  private final TypeTrees typeTrees;
  private final boolean collectInterfaces;
  private final ReentrantLock runLock = new ReentrantLock();
  /** Guards replacing the results against a concurrent switch to another server. */
  private final Object resultLock = new Object();
  /** Incremented when the client is switched to another server. */
  private final AtomicLong serverGeneration = new AtomicLong();
  private final AtomicBoolean startupRunDone = new AtomicBoolean();
  private final AtomicBoolean rescanRequested = new AtomicBoolean();
  private final AtomicLong rescans = new AtomicLong();
  private final AtomicLong reconnectRescans = new AtomicLong();
  private final AtomicLong modelChangeEvents = new AtomicLong();
  private final ScheduledThreadPoolExecutor executor =
      new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "opcua-discovery");
        t.setDaemon(true);
        return t;
      });

  private volatile DiscoverySummary lastSummary;
  private volatile String lastFailure;
  private volatile String sensorSource = "none";
  private volatile Instant lastRescanAt;
  private volatile Instant nextRescanAt;
  private volatile Instant lastModelChangeAt;
  private volatile List<String> lastModelChanges = List.of();
  private volatile int rescanFailures;

  public SensorDiscoveryService(
      OpcUaConnectionManager connection,
      OpcUaClientProperties props,
      SensorRegistry registry,
      NodeRegistry nodes,
      OnDemandSensors onDemand,
      DiscoveryCacheStore cache,
      TypeTrees typeTrees) {
    this.connection = connection;
    this.config = props.discovery();
    this.registry = registry;
    this.nodes = nodes;
    this.onDemand = onDemand;
    this.cache = cache;
    this.detector = new SensorDetector(
        config.fallback().enabled(), config.fallback().namePattern(), config.includeAllVariables());
    this.liveFilter = new LiveValueFilter(config.liveValueWindow());
    this.typeTrees = typeTrees;
    // Interfaces are only needed by the device rule NAMEPLATE_INTERFACE.
    this.collectInterfaces = props.devices().detection() == DeviceDetection.STANDARD
        && props.devices().rules().contains(DeviceRule.NAMEPLATE_INTERFACE);
    executor.setRemoveOnCancelPolicy(true);
    loadCache(connection.getTarget().endpointUrl());
    schedulePeriodicRescan();
  }

  private void loadCache(String endpointUrl) {
    cache.load(endpointUrl).ifPresentOrElse(
        file -> {
          registry.replaceAll(file.sensors(), "cache");
          lastSummary = file.summary();
          sensorSource = "cache (" + file.savedAt() + ")";
          log.info("Loaded {} sensors from cache {} (saved {})", file.sensors().size(), cache.file(), file.savedAt());
        },
        () -> log.info("No usable sensor cache for {} at {}; sensors are known after the first discovery run", endpointUrl,
            cache.file()));
  }

  private void schedulePeriodicRescan() {
    Duration interval = config.rescanInterval();
    if (interval.isZero()) {
      log.info("Periodic rescan off (opcua.discovery.rescan-interval=0): added or removed nodes are only "
          + "noticed through model change events or POST /api/discovery/run");
      return;
    }
    long ms = interval.toMillis();
    nextRescanAt = Instant.now().plus(interval);
    executor.scheduleWithFixedDelay(() -> {
      try {
        rescan("rescan");
      } finally {
        nextRescanAt = Instant.now().plus(interval);
      }
    }, ms, ms, TimeUnit.MILLISECONDS);
    log.info("The address space is rescanned every {} s to pick up added or removed nodes{}", interval.toSeconds(),
        config.watchModelChanges() ? ", and right after a model change event from the server" : "");
  }

  /**
   * Runs discovery once, in the background, when the first session becomes active, and rescans
   * after every reconnect.
   *
   * <p>While the client was away the server may have changed: a restarted server can give nodes
   * new identifiers, and model change events sent during the outage are lost. The rescan follows
   * about a second later, whatever {@code rescan-interval} is, and is quiet when nothing changed
   * (e.g. when only namespace indexes moved: NodeIds are kept with their namespace URI).
   */
  @EventListener
  public void onSessionActivated(OpcUaSessionActivatedEvent event) {
    if (event.isReconnect() && startupRunDone.get()) {
      reconnectRescans.incrementAndGet();
      log.info("Reconnected{}: rescanning the address space for nodes added, removed or renumbered meanwhile",
          event.isServerRestarted() ? " to a restarted server" : "");
      requestRescan("reconnect");
      return;
    }
    boolean wanted = config.runOnStartup() || registry.size() == 0;
    if (!wanted || startupRunDone.get()) {
      if (!event.isReconnect() && !config.runOnStartup()) {
        log.info("Discovery not run on startup (opcua.discovery.run-on-startup=false); using {} cached sensors. "
            + "POST /api/discovery/run to rediscover.", registry.size());
      }
      return;
    }
    try {
      executor.execute(() -> runStartupDiscovery(event.getClient()));
    } catch (RejectedExecutionException ignored) {
      // shutting down
    }
  }

  private void runStartupDiscovery(OpcUaClient client) {
    if (startupRunDone.get()) {
      return;
    }
    long generation = serverGeneration.get();
    try {
      run(client, "startup", false, Duration.ZERO);
      markStartupRunDone(generation);
    } catch (DiscoveryInProgressException e) {
      markStartupRunDone(generation); // an API-triggered run is already doing the work
    } catch (RuntimeException e) {
      // The next session activation (after a reconnect) tries again.
      log.warn("Startup discovery failed, it is retried on the next session activation: {}", e.getMessage());
    }
  }

  /** Unless the client was switched to another server meanwhile, whose first session runs it again. */
  private void markStartupRunDone(long generation) {
    synchronized (resultLock) {
      if (serverGeneration.get() == generation) {
        startupRunDone.set(true);
      }
    }
  }

  /**
   * The web page connects the client elsewhere. Runs on the connection thread after the old session
   * was closed and before the new one is opened; after the subscription service dropped its
   * subscription ({@code @Order(1)}).
   *
   * <p>For another server, the sensors and nodes of the old one are dropped, or replaced by the
   * cache if it belongs to the new server, and the startup discovery runs again on its first
   * session. If only the security settings or the user changed, nothing is dropped: the new session
   * counts as a reconnect and triggers a rescan.
   */
  @EventListener
  @Order(2)
  public void onTargetChanged(ConnectionTargetChangedEvent event) {
    if (!event.isServerChanged()) {
      return;
    }
    String url = event.getCurrent().endpointUrl();
    synchronized (resultLock) {
      serverGeneration.incrementAndGet();
      startupRunDone.set(false);
      lastFailure = null;
      lastSummary = null;
      sensorSource = "none";
      nodes.clear(); // discoveredAt is null until the new server is discovered
      Optional<DiscoveryCacheStore.CacheFile> cached = cache.load(url);
      if (cached.isPresent()) {
        loadCache(url);
      } else {
        int dropped = registry.size();
        registry.replaceAll(List.of(), "server changed");
        log.info("Switched to {}: dropped the {} sensors of {}; discovery runs when the new session is active",
            url, dropped, event.getPrevious().endpointUrl());
      }
    }
  }

  /**
   * The server announced a change of its address space. Several events within {@link
   * #MODEL_CHANGE_DEBOUNCE} lead to one rescan. Called on a non-Milo thread; only schedules.
   */
  @EventListener
  public void onAddressSpaceChanged(AddressSpaceChangedEvent event) {
    modelChangeEvents.incrementAndGet();
    lastModelChangeAt = event.getTime() != null ? event.getTime() : Instant.now();
    lastModelChanges = event.getChanges();
    log.info("Model change event from the server ({}){}; rescanning", event.getEventType(),
        event.getChanges().isEmpty() ? "" : ": " + event.getChanges());
    requestRescan("model change");
  }

  /** Schedules one rescan after {@link #MODEL_CHANGE_DEBOUNCE}, unless one is already pending. */
  void requestRescan(String trigger) {
    if (!rescanRequested.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.schedule(() -> {
        rescanRequested.set(false);
        rescan(trigger);
      }, MODEL_CHANGE_DEBOUNCE.toMillis(), TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      rescanRequested.set(false); // shutting down
    }
  }

  /** A background run: quiet when nothing changed, never throws. Runs on the discovery thread. */
  private void rescan(String trigger) {
    Optional<OpcUaClient> client = connection.getClient();
    if (client.isEmpty()) {
      return; // the session activation that follows a reconnect brings the subscription up to date
    }
    try {
      run(client.get(), trigger, true, Duration.ZERO);
      rescans.incrementAndGet();
      lastRescanAt = Instant.now();
      if (rescanFailures > 0) {
        log.info("Rescan works again after {} failed attempts", rescanFailures);
      }
      rescanFailures = 0;
    } catch (DiscoveryInProgressException e) {
      // Another run (startup or API) is crawling right now; it may have started before the change.
      if (!"rescan".equals(trigger)) {
        requestRescan(trigger);
      }
    } catch (RuntimeException e) {
      if (rescanFailures++ == 0) {
        log.warn("Rescan ({}) failed, retrying at the next interval: {}", trigger, e.getMessage());
      } else {
        log.debug("Rescan ({}) failed again: {}", trigger, e.getMessage());
      }
    }
  }

  /**
   * Crawls the address space and replaces the known sensors with the result.
   *
   * <p>The crawl starts at {@code opcua.discovery.browse-roots} and follows forward
   * <i>HierarchicalReferences</i> (Organizes, HasComponent, HasProperty, ... and their subtypes) to
   * Objects and Variables, using Browse and BrowseNext for continuation points; subtrees matching
   * {@code opcua.discovery.exclude-paths} are skipped. Each Variable is classified by its
   * TypeDefinition (e.g. AnalogItemType) and its HasProperty children (EngineeringUnits, EURange),
   * and optionally by name or as "any readable variable"; HasProperty children themselves are never
   * sensors.
   *
   * <p>If a background rescan is running, waits for it to finish first. Blocks the calling thread
   * for the duration of the crawl; must not be called on a Milo thread.
   *
   * @param trigger free text recorded in the summary, e.g. "api" or "startup"
   * @return statistics of the run
   * @throws NotConnectedException if there is no active session
   * @throws DiscoveryInProgressException if another run did not finish within a minute
   * @throws OpcUaServiceException if a Browse or Read service call failed
   */
  public DiscoverySummary runDiscovery(String trigger) {
    return run(connection.requireClient(), trigger, false, API_LOCK_WAIT);
  }

  private DiscoverySummary run(OpcUaClient client, String trigger, boolean quiet, Duration lockWait) {
    if (!acquire(lockWait)) {
      throw new DiscoveryInProgressException();
    }
    Instant started = Instant.now();
    try {
      if (quiet) {
        log.debug("Discovery ({}) started at {}", trigger, config.browseRoots());
      } else {
        log.info("Discovery ({}) started at {} (max depth {}, skip namespace 0: {}, excluded paths: {}, excluded types: {}, "
                + "fallback heuristic: {}, include all variables: {}, live values only: {})",
            trigger, config.browseRoots(), config.maxDepth(), config.skipNamespaceZero(), config.excludePaths(), config.excludeTypes(),
            config.fallback().enabled(), config.includeAllVariables(),
            config.liveValuesOnly() ? "yes, watched for up to " + config.liveValueWindow().toMillis() + " ms" : "no");
      }
      AddressSpaceCrawler.Result result;
      List<SensorDefinition> sensors;
      int notLive = 0;
      try {
        AddressSpaceCrawler.Types types = typeTrees(client);
        if (!types.missing().isEmpty()) {
          log.info("Discovery ({}) runs without the server's {}: still being read after {} s, so subtypes are recognised "
                  + "only for standard types; the next run uses them once they are read",
              trigger, String.join(", ", types.missing()), TYPE_TREE_WAIT.toSeconds());
        }
        result = new AddressSpaceCrawler(client, config, detector, types, collectInterfaces).run();
        sensors = result.sensors();
        if (config.liveValuesOnly()) {
          LiveValueFilter.Result live = liveFilter.apply(sensors, selected -> readValues(client, selected));
          sensors = live.kept(); // with "; live value ..." added to their detection reason
          notLive = live.notLive();
        }
      } catch (Exception e) {
        if (e instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        if (connection.isCurrentClient(client)) { // a crawl of a server the client just left fails as expected
          lastFailure = Instant.now() + " " + e.getMessage();
        }
        throw OpcUaServiceException.of("Discovery", e);
      }
      SensorRegistry.Diff diff;
      String endpointUrl;
      synchronized (resultLock) {
        endpointUrl = connection.getTarget().endpointUrl(); // read before the client: a switch changes the client first
        if (!connection.isCurrentClient(client)) {
          // The client was switched to another server (or disconnected) during the crawl.
          log.info("Discovery ({}) result discarded: the client no longer talks to the server it crawled", trigger);
          throw OpcUaServiceException.of("Discovery",
              new IllegalStateException("the connection was changed while the address space was crawled"));
        }
        nodes.replaceAll(result.nodes());
        diff = registry.replaceAll(sensors, trigger);
        // Variables claimed before the inventory had them (a VDMS push right after the client
        // started) are named by their NodeId, with no path, until now.
        onDemand.nameFromInventory();
      }
      AddressSpaceCrawler.Stats stats = result.stats();
      DiscoverySummary summary =
          new DiscoverySummary(
              trigger,
              started,
              Duration.between(started, Instant.now()).toMillis(),
              config.browseRoots(),
              stats.nodesBrowsed,
              stats.referencesSeen,
              result.variablesSeen(),
              nodes.size(),
              nodes.countByClass(),
              sensors.size(),
              stats.duplicateReferences,
              stats.skippedNodes,
              stats.excludedNodes,
              notLive,
              stats.truncatedAtMaxDepth,
              stats.maxDepthReached,
              stats.calls.browseCalls,
              stats.calls.browseNextCalls,
              diff.added().size(),
              diff.removed().size(),
              diff.changed().size(),
              List.copyOf(stats.errors));
      synchronized (resultLock) {
        if (connection.isCurrentClient(client)) {
          lastSummary = summary;
          lastFailure = null;
          sensorSource = "discovery (" + trigger + ", " + started + ")";
        }
      }
      if (quiet && diff.isEmpty()) {
        log.debug("Discovery ({}) finished in {} ms: no change ({} sensors)", trigger, summary.durationMs(), sensors.size());
        return summary;
      }
      logSummary(summary, sensors, quiet ? diff : null);
      cache.save(endpointUrl, summary, sensors);
      return summary;
    } finally {
      runLock.unlock();
    }
  }

  private boolean acquire(Duration wait) {
    if (wait.isZero()) {
      return runLock.tryLock();
    }
    try {
      return runLock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Reads the Value attribute with its source timestamp (maxAge 0: fresh from the source), in batches. */
  /**
   * The type trees that are read within {@link #TYPE_TREE_WAIT} in all. All three reads start at
   * once (each on its own background thread), so the wait is not added up.
   */
  private AddressSpaceCrawler.Types typeTrees(OpcUaClient client) {
    typeTrees.objectTypes(client, Duration.ZERO);
    typeTrees.variableTypes(client, Duration.ZERO);
    typeTrees.dataTypes(client, Duration.ZERO);
    long deadline = System.nanoTime() + TYPE_TREE_WAIT.toNanos();
    return new AddressSpaceCrawler.Types(
        typeTrees.objectTypes(client, untilDeadline(deadline)).orElse(null),
        typeTrees.variableTypes(client, untilDeadline(deadline)).orElse(null),
        typeTrees.dataTypes(client, untilDeadline(deadline)).orElse(null));
  }

  private static Duration untilDeadline(long deadlineNanos) {
    return Duration.ofNanos(Math.max(0, deadlineNanos - System.nanoTime()));
  }

  private List<DataValue> readValues(OpcUaClient client, List<SensorDefinition> sensors) throws UaException {
    List<ReadValueId> ids = sensors.stream()
        .map(s -> new ReadValueId(NodeIdMapper.toNodeId(s.nodeId(), client.getNamespaceTable()), AttributeId.Value.uid(),
            null, QualifiedName.NULL_VALUE))
        .toList();
    List<DataValue> values = new ArrayList<>(ids.size());
    for (int from = 0; from < ids.size(); from += config.readBatchSize()) {
      List<ReadValueId> chunk = ids.subList(from, Math.min(ids.size(), from + config.readBatchSize()));
      DataValue[] results = client.read(0.0, TimestampsToReturn.Source, chunk).getResults();
      for (int i = 0; i < chunk.size(); i++) {
        values.add(results != null && i < results.length ? results[i] : null);
      }
    }
    return values;
  }

  /** Logs every sensor after a full run, or only what changed after a background rescan. */
  private static void logSummary(DiscoverySummary s, List<SensorDefinition> sensors, SensorRegistry.Diff onlyChanges) {
    log.info(
        "Discovery ({}) finished in {} ms: {} nodes {}; {} of {} variables selected for monitoring{}; browsed {} nodes, {} references "
            + "({} duplicate/cyclic, {} skipped, {} excluded by path, {} beyond max depth), deepest level {}; "
            + "{} Browse + {} BrowseNext calls; {} added, {} removed, {} changed{}",
        s.trigger(), s.durationMs(), s.nodesFound(), s.nodesByClass(), s.sensorsFound(), s.variablesSeen(),
        s.notLive() == 0 ? "" : " (" + s.notLive() + " without a live value left out)", s.nodesBrowsed(), s.referencesSeen(),
        s.duplicateReferences(), s.skippedNodes(), s.excludedNodes(), s.truncatedAtMaxDepth(), s.maxDepthReached(),
        s.browseCalls(), s.browseNextCalls(), s.sensorsAdded(), s.sensorsRemoved(), s.sensorsChanged(),
        s.errors().isEmpty() ? "" : "; " + s.errors().size() + " errors: " + s.errors());
    Map<String, SensorDefinition> byId = sensors.stream().collect(Collectors.toMap(SensorDefinition::nodeId, Function.identity()));
    if (onlyChanges == null) {
      sensors.forEach(sensor -> logSensor("sensor", sensor, sensors.size()));
      return;
    }
    int lines = onlyChanges.added().size() + onlyChanges.changed().size() + onlyChanges.removed().size();
    onlyChanges.added().forEach(id -> logSensor("added", byId.get(id), lines));
    onlyChanges.changed().forEach(id -> logSensor("changed", byId.get(id), lines));
    onlyChanges.removed().forEach(id -> log.info("  removed {}", id));
  }

  /** One line per variable at INFO for small sets; large sets (e.g. all variables of a server) at DEBUG. */
  private static void logSensor(String what, SensorDefinition sensor, int total) {
    if (total > PER_SENSOR_INFO_LOG_LIMIT) {
      log.debug("  {} {} {} [{}]", what, sensor.paths(), sensor.nodeId(), sensor.detectionReason());
      return;
    }
    log.info("  {} {} {}{} [{}]", what, sensor.paths(), sensor.nodeId(),
        sensor.unit() == null ? "" : " (" + sensor.unit() + ")", sensor.detectionReason());
  }

  public Optional<DiscoverySummary> lastSummary() {
    return Optional.ofNullable(lastSummary);
  }

  public Optional<String> lastFailure() {
    return Optional.ofNullable(lastFailure);
  }

  /** Where the current sensors came from: "cache (...)", "discovery (...)" or "none". */
  public String sensorSource() {
    return sensorSource;
  }

  public boolean isRunning() {
    return runLock.isLocked();
  }

  public ChangeDetection changeDetection() {
    return new ChangeDetection(
        config.rescanInterval().toSeconds(),
        lastRescanAt,
        config.rescanInterval().isZero() ? null : nextRescanAt,
        rescans.get(),
        reconnectRescans.get(),
        config.watchModelChanges(),
        modelChangeEvents.get(),
        lastModelChangeAt,
        lastModelChanges);
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
  }
}
