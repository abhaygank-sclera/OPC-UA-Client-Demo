package com.example.opcuademo.dataapp;

import com.example.opcuademo.dataapp.Model.HandlerStats;
import com.example.opcuademo.dataapp.Model.IncomingBatch;
import com.example.opcuademo.dataapp.Model.IngestResult;
import com.example.opcuademo.dataapp.Model.Stats;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Stores incoming batches, tells the page, keeps counters and deletes old readings. */
@Service
public class IngestService {

  private static final Logger log = LoggerFactory.getLogger(IngestService.class);

  private final ReadingRepository repository;
  private final LiveStream live;
  private final DataAppProperties props;
  private final Map<String, HandlerStats> handlers = new ConcurrentHashMap<>();
  private final AtomicLong received = new AtomicLong();
  private final AtomicLong stored = new AtomicLong();
  private volatile Instant lastIngestAt;

  public IngestService(ReadingRepository repository, LiveStream live, DataAppProperties props) {
    this.repository = repository;
    this.live = live;
    this.props = props;
    log.info("Data app settings: {}", props);
  }

  public IngestResult ingest(IncomingBatch batch) {
    String handler = batch.handler() == null || batch.handler().isBlank() ? "unnamed" : batch.handler();
    ReadingRepository.Stored result = repository.store(handler, batch.readings());
    Instant now = Instant.now();
    lastIngestAt = now;
    received.addAndGet(batch.readings().size());
    stored.addAndGet(result.stored());
    handlers.merge(handler, new HandlerStats(batch.source(), 1, batch.readings().size(), now),
        (a, b) -> new HandlerStats(b.source(), a.batches() + 1, a.readings() + b.readings(), now));
    if (live.clients() > 0) {
      live.sensorsUpdated(repository.sensors(result.sensors()));
    }
    return new IngestResult(batch.readings().size(), result.stored(), result.duplicates());
  }

  public Stats stats() {
    ReadingRepository.Counts counts = repository.counts();
    return new Stats(counts.sensors(), counts.readings(), counts.oldest(), counts.newest(), counts.databaseBytes(),
        props.retentionHours(), props.maxRows(), lastIngestAt, received.get(), stored.get(), new TreeMap<>(handlers));
  }

  /** Every 5 minutes: readings older than the retention time, and the oldest beyond max-rows. */
  @Scheduled(initialDelay = 60_000, fixedDelay = 300_000)
  public void deleteOld() {
    try {
      long deleted = repository.deleteOld(Instant.now().minus(Duration.ofHours(props.retentionHours())), props.maxRows());
      if (deleted > 0) {
        log.info("Deleted {} readings older than {} h or beyond {} rows", deleted, props.retentionHours(), props.maxRows());
      }
    } catch (RuntimeException e) {
      log.warn("Deleting old readings failed: {}", e.getMessage());
    }
  }
}
