package com.example.opcuademo.dataapp;

import com.example.opcuademo.dataapp.Model.History;
import com.example.opcuademo.dataapp.Model.IncomingBatch;
import com.example.opcuademo.dataapp.Model.IngestResult;
import com.example.opcuademo.dataapp.Model.SensorRow;
import com.example.opcuademo.dataapp.Model.Stats;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** The data app's API: ingest from the client's handlers, and what the page reads. */
@RestController
@RequestMapping("/api")
public class ApiController {

  private final IngestService ingest;
  private final ReadingRepository repository;
  private final LiveStream live;
  private final DataAppProperties props;

  public ApiController(IngestService ingest, ReadingRepository repository, LiveStream live, DataAppProperties props) {
    this.ingest = ingest;
    this.repository = repository;
    this.live = live;
    this.props = props;
  }

  /** What a handler POSTs: {@code {handler, source, sentAt, readings: [...]}}. */
  @PostMapping(path = "/readings", consumes = MediaType.APPLICATION_JSON_VALUE)
  public IngestResult readings(
      @RequestHeader(name = "X-Api-Key", required = false) String apiKey, @Valid @RequestBody IncomingBatch batch) {
    if (props.apiKeyRequired() && (apiKey == null || !MessageDigest.isEqual(
        apiKey.getBytes(StandardCharsets.UTF_8), props.apiKey().getBytes(StandardCharsets.UTF_8)))) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "missing or wrong X-Api-Key");
    }
    if (batch.readings().size() > props.maxBatch()) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
          "at most " + props.maxBatch() + " readings per request (dataapp.max-batch)");
    }
    return ingest.ingest(batch);
  }

  /** Every sensor with its latest reading. */
  @GetMapping("/sensors")
  public List<SensorRow> sensors() {
    return repository.sensors();
  }

  /** The readings of one sensor in the last {@code minutes}, at most {@code limit} (the newest), oldest first. */
  @GetMapping("/history")
  public History history(
      @RequestParam String server,
      @RequestParam String nodeId,
      @RequestParam(defaultValue = "60") int minutes,
      @RequestParam(defaultValue = "2000") int limit) {
    int span = Math.max(1, Math.min(minutes, 60 * 24 * 31));
    int max = Math.max(1, Math.min(limit, 20_000));
    return repository.history(server, nodeId, Instant.now().minus(Duration.ofMinutes(span)), max);
  }

  @GetMapping("/stats")
  public Stats stats() {
    return ingest.stats();
  }

  @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter stream() {
    return live.register();
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<Map<String, String>> storageFailed(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", String.valueOf(e.getMessage())));
  }
}
