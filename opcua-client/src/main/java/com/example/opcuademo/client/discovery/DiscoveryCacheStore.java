package com.example.opcuademo.client.discovery;

import com.example.opcuademo.client.config.OpcUaClientProperties;
import com.example.opcuademo.client.model.DiscoverySummary;
import com.example.opcuademo.client.model.SensorDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Persists discovered sensors as JSON so the client knows them before the first discovery run. The
 * cache belongs to one endpoint URL; it is ignored for any other server (e.g. after the Connect dialog
 * of the web page switched the client to another one).
 */
@Component
public class DiscoveryCacheStore {

  /** File format of the cache. */
  public record CacheFile(int formatVersion, String endpointUrl, Instant savedAt, DiscoverySummary summary, List<SensorDefinition> sensors) {}

  private static final Logger log = LoggerFactory.getLogger(DiscoveryCacheStore.class);
  private static final int FORMAT_VERSION = 1;

  private final ObjectMapper mapper;
  private final Path file;

  public DiscoveryCacheStore(ObjectMapper mapper, OpcUaClientProperties props) {
    this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
    this.file = Paths.get(props.discovery().cacheFile()).toAbsolutePath().normalize();
  }

  /** The cached sensors, if the cache exists, is readable and was written for {@code endpointUrl}. */
  public Optional<CacheFile> load(String endpointUrl) {
    if (!Files.exists(file)) {
      return Optional.empty();
    }
    try {
      CacheFile cache = mapper.readValue(file.toFile(), CacheFile.class);
      if (cache.formatVersion() != FORMAT_VERSION) {
        log.warn("Ignoring sensor cache {}: format version {} (expected {})", file, cache.formatVersion(), FORMAT_VERSION);
        return Optional.empty();
      }
      if (!endpointUrl.equals(cache.endpointUrl())) {
        log.info("Not using sensor cache {}: it was written for {} (current endpoint is {})", file, cache.endpointUrl(), endpointUrl);
        return Optional.empty();
      }
      return Optional.of(cache);
    } catch (IOException e) {
      log.warn("Ignoring unreadable sensor cache {}: {}", file, e.getMessage());
      return Optional.empty();
    }
  }

  /** Writes the cache atomically (temp file + move). */
  public void save(String endpointUrl, DiscoverySummary summary, List<SensorDefinition> sensors) {
    try {
      Files.createDirectories(file.getParent());
      Path temp = Files.createTempFile(file.getParent(), "discovered-sensors", ".tmp");
      mapper.writeValue(temp.toFile(), new CacheFile(FORMAT_VERSION, endpointUrl, Instant.now(), summary, sensors));
      try {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException atomicNotSupported) {
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
      }
      log.info("Saved {} sensors of {} to {}", sensors.size(), endpointUrl, file);
    } catch (IOException e) {
      log.warn("Could not write sensor cache {}: {}", file, e.getMessage());
    }
  }

  public Path file() {
    return file;
  }
}
