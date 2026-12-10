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
import java.time.Duration;
import java.util.List;
import com.example.opcuademo.client.discovery.BrowsePathPattern;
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
    @DefaultValue("true") boolean releaseSharedResourcesOnShutdown) {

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
    return "OpcUaClientProperties[endpointUrl=%s, securityPolicy=%s, securityMode=%s, applicationName=%s, applicationUri=%s, securityDir=%s, keystorePassword=****, trustAllServerCerts=%s, rewriteEndpointUrl=%s, identity=%s, allowEndpointChange=%s, allowTrustListChange=%s, connectionFile=%s, requestTimeoutMs=%d, sessionTimeoutMs=%d, reconnect=%s, discovery=%s, subscription=%s, devices=%s]"
        .formatted(endpointUrl, securityPolicy, securityMode, applicationName, applicationUri, securityDir,
            trustAllServerCerts, rewriteEndpointUrl, identity, allowEndpointChange, allowTrustListChange, connectionFile, requestTimeoutMs,
            sessionTimeoutMs, reconnect, discovery, subscription, devices);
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
      @NotNull @DefaultValue("30s") Duration rescanInterval,
      @DefaultValue("true") boolean watchModelChanges,
      @DefaultValue("false") boolean liveValuesOnly,
      @NotNull @DefaultValue("5s") Duration liveValueWindow) {

    public Discovery {
      excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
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
      @Min(100) @DefaultValue("2000") long staleCheckIntervalMs) {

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
   * The Devices page and {@code /api/devices}: which discovered Objects count as devices. A device
   * is the nearest Object above a variable that is not a folder (FolderType or a subtype), not a DI
   * ParameterSet or MethodSet, not an event, condition or state machine, and not excluded here.
   *
   * @param excludePaths browse-path patterns of Objects that are never devices, together with
   *     everything below them, e.g. {@code Objects/ServerControl} (Prosys' simulation controls);
   *     see {@link BrowsePathPattern}
   */
  public record Devices(List<@NotBlank String> excludePaths) {

    public Devices {
      excludePaths = excludePaths == null ? List.of() : List.copyOf(excludePaths);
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
}
