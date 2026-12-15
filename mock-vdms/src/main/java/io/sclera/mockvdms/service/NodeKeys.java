package io.sclera.mockvdms.service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;

/** node_key and the time conversions shared by onboarding and the data ingest. */
public final class NodeKeys {

  private NodeKeys() {}

  /**
   * SHA-256 of the client's {@code nsu=} NodeId, 64 hex digits: the stable identity of a node on one
   * server. Readings carry the NodeId, so the ingest computes the same key without a lookup.
   */
  public static String of(String nodeId) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(nodeId.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 not available", e);
    }
  }

  /** ISO-8601 instant to epoch milliseconds; null if absent or not a time. */
  public static BigInteger epochMillis(String iso) {
    if (iso == null || iso.isBlank()) {
      return null;
    }
    try {
      return BigInteger.valueOf(Instant.parse(iso).toEpochMilli());
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  public static BigInteger now() {
    return BigInteger.valueOf(System.currentTimeMillis());
  }
}
