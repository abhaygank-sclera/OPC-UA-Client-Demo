package com.example.opcuademo.client.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
import com.example.opcuademo.client.discovery.TypeRefs;
import java.util.regex.PatternSyntaxException;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DeadbandType;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * All {@code opcua.*} settings, validated at startup. The security-related enums bind directly to
 * Milo's {@link SecurityPolicy}, {@link MessageSecurityMode}, {@link DataChangeTrigger} and {@link
 * DeadbandType}, so every value Milo supports can be configured.
 *
 * <p>{@link #toString()} masks the keystore and user passwords so the object can be logged.
 */
@Validated
@ConfigurationProperties(prefix = "opcua")
public record OpcUaClientProperties(
    @NotBlank @Pattern(regexp = "^opc\\.tcp://.+", message = "must be an opc.tcp:// URL") String endpointUrl,
    @NotNull @DefaultValue("None") SecurityPolicy securityPolicy,
    @NotNull @DefaultValue("None") MessageSecurityMode securityMode,
    @NotBlank @DefaultValue("SensorDemoClient") String applicationName,
    @NotBlank @DefaultValue("urn:demo:sensor-client") String applicationUri,
    @NotBlank @DefaultValue("./security/client") String securityDir,
    @NotBlank @DefaultValue("changeit") String keystorePassword,
    @DefaultValue("false") boolean trustAllServerCerts,
    @DefaultValue("true") boolean rewriteEndpointUrl,
    @Valid @NotNull @DefaultValue Identity identity,
    @DefaultValue("true") boolean allowEndpointChange,
    @DefaultValue("true") boolean allowTrustListChange,
    @NotNull @DefaultValue("./data/connection.json") String connectionFile,
    @Min(1000) @DefaultValue("10000") long requestTimeoutMs,
    @Min(10000) @DefaultValue("120000") long sessionTimeoutMs,
    @Valid @NotNull @DefaultValue Reconnect reconnect,
    @Valid @NotNull @DefaultValue Discovery discovery,
    @Valid @NotNull @DefaultValue Subscription subscription,
    @Valid @NotNull @DefaultValue Devices devices,
    List<@Valid @NotNull Handler> handlers,
    @DefaultValue("true") boolean releaseSharedResourcesOnShutdown) {

  public OpcUaClientProperties {
    handlers = handlers == null ? List.of() : List.copyOf(handlers);
  }

  @AssertTrue(message = "handlers must have unique names")
  public boolean isHandlerNamesUnique() {
    Set<String> names = new HashSet<>();
    return handlers == null || handlers.stream().allMatch(h -> h.name() == null || names.add(h.name()));
  }

  @AssertTrue(message = "security-mode must be None exactly when security-policy is None (and never Invalid)")
  public boolean isSecurityConsistent() {
    if (securityPolicy == null || securityMode == null) {
      return true;
    }
    if (securityMode == MessageSecurityMode.Invalid) {
      return false;
    }
    return (securityPolicy == SecurityPolicy.None) == (securityMode == MessageSecurityMode.None);
  }

  @Override
  public String toString() {
    return "OpcUaClientProperties[endpointUrl=%s, securityPolicy=%s, securityMode=%s, applicationName=%s, applicationUri=%s, securityDir=%s, keystorePassword=****, trustAllServerCerts=%s, rewriteEndpointUrl=%s, identity=%s, allowEndpointChange=%s, allowTrustListChange=%s, connectionFile=%s, requestTimeoutMs=%d, sessionTimeoutMs=%d, reconnect=%s, discovery=%s, subscription=%s, devices=%s, handlers=%s]"
        .formatted(endpointUrl, securityPolicy, securityMode, applicationName, applicationUri, securityDir,
            trustAllServerCerts, rewriteEndpointUrl, identity, allowEndpointChange, allowTrustListChange, connectionFile, requestTimeoutMs,
            sessionTimeoutMs, reconnect, discovery, subscription, devices, handlers);
  }

  public enum IdentityType {
    ANONYMOUS,
    USERNAME
  }

  /** User identity token used in ActivateSession. */
  public record Identity(
      @NotNull @DefaultValue("anonymous") IdentityType type, String username, String password) {

    @AssertTrue(message = "identity.username and identity.password are required when identity.type=username")
    public boolean isComplete() {
      return type != IdentityType.USERNAME || (username != null && !username.isBlank() && password != null);
    }

    @Override
    public String toString() {
      return "Identity[type=%s, username=%s, password=%s]"
          .formatted(type, username, password == null ? null : "****");
    }
  }

  /** Back-off for the initial connection (after that, Milo's session state machine reconnects). */
  public record Reconnect(
      @Min(100) @DefaultValue("1000") long initialDelayMs,
      @Min(1000) @DefaultValue("30000") long maxDelayMs) {}

  /**
   * Address-space crawl: it records every node below the browse roots (any NodeClass), selects the
   * Variables to monitor, and is kept up to date by rescans.
   *
   * @param includeAllVariables every readable Variable below the browse roots is monitored, whatever
   *     its name, type or data type (rule 4); on by default. Off, only Variables that look like
   *     sensors (rules 1 to 3) are monitored; every node is still discovered either way
   * @param excludePaths browse-path patterns of subtrees to skip, e.g. {@code Objects/ComplianceNodes}
   *     or <code>&#42;&#42;/Alarms</code>; see {@link BrowsePathPattern}
   * @param excludeTypes ObjectTypes whose instances are skipped with everything below them, subtypes
   *     included: server infrastructure rather than data. Each entry is a NodeId ({@code i=2004},
   *     {@code nsu=...;i=...}) or a type's BrowseName ({@code MyAlarmType}). Default: ServerType,
   *     AliasNameCategoryType, BaseEventType (events, conditions, alarms) and StateMachineType. Empty
   *     turns it off. The Server object, Types and Views are skipped by NodeId either way
   * @param rescanInterval how often the address space is crawled again to find added or removed
   *     nodes; 0 turns the periodic rescan off
   * @param watchModelChanges subscribe to the server's model change events (GeneralModelChangeEvent)
   *     and rescan as soon as one arrives; servers that do not send them are covered by the rescan
   * @param liveValuesOnly keep only variables that carry a live value: numeric or boolean scalars whose
   *     value, status or source timestamp changes. Drops the static values (configuration, set points,
   *     test data) that the other rules, and above all {@code includeAllVariables}, would also select
   * @param liveValueWindow how long a newly found variable is watched for a change before it counts as
   *     static; later rescans check static ones again, so slower values are picked up then
   */
  public record Discovery(
      @NotEmpty @DefaultValue("i=85") List<@NotBlank String> browseRoots,
      @Min(1) @Max(100) @DefaultValue("15") int maxDepth,
      @DefaultValue("true") boolean skipNamespaceZero,
      @DefaultValue("true") boolean runOnStartup,
      @NotBlank @DefaultValue("./data/discovered-sensors.json") String cacheFile,
      @Min(0) @DefaultValue("1000") int maxReferencesPerNode,
      @Min(1) @Max(1000) @DefaultValue("50") int browseBatchSize,
      @Min(1) @Max(10000) @DefaultValue("500") int readBatchSize,
      @Valid @NotNull @DefaultValue Fallback fallback,
      @DefaultValue("true") boolean includeAllVariables,
      List<@NotBlank String> excludePaths,
      @DefaultValue({"i=2004", "i=23456", "i=2041", "i=2299"}) List<@NotBlank String> excludeTypes,
      @NotNull @DefaultValue("30s") Duration rescanInterval,
      @DefaultValue("true") boolean watchModelChanges,
      @DefaultValue("false") boolean liveValuesOnly,
      @NotNull @DefaultValue("5s") Duration liveValueWindow) {

    public Discovery {
      excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
      excludeTypes = excludeTypes == null ? List.of() : List.copyOf(excludeTypes);
    }

    @AssertTrue(message = "discovery.exclude-types contains an invalid NodeId")
    public boolean isExcludeTypesValid() {
      return TypeRefs.isValid(excludeTypes);
    }

    @AssertTrue(message = "discovery.rescan-interval must be 0 (off) or at least 1 second")
    public boolean isRescanIntervalValid() {
      return rescanInterval == null || rescanInterval.isZero() || rescanInterval.compareTo(Duration.ofSeconds(1)) >= 0;
    }

    @AssertTrue(message = "discovery.live-value-window must be between 0 and 60 seconds")
    public boolean isLiveValueWindowValid() {
      return liveValueWindow == null || (!liveValueWindow.isNegative() && liveValueWindow.compareTo(Duration.ofSeconds(60)) <= 0);
    }

    @AssertTrue(message = "discovery.exclude-paths contains an invalid pattern")
    public boolean isExcludePathsValid() {
      try {
        excludePaths.forEach(BrowsePathPattern::compile);
        return true;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
  }

  /**
   * Rule 3 of sensor detection: numeric/boolean, readable, and a name matching {@link #namePattern}.
   * Off by default because it is a heuristic.
   */
  public record Fallback(
      @DefaultValue("false") boolean enabled,
      @NotBlank @DefaultValue("(?i)temp|humid|co2|pressure|flow|level|pv|value") String namePattern) {

    @AssertTrue(message = "discovery.fallback.name-pattern is not a valid regular expression")
    public boolean isNamePatternValid() {
      try {
        java.util.regex.Pattern.compile(namePattern);
        return true;
      } catch (PatternSyntaxException | NullPointerException e) {
        return false;
      }
    }
  }

  /** CreateSubscription / CreateMonitoredItems parameters (see README for what each one does). */
  public record Subscription(
      @DecimalMin("10") @DefaultValue("1000") double publishingIntervalMs,
      @Min(1) @DefaultValue("10") long maxKeepAliveCount,
      @Min(3) @DefaultValue("30") long lifetimeCount,
      @Min(0) @DefaultValue("0") long maxNotificationsPerPublish,
      @Min(0) @Max(255) @DefaultValue("0") int priority,
      @DecimalMin("0") @DefaultValue("500") double samplingIntervalMs,
      @Min(1) @DefaultValue("1") long queueSize,
      @DefaultValue("true") boolean discardOldest,
      @NotNull @DefaultValue("StatusValue") DataChangeTrigger trigger,
      @NotNull @DefaultValue("Absolute") DeadbandType deadbandType,
      @DecimalMin("0") @DefaultValue("0.1") double deadbandValue,
      @Min(1) @Max(10000) @DefaultValue("500") int batchSize,
      @Min(1) @Max(1000000) @DefaultValue("10000") int maxMonitoredItems,
      @Min(1) @Max(100000) @DefaultValue("500") int historySize,
      @Min(100) @DefaultValue("2000") long staleCheckIntervalMs,
      @NotNull @DefaultValue("all") MonitorSelection monitor) {

    @AssertTrue(message = "subscription.lifetime-count must be at least 3 x max-keep-alive-count")
    public boolean isLifetimeValid() {
      return lifetimeCount >= 3 * maxKeepAliveCount;
    }

    @AssertTrue(message = "subscription.deadband-value must be between 0 and 100 for deadband-type Percent")
    public boolean isPercentDeadbandValid() {
      return deadbandType != DeadbandType.Percent || deadbandValue <= 100.0;
    }
  }

  /**
   * The Devices page and {@code /api/devices}: which discovered Objects count as devices (see
   * docs/DEVICE-DETECTION.md).
   *
   * @param detection {@code standard}: the rules of {@code rules}, strongest first (OPC UA DI and
   *     Machinery markers, nameplate data, vendor types, then the structure rule for what is left);
   *     {@code structure}: only the structure rule, the nearest Object above a variable that is not
   *     a folder, as before the standard rules existed ({@code paths}, {@code types} and
   *     {@code rules} are then ignored)
   * @param excludePaths browse-path patterns of Objects that are never devices, together with
   *     everything below them, e.g. {@code Objects/ServerControl} (Prosys' simulation controls);
   *     see {@link BrowsePathPattern}
   * @param paths rule CONFIGURED: browse-path patterns of Objects that are devices, folders included,
   *     e.g. {@code Objects/Channel1/*} for a gateway that shows every device as a folder of tags
   * @param types rule CONFIGURED: ObjectTypes whose instances are devices, subtypes included; a NodeId
   *     ({@code nsu=...;i=...}) or a type's BrowseName ({@code PumpType})
   * @param rules the rules that may find devices; leave one out to switch it off for a server where
   *     it misfires. They are always tried in the order of {@link DeviceRule}
   */
  public record Devices(
      @NotNull @DefaultValue("standard") DeviceDetection detection,
      List<@NotBlank String> excludePaths,
      List<@NotBlank String> paths,
      List<@NotBlank String> types,
      @DefaultValue({"CONFIGURED", "DI_TYPE", "ENTRY_POINT", "NAMEPLATE_INTERFACE", "IDENTIFICATION",
          "NAMEPLATE_PROPERTIES", "VENDOR_TYPE", "REPEATED_LAYOUT", "STRUCTURE"}) List<@NotNull DeviceRule> rules) {

    public Devices {
      excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
      paths = paths == null ? List.of() : List.copyOf(paths);
      types = types == null ? List.of() : List.copyOf(types);
      rules = rules == null ? List.of() : List.copyOf(rules);
    }

    @AssertTrue(message = "devices.paths contains an invalid pattern")
    public boolean isPathsValid() {
      try {
        paths.forEach(BrowsePathPattern::compile);
        return true;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }

    @AssertTrue(message = "devices.types contains an invalid NodeId")
    public boolean isTypesValid() {
      return TypeRefs.isValid(types);
    }

    @AssertTrue(message = "devices.exclude-paths contains an invalid pattern")
    public boolean isExcludePathsValid() {
      try {
        excludePaths.forEach(BrowsePathPattern::compile);
        return true;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
  }

  /**
   * A per-sensor handler: the readings of the sensors it matches are forwarded to another
   * application over HTTP (docs/HOW-IT-WORKS.md, section 7).
   *
   * @param name unique name; sent with every batch and shown by {@code GET /api/handlers}
   * @param enabled false keeps the handler configured but sends nothing
   * @param paths browse-path globs of the sensors, e.g. {@code Objects/Boilers/Boiler #1/**}
   * @param nodeIds sensor NodeIds, written as {@code /api/sensors} shows them
   */
  public record Handler(
      @NotBlank String name,
      @DefaultValue("true") boolean enabled,
      List<@NotBlank String> paths,
      List<@NotBlank String> nodeIds,
      @Valid @NotNull Forward forward) {

    public Handler {
      paths = paths == null ? List.of() : List.copyOf(paths);
      nodeIds = nodeIds == null ? List.of() : List.copyOf(nodeIds);
    }

    @AssertTrue(message = "a handler needs at least one entry in paths or node-ids")
    public boolean isMatchingSomething() {
      return !paths.isEmpty() || !nodeIds.isEmpty();
    }

    @AssertTrue(message = "handler paths contain an invalid pattern")
    public boolean isPathsValid() {
      try {
        paths.forEach(BrowsePathPattern::compile);
        return true;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
  }

  /**
   * Where a handler sends its readings: batches of JSON, POSTed to {@code url}.
   *
   * @param headers sent with every request, e.g. an API key; their values are never logged
   * @param batchSize at most this many readings per request
   * @param flushIntervalMs a smaller batch is sent after this long
   * @param bufferCapacity readings kept while the target is slow or down; beyond it the oldest are
   *     dropped (and counted)
   * @param maxBackoffMs longest wait between two attempts after failures (starting at 1 s, doubling)
   */
  public record Forward(
      @NotBlank String url,
      Map<String, String> headers,
      @Min(1) @Max(10000) @DefaultValue("200") int batchSize,
      @Min(50) @DefaultValue("1000") long flushIntervalMs,
      @Min(10) @DefaultValue("10000") int bufferCapacity,
      @Min(100) @DefaultValue("5000") long timeoutMs,
      @Min(1000) @DefaultValue("30000") long maxBackoffMs) {

    public Forward {
      headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    @AssertTrue(message = "forward.url must be an absolute http:// or https:// URL")
    public boolean isUrlValid() {
      try {
        URI uri = URI.create(url);
        return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null;
      } catch (IllegalArgumentException | NullPointerException e) {
        return false;
      }
    }

    @Override
    public String toString() {
      Map<String, String> masked = new LinkedHashMap<>();
      headers.keySet().forEach(k -> masked.put(k, "****"));
      return "Forward[url=%s, headers=%s, batchSize=%d, flushIntervalMs=%d, bufferCapacity=%d, timeoutMs=%d, maxBackoffMs=%d]"
          .formatted(url, masked, batchSize, flushIntervalMs, bufferCapacity, timeoutMs, maxBackoffMs);
    }
  }
}
