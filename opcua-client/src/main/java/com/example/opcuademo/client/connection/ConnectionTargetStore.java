package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Remembers the server chosen in the web page's Connect dialog ({@code opcua.connection-file}), so
 * the client connects to it again after a restart. The password is never written: a remembered
 * username target needs the password again, unless it is the configured user.
 */
@Component
public class ConnectionTargetStore {

  /** File format; no password field on purpose. */
  record StoredTarget(
      int formatVersion, String endpointUrl, String securityPolicy, String securityMode, String identityType,
      String username, Instant savedAt) {}

  private static final Logger log = LoggerFactory.getLogger(ConnectionTargetStore.class);
  private static final int FORMAT_VERSION = 1;

  private final ObjectMapper mapper;
  private final Path file;

  @Autowired
  public ConnectionTargetStore(ObjectMapper mapper, OpcUaClientProperties props) {
    this(mapper, props.connectionFile() == null || props.connectionFile().isBlank() ? null : Paths.get(props.connectionFile()));
  }

  /** @param file null to remember nothing */
  ConnectionTargetStore(ObjectMapper mapper, Path file) {
    this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
    this.file = file == null ? null : file.toAbsolutePath().normalize();
  }

  /** The remembered target without password, if one was saved and is still valid. */
  public Optional<ConnectionTarget> load() {
    if (file == null || !Files.exists(file)) {
      return Optional.empty();
    }
    try {
      StoredTarget stored = mapper.readValue(file.toFile(), StoredTarget.class);
      if (stored.formatVersion() != FORMAT_VERSION) {
        log.warn("Ignoring {}: format version {} (expected {})", file, stored.formatVersion(), FORMAT_VERSION);
        return Optional.empty();
      }
      return Optional.of(ConnectionTarget.parse(stored.endpointUrl(), stored.securityPolicy(), stored.securityMode(),
          stored.identityType(), stored.username(), null));
    } catch (IOException | IllegalArgumentException e) {
      log.warn("Ignoring unreadable connection file {}: {}", file, e.getMessage());
      return Optional.empty();
    }
  }

  /** Saves the target without its password (temp file + move). */
  public void save(ConnectionTarget target) {
    if (file == null) {
      return;
    }
    try {
      Files.createDirectories(file.getParent());
      Path temp = Files.createTempFile(file.getParent(), "connection", ".tmp");
      mapper.writeValue(temp.toFile(), new StoredTarget(FORMAT_VERSION, target.endpointUrl(), target.securityPolicy().name(),
          target.securityMode().name(), target.identityType().name(), target.username(), Instant.now()));
      try {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException atomicNotSupported) {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
      }
      log.info("Remembered {} in {} (without password)", target.describe(), file);
    } catch (IOException e) {
      log.warn("Could not write connection file {}: {}", file, e.getMessage());
    }
  }

  /** Forgets the remembered target, so the configured one is used again. */
  public void clear() {
    if (file == null) {
      return;
    }
    try {
      if (Files.deleteIfExists(file)) {
        log.info("Forgot the remembered server ({} deleted); the configured endpoint is used", file);
      }
    } catch (IOException e) {
      log.warn("Could not delete connection file {}: {}", file, e.getMessage());
    }
  }
}
