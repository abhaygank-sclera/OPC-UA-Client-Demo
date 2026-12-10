package com.example.opcuademo.client.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** A local HTTP endpoint that records the batches handlers POST to it; it can be told to fail. */
public final class TestReceiver implements AutoCloseable {

  private final ObjectMapper json = new ObjectMapper();
  private final HttpServer server;
  final List<JsonNode> batches = new CopyOnWriteArrayList<>();
  final List<Map<String, List<String>>> headers = new CopyOnWriteArrayList<>();
  final AtomicInteger failNext = new AtomicInteger();
  final Map<String, Integer> attempts = new ConcurrentHashMap<>();

  public TestReceiver() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.createContext("/readings", exchange -> {
      byte[] body = exchange.getRequestBody().readAllBytes();
      attempts.merge("all", 1, Integer::sum);
      int status = 200;
      if (failNext.get() > 0) {
        failNext.decrementAndGet();
        status = 503;
      } else {
        batches.add(json.readTree(body));
        headers.add(Map.copyOf(exchange.getRequestHeaders()));
      }
      byte[] answer = (status == 200 ? "{\"stored\":1}" : "busy").getBytes();
      exchange.sendResponseHeaders(status, answer.length);
      exchange.getResponseBody().write(answer);
      exchange.close();
    });
    server.start();
  }

  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/readings";
  }

  /** Every reading received, in order. */
  public List<JsonNode> readings() {
    List<JsonNode> all = new ArrayList<>();
    batches.forEach(b -> b.get("readings").forEach(all::add));
    return all;
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
