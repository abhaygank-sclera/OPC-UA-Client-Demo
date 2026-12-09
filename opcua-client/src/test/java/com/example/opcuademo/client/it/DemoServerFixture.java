package com.example.opcuademo.client.it;

import com.example.opcuademo.server.DemoOpcUaServer;
import com.example.opcuademo.server.DemoServerSettings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Runs the demo OPC UA server in-process on a free port with its own security directory and a
 * short communication-error cycle, so tests do not wait a full minute for it.
 */
final class DemoServerFixture {

  /** Device_1002 values are Bad_CommunicationError during the last 3 s of every 8 s. */
  static final long COMM_ERROR_INTERVAL_S = 8;
  static final long COMM_ERROR_DURATION_S = 3;

  private final DemoServerSettings settings;
  private final Path baseDir;
  private DemoOpcUaServer server;

  DemoServerFixture(String name) {
    try {
      this.baseDir = Files.createTempDirectory("opcua-it-" + name + "-");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    settings = new DemoServerSettings();
    settings.setPort(freePort());
    settings.setPath("/demo");
    settings.setHostnames(List.of("localhost"));
    settings.setSecurityDir(baseDir.resolve("server").toString());
    settings.setAutoTrustClients(true);
    settings.setAllowAnonymous(true);
    settings.setUsers(Map.of("opcuser", "opcpass"));
    DemoServerSettings.Simulation simulation = new DemoServerSettings.Simulation();
    simulation.setFanToggleSeconds(3);
    simulation.setCommErrorIntervalSeconds(COMM_ERROR_INTERVAL_S);
    simulation.setCommErrorDurationSeconds(COMM_ERROR_DURATION_S);
    settings.setSimulation(simulation);
  }

  synchronized DemoServerFixture start() {
    try {
      server = new DemoOpcUaServer(settings);
      server.start();
      return this;
    } catch (Exception e) {
      throw new IllegalStateException("Demo server did not start", e);
    }
  }

  synchronized void stop() {
    if (server != null) {
      server.stop();
      server = null;
    }
  }

  String endpointUrl() {
    return "opc.tcp://localhost:" + settings.getPort() + "/demo";
  }

  DemoOpcUaServer server() {
    return server;
  }

  /** The settings the next {@link #start()} uses, e.g. to restart the server with other namespaces. */
  DemoServerSettings settings() {
    return settings;
  }

  /** Per test class: client security dir, cache file, ... */
  Path baseDir() {
    return baseDir;
  }

  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      socket.setReuseAddress(true);
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
