package com.example.opcuademo.client.connection;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.config.OpcUaClientProperties.IdentityType;
import com.example.opcuademo.client.health.OpcUaMetrics;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.EndpointInfo;
import com.example.opcuademo.client.model.SubscriptionInfo;
import java.net.InetAddress;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.UaSession;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NamespaceTable;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransport;
import org.eclipse.milo.opcua.stack.transport.client.tcp.OpcTcpClientTransportConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Owns the {@link OpcUaClient} and drives the standard OPC UA connection sequence:
 *
 * <ol>
 *   <li><b>GetEndpoints</b> (Discovery service set, unsecured): ask the server which endpoints it
 *       offers and log them.
 *   <li><b>Endpoint selection</b>: pick the endpoint matching the configured SecurityPolicy,
 *       MessageSecurityMode and identity token type; fail clearly if there is none.
 *   <li><b>OpenSecureChannel</b>: the TCP connection is secured with the selected policy. With
 *       Sign/SignAndEncrypt both sides validate each other's application instance certificate.
 *   <li><b>CreateSession / ActivateSession</b>: the session is the application-level context; it
 *       is activated with the user identity (Anonymous or UserName).
 *   <li><b>NamespaceArray</b>: read so that expanded NodeIds ({@code nsu=...}) can be resolved.
 * </ol>
 *
 * The first connect runs asynchronously and is retried with exponential back-off (1 s doubling to
 * 30 s) while the server is unreachable. Once connected, Milo's session state machine reconnects
 * by itself; this class only observes it through a {@link SessionActivityListener} and exposes the
 * {@link ConnectionState}.
 *
 * <p>All state transitions run on a single "opcua-connection" thread; Milo's callbacks only hand
 * work to it.
 *
 * <p>The server and the way to connect ({@link ConnectionTarget}) come from the configuration, or
 * from the web page's Connect dialog ({@link #connectTo}); the latter is remembered without the
 * password by {@link ConnectionTargetStore}. Before connecting elsewhere the old session is closed
 * and a {@link ConnectionTargetChangedEvent} lets the other services drop what belonged to it.
 */
@Component
public class OpcUaConnectionManager implements SmartLifecycle {

  /** Lifecycle phase; the subscription service uses a higher phase so it stops first. */
  public static final int PHASE = 1000;

  private static final Logger log = LoggerFactory.getLogger(OpcUaConnectionManager.class);

