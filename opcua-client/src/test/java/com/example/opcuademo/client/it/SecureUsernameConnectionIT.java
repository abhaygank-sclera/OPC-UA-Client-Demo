package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Basic256Sha256 + SignAndEncrypt + user name/password, including the certificate trust workflow
 * an operator goes through on first contact: the client rejects the unknown server certificate and
 * stores it in {@code pki/rejected/certs}; moving it to {@code pki/trusted/certs} lets the next
 * connection attempt succeed (the trust list directory is watched, no restart needed). The demo
 * server trusts the client certificate automatically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecureUsernameConnectionIT {

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("secure").start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    registry.add("opcua.security-policy", () -> "Basic256Sha256");
    registry.add("opcua.security-mode", () -> "SignAndEncrypt");
    registry.add("opcua.trust-all-server-certs", () -> "false");
    registry.add("opcua.identity.type", () -> "username");
    registry.add("opcua.identity.username", () -> "opcuser");
    registry.add("opcua.identity.password", () -> "opcpass");
    registry.add("opcua.discovery.include-all-variables", () -> "false"); // checks the 6 sensors of the demo server
    AnonymousConnectionIT.commonProperties(registry, server);
  }

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.stop();
    }
  }

  @LocalServerPort int port;
  @Autowired TestRestTemplate rest;
  @Autowired OpcUaConnectionManager connection;
  @Autowired SensorRegistry registry;
  @Autowired ReadingStore store;
  @Autowired SensorSubscriptionService subscription;

  @Test
  @Order(1)
  void untrustedServerCertificateIsRejectedUntilAnOperatorTrustsIt() throws Exception {
    Path pki = server.baseDir().resolve("client").resolve("pki");
    Path rejected = pki.resolve("rejected").resolve("certs");
    Path trusted = pki.resolve("trusted").resolve("certs");

    await("server certificate rejected by the client").atMost(Duration.ofSeconds(30))
        .until(() -> !certificates(rejected).isEmpty() && connection.getLastError() != null);
    assertThat(connection.getState()).isNotEqualTo(ConnectionState.CONNECTED);
    assertThat(connection.getLastError()).contains("Bad_SecurityChecksFailed");
    assertThat(certificates(trusted)).isEmpty();

    // What the README tells the operator to do.
    for (Path certificate : certificates(rejected)) {
      Files.move(certificate, trusted.resolve(certificate.getFileName()));
    }

    await("connected after trusting the server certificate").atMost(Duration.ofSeconds(60))
        .until(() -> connection.getState() == ConnectionState.CONNECTED);
  }

  @Test
  @Order(2)
  void sessionUsesBasic256Sha256SignAndEncryptAndTheUserIdentity() {
    ConnectionInfo info = connection.snapshot(subscription.info());
    assertThat(info.state()).isEqualTo(ConnectionState.CONNECTED);
    assertThat(info.securityPolicy()).isEqualTo("Basic256Sha256");
    assertThat(info.securityMode()).isEqualTo("SignAndEncrypt");
    assertThat(info.identityType()).isEqualTo("USERNAME");
    assertThat(info.username()).isEqualTo("opcuser");

    String body = rest.getForObject(URI.create("http://localhost:" + port + "/api/connection"), String.class);
    assertThat(body).contains("Basic256Sha256").doesNotContain("opcpass");
    String log = rest.getForObject(URI.create("http://localhost:" + port + "/api/client-log?limit=500"), String.class);
    assertThat(log).contains("Basic256Sha256").doesNotContain("opcpass");
  }

  @Test
  @Order(3)
  void discoversAndReceivesValuesOverTheEncryptedChannel() {
    await("6 sensors monitored").atMost(Duration.ofSeconds(30))
        .until(() -> registry.size() == 6 && subscription.info().monitoredItems() == 6);
    assertThat(registry.all()).extracting(SensorDefinition::nodeId)
        .containsExactlyInAnyOrderElementsOf(AnonymousConnectionIT.EXPECTED_SENSORS);
    await("values for all sensors").atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(store.latestAll().keySet()).containsAll(AnonymousConnectionIT.EXPECTED_SENSORS));
  }

  private static List<Path> certificates(Path dir) {
    try (Stream<Path> files = Files.list(dir)) {
      return files.filter(Files::isRegularFile).toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