  private final OpcUaClientProperties props;
  private final ApplicationEventPublisher events;
  private final OpcUaMetrics metrics;

  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "opcua-connection");
            t.setDaemon(true);
            return t;
          });

  private final AtomicReference<ConnectionState> state = new AtomicReference<>(ConnectionState.DISCONNECTED);
  private final AtomicLong reconnects = new AtomicLong();

  private volatile boolean running;
  private volatile ClientSecurity security;
  private volatile OpcUaClient client;
  private volatile EndpointDescription selectedEndpoint;
  private volatile List<EndpointDescription> lastEndpoints = List.of();
  private volatile String lastError;
  private volatile Instant nextRetryAt;
  private volatile Instant connectedSince;
  private volatile NodeId sessionId;
  private volatile String sessionName;
  private volatile boolean everConnected;
  private volatile List<String> namespaceArray = List.of();
  private volatile Instant serverStartTime;

  private final ConnectionTargetStore targetStore;
  private volatile ConnectionTarget target;
  /** Where {@link #target} came from: "configuration" or "web UI". */
  private volatile String targetSource;
  /** Incremented whenever the target changes or the user disconnects; stale retries check it. */
  private final AtomicLong generation = new AtomicLong();
  private volatile ScheduledFuture<?> pendingRetry;

  public OpcUaConnectionManager(
      OpcUaClientProperties props, ApplicationEventPublisher events, OpcUaMetrics metrics, ConnectionTargetStore targetStore) {
    this.props = props;
    this.events = events;
    this.metrics = metrics;
    this.targetStore = targetStore;
    ConnectionTarget configured = ConnectionTarget.of(props);
    ConnectionTarget remembered = props.allowEndpointChange() ? targetStore.load().orElse(null) : null;
    if (remembered != null) {
      if (remembered.needsPassword() && configured.identityType() == IdentityType.USERNAME
          && remembered.username().equals(configured.username())) {
        remembered = remembered.withPassword(configured.password());
      }
      this.target = remembered;
      this.targetSource = "web UI";
    } else {
      this.target = configured;
      this.targetSource = "configuration";
    }
    metrics.gauge("opcua.connected", "1 while an OPC UA session is active",
        () -> state.get() == ConnectionState.CONNECTED ? 1 : 0);
  }

  // region lifecycle

  /** Starts connecting in the background; never blocks application startup. */
  @Override
  public void start() {
    if (running) {
      return;
    }
    running = true;
    log.info("OPC UA client starting with {}", props);
    ConnectionTarget t = target;
    if ("web UI".equals(targetSource)) {
      log.info("Connecting to the server chosen in the web UI: {} (remembered in {}; the configured endpoint is {})",
          t.describe(), props.connectionFile(), props.endpointUrl());
    }
    if (t.needsPassword()) {
      lastError = "The remembered server " + t.endpointUrl() + " needs the password of user '" + t.username()
          + "' (passwords are never stored): open Connect in the web UI";
      log.warn(lastError);
      setState(ConnectionState.DISCONNECTED);
      executor.execute(this::initializeSecurity);
      return;
    }
    setState(ConnectionState.CONNECTING);
    long gen = generation.get();
    executor.execute(() -> {
      if (initializeSecurity()) {
        attemptConnect(1, gen);
      }
    });
  }

  /**
   * Closes the session (CloseSession) and the secure channel. The subscription service stops
   * earlier (higher phase) and deletes its subscription before this runs.
   */
  @Override
  public void stop() {
    running = false;
    OpcUaClient c = client;
    client = null;
    if (c != null) {
      try {
        c.disconnectAsync().get(5, TimeUnit.SECONDS);
        log.info("Session closed and secure channel disconnected");
      } catch (Exception e) {
        log.warn("Error while disconnecting: {}", ConnectionFailureHints.describe(e));
      }
    }
    setState(ConnectionState.DISCONNECTED);
    executor.shutdownNow();
    ClientSecurity s = security;
    if (s != null) {
      s.close();
    }
    if (props.releaseSharedResourcesOnShutdown()) {
      Stack.releaseSharedResources();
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

  // endregion

  // region connection sequence

  /** Creates or loads the client certificate and trust list once; false if that failed. */
  private boolean initializeSecurity() {
    if (security != null) {
      return true;
    }
    try {
      security = ClientSecurity.initialize(props);
      return true;
    } catch (Exception e) {
      lastError = "Client certificate / PKI initialization failed: " + e.getMessage();
      log.error(lastError, e);
      setState(ConnectionState.DISCONNECTED);
      return false;
    }
  }

  private void attemptConnect(int attempt, long gen) {
    if (!running || gen != generation.get()) {
      return; // stopped, or the target changed / the user disconnected meanwhile
    }
    pendingRetry = null;
    ConnectionTarget t = target;
    setState(ConnectionState.CONNECTING);
    nextRetryAt = null;
    security.clearLastRejection();
    OpcUaClient candidate = null;
    try {
      // 1. GetEndpoints
      log.info("Connecting to {} (attempt {}): calling GetEndpoints", t.endpointUrl(), attempt);
      List<EndpointDescription> endpoints = getEndpoints(t.endpointUrl());
      lastEndpoints = List.copyOf(endpoints);
      log.info("Server offers {} endpoint(s):", endpoints.size());
      endpoints.forEach(e -> log.info("  - {}", EndpointSelector.describe(e)));

      // 2. select endpoint
      EndpointDescription endpoint =
          EndpointSelector.select(endpoints, t.securityPolicy(), t.securityMode(), t.identityType());
      endpoint = maybeRewriteEndpointUrl(endpoint, t);
      selectedEndpoint = endpoint;
      log.info("Selected endpoint {}", EndpointSelector.describe(endpoint));

      // 3. + 4. secure channel, CreateSession, ActivateSession
      candidate = createClient(endpoint, t);
      client = candidate;
      candidate.addSessionActivityListener(new SessionListener(candidate));
      log.info(
          "Opening secure channel ({} / {}) and creating + activating a session with {} identity",
          t.securityPolicy(), t.securityMode(), t.identityType());
      candidate.connectAsync().get(props.requestTimeoutMs() * 3, TimeUnit.MILLISECONDS);
      // 5. the NamespaceArray is read in handleSessionActive (the listener fires for this activation too)
    } catch (NoMatchingEndpointException e) {
      lastError = e.getMessage();
      log.error("{} - not retrying; choose a matching endpoint in the web UI (Connect) or fix "
          + "opcua.security-policy / security-mode / identity.type and restart.", e.getMessage());
      discard(candidate);
      setState(ConnectionState.DISCONNECTED);
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
        return;
      }
      lastError = ConnectionFailureHints.describe(e);
      discard(candidate);
      if (!running || gen != generation.get()) {
        return;
      }
      long delay = backoffMillis(attempt);
      nextRetryAt = Instant.now().plusMillis(delay);
      log.warn("Connection attempt {} to {} failed: {}. Retrying in {} ms.", attempt, t.endpointUrl(), lastError, delay);
      boolean clientRejected = security.lastRejection() != null;
      ConnectionFailureHints.hint(e, t, props, security, clientRejected).ifPresent(h -> log.warn("HINT: {}", h));
      try {
        pendingRetry = executor.schedule(() -> attemptConnect(attempt + 1, gen), delay, TimeUnit.MILLISECONDS);
      } catch (RejectedExecutionException ignored) {
        // shutting down
      }
      // The state stays CONNECTING, so no state event: tell the web pages about the new error, retry
      // time and rejected server certificate.
      events.publishEvent(new ConnectionInfoChangedEvent(this));
    }
  }

  /**
   * Runs the next connection attempt now instead of after the back-off, e.g. right after the server
   * certificate was trusted. Only while the first connection to the current server is being
   * retried; once a session existed Milo reconnects by itself and reads the trust list on its next
   * secure channel. The decision is made on the connection thread, which may still be busy with an
   * attempt.
   */
  public void retryNow() {
    long gen = generation.get();
    try {
      executor.execute(() -> {
        if (running && gen == generation.get() && pendingRetry != null) {
          cancelPendingRetry();
          log.info("Retrying the connection to {} now", target.endpointUrl());
          attemptConnect(1, gen);
        }
      });
    } catch (RejectedExecutionException ignored) {
      // shutting down
    }
  }

  private List<EndpointDescription> getEndpoints(String endpointUrl) throws Exception {
    return DiscoveryClient.getEndpoints(endpointUrl, transport -> transport.setConnectTimeout(uint(5000)))
        .get(props.requestTimeoutMs(), TimeUnit.MILLISECONDS);
  }

  // endregion

  // region changing the server (web UI)

  /**
   * Closes the current session and connects to {@code newTarget} in the background. The target is
   * remembered without its password, so the client comes back to it after a restart.
   *
   * @throws EndpointChangeNotAllowedException if {@code opcua.allow-endpoint-change=false}
   * @throws IllegalArgumentException if a username identity has no password
   */
  public void connectTo(ConnectionTarget newTarget) {
    requireEndpointChangeAllowed();
    if (newTarget.needsPassword()) {
      throw new IllegalArgumentException("A password is required for user '" + newTarget.username() + "'");
    }
    submit(() -> switchTarget(newTarget, "web UI"));
  }

  /** Connects to the configured endpoint again and forgets the one chosen in the web UI. */
  public void resetToConfiguredTarget() {
    requireEndpointChangeAllowed();
    submit(() -> switchTarget(ConnectionTarget.of(props), "configuration"));
  }

  /** Closes the session and stays disconnected until {@link #connectTo} or a restart. */
  public void disconnect() {
    requireEndpointChangeAllowed();
    submit(() -> {
      generation.incrementAndGet();
      cancelPendingRetry();
      closeClient("disconnect requested in the web UI");
      lastError = null;
      log.info("Disconnected from {} as requested in the web UI", target.endpointUrl());
      setState(ConnectionState.DISCONNECTED);
    });
  }

  /** GetEndpoints of any server, for the Connect dialog. Blocks the calling (HTTP) thread. */
  public List<EndpointInfo> discoverEndpoints(String endpointUrl) throws Exception {
    requireEndpointChangeAllowed();
    String url = ConnectionTarget.parse(endpointUrl, null, null, null, null, null).endpointUrl(); // validates
    return getEndpoints(url).stream().map(EndpointSelector::toInfo).toList();
  }

  public ConnectionTarget getTarget() {
    return target;
  }

  private void switchTarget(ConnectionTarget newTarget, String source) {
    ConnectionTarget previous = target;
    generation.incrementAndGet();
    cancelPendingRetry();
    closeClient("connecting to " + newTarget.endpointUrl());
    boolean serverChanged = !newTarget.sameServer(previous);
    target = newTarget;
    targetSource = source;
    lastError = null;
    nextRetryAt = null;
    selectedEndpoint = null;
    lastEndpoints = List.of();
    if (security != null) {
      security.clearPendingRejection();
    }
    if (serverChanged) {
      // A different server: its first session is not a reconnect, and nothing of the old one applies.
      everConnected = false;
      namespaceArray = List.of();
      serverStartTime = null;
    }
    if ("web UI".equals(source)) {
      targetStore.save(newTarget);
    } else {
      targetStore.clear();
    }
    log.info("Connecting to {} ({}; previously {})", newTarget.describe(), source, previous.describe());
    setState(ConnectionState.CONNECTING);
    events.publishEvent(new ConnectionTargetChangedEvent(this, previous, newTarget));
    if (initializeSecurity()) {
      attemptConnect(1, generation.get());
    }
  }

  private void closeClient(String reason) {
    OpcUaClient old = client;
    client = null; // the session listener ignores events of a client that is no longer current
    sessionId = null;
    sessionName = null;
    connectedSince = null;
    if (old == null) {
      return;
    }
    try {
      old.disconnectAsync().get(5, TimeUnit.SECONDS);
      log.info("Session closed ({})", reason);
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      log.warn("Error while closing the session ({}): {}", reason, ConnectionFailureHints.describe(e));
    }
  }

  private void cancelPendingRetry() {
    ScheduledFuture<?> retry = pendingRetry;
    pendingRetry = null;
    if (retry != null) {
      retry.cancel(false);
    }
  }

  private void requireEndpointChangeAllowed() {
    if (!props.allowEndpointChange()) {
      throw new EndpointChangeNotAllowedException();
    }
  }

  private void submit(Runnable task) {
    try {
      executor.execute(() -> {
        try {
          task.run();
        } catch (RuntimeException e) {
          lastError = ConnectionFailureHints.describe(e);
          log.warn("Connection change failed: {}", lastError, e);
        }
      });
    } catch (RejectedExecutionException e) {
      throw new IllegalStateException("The client is shutting down");
    }
  }

  // endregion

  // region client construction

  /**
   * Servers advertise endpoint URLs with their own hostname, which is often not resolvable from the
   * client (Docker, NAT, gateways). By default the host and port of the target URL are used.
   */
  private EndpointDescription maybeRewriteEndpointUrl(EndpointDescription endpoint, ConnectionTarget t) {
    if (!props.rewriteEndpointUrl()) {
      return endpoint;
    }
    String host = EndpointUtil.getHost(t.endpointUrl());
    int port = EndpointUtil.getPort(t.endpointUrl());
    EndpointDescription rewritten = EndpointUtil.updateUrl(endpoint, host, port);
    if (!rewritten.getEndpointUrl().equals(endpoint.getEndpointUrl())) {
      log.info("Server advertises {}; connecting to {} instead (opcua.rewrite-endpoint-url=true)",
          endpoint.getEndpointUrl(), rewritten.getEndpointUrl());
    }
    return rewritten;
  }

  private OpcUaClient createClient(EndpointDescription endpoint, ConnectionTarget t) throws Exception {
    OpcUaClientConfig config =
        OpcUaClientConfig.builder()
            .setEndpoint(endpoint)
            .setApplicationName(LocalizedText.english(props.applicationName()))
            .setApplicationUri(props.applicationUri())
            .setProductUri("urn:demo:sensor-client:product")
            .setSessionName(() -> props.applicationName() + "@" + localHostname())
            .setKeyPair(security.keyPair())
            .setCertificate(security.certificate())
            .setCertificateChain(security.certificateChain())
            .setCertificateValidator(security.certificateValidator())
            .setIdentityProvider(identityProvider(t))
            .setRequestTimeout(uint(props.requestTimeoutMs()))
            .setSessionTimeout(uint(props.sessionTimeoutMs()))
            .build();
    OpcTcpClientTransportConfig transport = OpcTcpClientTransportConfig.newBuilder().setConnectTimeout(uint(5000)).build();
    return new BatchingOpcUaClient(config, new OpcTcpClientTransport(transport),
        props.discovery().browseBatchSize(), props.discovery().readBatchSize());
  }

  private IdentityProvider identityProvider(ConnectionTarget t) {
    if (t.identityType() == IdentityType.USERNAME) {
      // The password is encrypted with the server certificate, which is validated with our trust list.
      return new UsernameProvider(t.username(), t.password(), security.certificateValidator());
    }
    return new AnonymousProvider();
  }

  private long backoffMillis(int attempt) {
    long delay = props.reconnect().initialDelayMs() << Math.min(attempt - 1, 20);
    return Math.min(delay, props.reconnect().maxDelayMs());
  }

  private void discard(OpcUaClient candidate) {
    if (candidate == null) {
      return;
    }
    if (client == candidate) {
      client = null;
    }
    // Milo keeps retrying a client whose first connect failed; disconnect stops that state machine.
    candidate.disconnectAsync();
  }

  // endregion

  // region session listener

  /** Milo calls this on its own threads; the work is handed to the connection thread. */
  private final class SessionListener implements SessionActivityListener {

    private final OpcUaClient owner;

    SessionListener(OpcUaClient owner) {
      this.owner = owner;
    }

    @Override
    public void onSessionActive(UaSession session) {
      submit(() -> handleSessionActive(owner, session));
    }

    @Override
    public void onSessionInactive(UaSession session) {
      submit(() -> handleSessionInactive(owner, session));
    }

    private void submit(Runnable task) {
      try {
        executor.execute(task);
      } catch (RejectedExecutionException ignored) {
        // application is stopping
      }
    }
  }

  private void handleSessionActive(OpcUaClient owner, UaSession session) {
    if (owner != client || !running) {
      return;
    }
    NodeId previousSessionId = sessionId;
    boolean reconnect = everConnected;
    boolean sameSession = previousSessionId != null && previousSessionId.equals(session.getSessionId());

    sessionId = session.getSessionId();
    sessionName = session.getSessionName();
    everConnected = true;
    connectedSince = Instant.now();
    lastError = null;
    nextRetryAt = null;
    security.clearPendingRejection();

    List<String> previousNamespaces = namespaceArray;
    Instant previousStartTime = serverStartTime;
    try {
      // Updates the client's NamespaceTable, so nsu= NodeIds resolve to the server's current indexes.
      NamespaceTable table = owner.readNamespaceTable();
      namespaceArray = List.of(table.toArray());
      log.info("NamespaceArray: {}", namespaceArray);
    } catch (Exception e) {
      log.warn("Could not read the NamespaceArray: {}", ConnectionFailureHints.describe(e));
      namespaceArray = Arrays.asList(owner.getNamespaceTable().toArray());
    }
    Instant startTime = readServerStartTime(owner);
    serverStartTime = startTime;

    boolean serverRestarted = false;
    if (reconnect) {
      serverRestarted = startTime == null || previousStartTime == null
          ? !sameSession // StartTime unknown: a new session may belong to a restarted server
          : !startTime.equals(previousStartTime);
      boolean namespacesChanged = !previousNamespaces.isEmpty() && !previousNamespaces.equals(namespaceArray);
      if (namespacesChanged) {
        logNamespaceChanges(previousNamespaces, namespaceArray);
      }
      if (serverRestarted || namespacesChanged) {
        resetTypeCaches(owner, serverRestarted, previousStartTime, startTime);
      }
    }

    if (reconnect) {
      reconnects.incrementAndGet();
      metrics.reconnected();
      log.info(
          "Reconnected to {}: {} (session {})",
          target.endpointUrl(),
          sameSession ? "existing session re-activated on a new secure channel" : "a new session was created",
          sessionId.toParseableString());
    } else {
      log.info(
          "Connected to {}: session {} ('{}') activated with {} identity",
          selectedEndpoint == null ? target.endpointUrl() : selectedEndpoint.getEndpointUrl(),
          sessionId.toParseableString(), sessionName, target.identityType());
    }
    setState(ConnectionState.CONNECTED);
    events.publishEvent(
        new OpcUaSessionActivatedEvent(this, owner, sessionId.toParseableString(), reconnect, sameSession, serverRestarted));
  }

  /** ServerStatus.StartTime, or null if the server does not report it. Runs on the connection thread. */
  private static Instant readServerStartTime(OpcUaClient owner) {
    try {
      DataValue value =
          owner.read(0.0, TimestampsToReturn.Neither,
                  List.of(new ReadValueId(NodeIds.Server_ServerStatus_StartTime, AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE)))
              .getResults()[0];
      if (value.statusCode().isGood() && value.value().value() instanceof DateTime time) {
        Instant instant = time.getJavaInstant();
        return instant.equals(DateTime.MIN_VALUE.getJavaInstant()) ? null : instant;
      }
    } catch (UaException | RuntimeException e) {
      log.debug("Could not read ServerStatus.StartTime: {}", ConnectionFailureHints.describe(e));
    }
    return null;
  }

  /** Logs every namespace URI whose index differs from the previous session, and new or gone URIs. */
  private static void logNamespaceChanges(List<String> before, List<String> after) {
    Set<String> uris = new LinkedHashSet<>(before);
    uris.addAll(after);
    for (String uri : uris) {
      int was = before.indexOf(uri);
      int now = after.indexOf(uri);
      if (was == now) {
        continue;
      }
      if (was < 0) {
        log.info("NamespaceArray changed: {} is new at ns={}", uri, now);
      } else if (now < 0) {
        log.info("NamespaceArray changed: {} (was ns={}) is gone", uri, was);
      } else {
        log.info("NamespaceArray changed: {} moved from ns={} to ns={}; NodeIds are kept with the namespace URI, so they "
            + "still resolve", uri, was, now);
      }
    }
  }

  /**
   * Milo keeps the same OpcUaClient across reconnects, with the DataType, VariableType and
   * ObjectType trees and the dynamic structure codecs it read from the server. After a restart or
   * a namespace change they may describe the old model, so they are dropped and read again on next
   * use (by discovery or the value decoder, never on a Milo thread).
   */
  private static void resetTypeCaches(OpcUaClient owner, boolean serverRestarted, Instant before, Instant after) {
    owner.resetDataTypeTree(); // also resets the dynamic DataTypeManager and EncodingContext
    owner.resetVariableTypeTree();
    owner.resetObjectTypeTree();
    if (serverRestarted && before != null && after != null) {
      log.info("The server restarted (ServerStatus.StartTime {} -> {}): cached type information is read again", before, after);
    } else if (serverRestarted) {
      log.info("A new session was created and the server's StartTime is unknown: cached type information is read again");
    } else {
      log.info("The NamespaceArray changed: cached type information is read again");
    }
  }

  private void handleSessionInactive(OpcUaClient owner, UaSession session) {
    if (owner != client || !running) {
      return;
    }
    connectedSince = null;
    log.warn(
        "Session {} is no longer active (connection lost). Milo reconnects automatically and will try to "
            + "re-activate the session or transfer the subscription to a new one.",
        session.getSessionId().toParseableString());
    setState(ConnectionState.RECONNECTING);
  }

  private void setState(ConnectionState newState) {
    ConnectionState previous = state.getAndSet(newState);
    if (previous != newState) {
      log.debug("Connection state {} -> {}", previous, newState);
      events.publishEvent(new ConnectionStateChangedEvent(this, previous, newState));
    }
  }

  // endregion

  // region accessors

  public ConnectionState getState() {
    return state.get();
  }

  /** The client while a session is active. */
  public Optional<OpcUaClient> getClient() {
    OpcUaClient c = client;
    return state.get() == ConnectionState.CONNECTED && c != null ? Optional.of(c) : Optional.empty();
  }

  /**
   * The client while a session is active.
   *
   * @throws NotConnectedException otherwise
   */
  public OpcUaClient requireClient() {
    return getClient().orElseThrow(() -> new NotConnectedException(state.get(), lastError));
  }

  /**
   * True while {@code c} is the client of the current target, also while Milo reconnects it. False
   * once the client was closed to connect elsewhere or on request, so results that were obtained
   * with it can be discarded.
   */
  public boolean isCurrentClient(OpcUaClient c) {
    return c != null && c == client;
  }

  public long getReconnectCount() {
    return reconnects.get();
  }

  public String getLastError() {
    return lastError;
  }

  /** The client certificate and trust list; empty until loaded (or if loading failed, see {@link #getLastError()}). */
  public Optional<ClientSecurity> security() {
    return Optional.ofNullable(security);
  }

  /**
   * Endpoints offered by the server. With {@code refresh} a new GetEndpoints call is made (works
   * even while not connected); otherwise the result of the last connection attempt is returned.
   */
  public List<EndpointInfo> getEndpoints(boolean refresh) throws Exception {
    if (refresh) {
      lastEndpoints = List.copyOf(getEndpoints(target.endpointUrl()));
    }
    return lastEndpoints.stream().map(EndpointSelector::toInfo).toList();
  }

  public ConnectionInfo snapshot(SubscriptionInfo subscription) {
    EndpointDescription endpoint = selectedEndpoint;
    NodeId sid = sessionId;
    ConnectionState current = state.get();
    boolean connected = current == ConnectionState.CONNECTED;
    ConnectionTarget t = target;
    ClientSecurity s = security;
    return new ConnectionInfo(
        current,
        t.endpointUrl(),
        endpoint == null ? null : endpoint.getEndpointUrl(),
        t.securityPolicy().name(),
        String.valueOf(t.securityMode()),
        t.identityType().name(),
        t.username(),
        props.applicationUri(),
        connected && sid != null ? sid.toParseableString() : null,
        connected ? sessionName : null,
        connectedSince,
        reconnects.get(),
        lastError,
        nextRetryAt,
        s == null ? null : s.pendingRejection(),
        namespaceArray,
        serverStartTime,
        props.endpointUrl(),
        targetSource,
        props.allowEndpointChange(),
        subscription);
  }

  private static String localHostname() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (Exception e) {
      return "localhost";
    }
  }

  // endregion
}
