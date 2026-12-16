package com.example.opcuademo.client.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.opcuademo.client.connection.OpcUaConnectionManager;
import com.example.opcuademo.client.discovery.SensorRegistry;
import com.example.opcuademo.client.model.CertificateInfo;
import com.example.opcuademo.client.model.CertificateOverview;
import com.example.opcuademo.client.model.ConnectionInfo;
import com.example.opcuademo.client.model.ConnectionState;
import com.example.opcuademo.client.model.SensorDefinition;
import com.example.opcuademo.client.model.ServerCertificateRejection;
import com.example.opcuademo.client.subscription.ReadingStore;
import com.example.opcuademo.client.subscription.SensorSubscriptionService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Basic256Sha256 + SignAndEncrypt + user name/password, including the certificate trust workflow
 * an operator goes through on first contact: the client rejects the unknown server certificate,
 * stores it in {@code pki/rejected/certs} and reports it in {@code /api/connection}; trusting it
 * through the REST API (what the web page's prompt does) connects right away. The demo server
 * trusts the client certificate automatically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecureUsernameConnectionIT {

  private static final String UNKNOWN_THUMBPRINT = "0".repeat(40);

  private static DemoServerFixture server;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    server = new DemoServerFixture("secure").start();
    registry.add("opcua.endpoint-url", server::endpointUrl);
    // These tests expect every discovered variable to be monitored (the default is only what VDMS onboards).
    registry.add("opcua.subscription.monitor", () -> "all");
    registry.add("opcua.security-policy", () -> "Basic256Sha256");
    registry.add("opcua.security-mode", () -> "SignAndEncrypt");
    registry.add("opcua.trust-all-server-certs", () -> "false");
    registry.add("opcua.identity.type", () -> "username");
    registry.add("opcua.identity.username", () -> "opcuser");
    registry.add("opcua.identity.password", () -> "opcpass");
    registry.add("opcua.discovery.include-all-variables", () -> "false"); // checks the 6 sensors of the demo server
    AnonymousConnectionIT.commonProperties(registry, server);
    // A back-off long enough to tell "trusting retried at once" from "the next retry came anyway".
    registry.add("opcua.reconnect.max-delay-ms", () -> "30000");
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
  void untrustedServerCertificateIsRejectedUntilItIsTrustedThroughTheApi() {
    Path pki = server.baseDir().resolve("client").resolve("pki");
    Path trusted = pki.resolve("trusted").resolve("certs");

    // Back-off 1, 2, 4, 8 s: wait until the next attempt is several seconds away.
    await("server certificate rejected, next attempt more than 4 s away").atMost(Duration.ofSeconds(60))
        .until(() -> {
          ConnectionInfo info = info();
          return info.rejectedServerCertificate() != null && info.nextRetryAt() != null
              && info.nextRetryAt().isAfter(Instant.now().plusSeconds(4));
        });
    ConnectionInfo before = info();
    Instant scheduledRetry = before.nextRetryAt();
    ServerCertificateRejection rejection = before.rejectedServerCertificate();
    assertThat(before.state()).isNotEqualTo(ConnectionState.CONNECTED);
    assertThat(before.lastError()).contains("Bad_SecurityChecksFailed");
    assertThat(rejection.reason().name()).isEqualTo("Bad_SecurityChecksFailed");
    assertThat(rejection.canTrust()).isTrue();
    assertThat(rejection.hint()).contains("does not trust the server certificate");
    assertThat(rejection.certificate().selfSigned()).isTrue();
    String thumbprint = rejection.certificate().thumbprint();

    String connectionJson = rest.getForObject(url("/api/connection"), String.class);
    assertThat(connectionJson).contains("\"rejectedServerCertificate\":{").contains(thumbprint);

    CertificateOverview overview = rest.getForObject(url("/api/certificates"), CertificateOverview.class);
    assertThat(overview.rejected()).extracting(CertificateInfo::thumbprint).contains(thumbprint);
    assertThat(overview.trusted()).isEmpty();
    assertThat(overview.pendingRejection().certificate().thumbprint()).isEqualTo(thumbprint);
    assertThat(overview.changesAllowed()).isTrue();
    assertThat(overview.trustAllServerCerts()).isFalse();
    assertThat(files(trusted)).isEmpty();

    // What the web page's "Trust server certificate" button does.
    ResponseEntity<CertificateOverview> response =
        rest.postForEntity(url("/api/certificates/trust"), json(Map.of("thumbprint", thumbprint)), CertificateOverview.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody().trusted()).extracting(CertificateInfo::thumbprint).containsExactly(thumbprint);
    assertThat(response.getBody().rejected()).extracting(CertificateInfo::thumbprint).doesNotContain(thumbprint);
    assertThat(response.getBody().pendingRejection()).isNull();
    assertThat(files(trusted)).hasSize(1);

    await("connected right after trusting, before the scheduled retry").atMost(Duration.ofSeconds(10))
        .until(() -> connection.getState() == ConnectionState.CONNECTED);
    assertThat(Instant.now()).isBefore(scheduledRetry);
    assertThat(info().rejectedServerCertificate()).isNull();
  }

  @Test
  @Order(2)
  void sessionUsesBasic256Sha256SignAndEncryptAndTheUserIdentity() {
    ConnectionInfo info = info();
    assertThat(info.state()).isEqualTo(ConnectionState.CONNECTED);
    assertThat(info.securityPolicy()).isEqualTo("Basic256Sha256");
    assertThat(info.securityMode()).isEqualTo("SignAndEncrypt");
    assertThat(info.identityType()).isEqualTo("USERNAME");
    assertThat(info.username()).isEqualTo("opcuser");

    String body = rest.getForObject(url("/api/connection"), String.class);
    assertThat(body).contains("Basic256Sha256").doesNotContain("opcpass");
    String log = rest.getForObject(url("/api/client-log?limit=500"), String.class);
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

  @Test
  @Order(4)
  void clientCertificateCanBeDownloadedForTheServersTrustList() throws Exception {
    ResponseEntity<byte[]> response = rest.getForEntity(url("/api/certificates/client"), byte[].class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getContentType()).hasToString("application/pkix-cert");
    assertThat(response.getHeaders().getContentDisposition().getFilename()).isEqualTo("client-certificate.der");
    X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
        .generateCertificate(new ByteArrayInputStream(response.getBody()));
    CertificateOverview overview = rest.getForObject(url("/api/certificates"), CertificateOverview.class);
    assertThat(CertificateInfo.thumbprint(certificate)).isEqualTo(overview.clientCertificate().thumbprint());
    assertThat(overview.clientCertificate().applicationUri()).isEqualTo("urn:demo:sensor-client");
    assertThat(overview.clientCertificateUrl()).isEqualTo("/api/certificates/client");
  }

  @Test
  @Order(5)
  void removedTrustCanBeRestoredAndTheOpenSessionStays() {
    String thumbprint = rest.getForObject(url("/api/certificates"), CertificateOverview.class).trusted().get(0).thumbprint();

    ResponseEntity<CertificateOverview> removed =
        rest.exchange(url("/api/certificates/trusted/" + thumbprint), HttpMethod.DELETE, null, CertificateOverview.class);

    assertThat(removed.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(removed.getBody().trusted()).isEmpty();
    assertThat(removed.getBody().rejected()).extracting(CertificateInfo::thumbprint).contains(thumbprint);
    assertThat(connection.getState()).isEqualTo(ConnectionState.CONNECTED);

    ResponseEntity<CertificateOverview> restored =
        rest.postForEntity(url("/api/certificates/trust"), json(Map.of("thumbprint", thumbprint.toUpperCase())), CertificateOverview.class);

    assertThat(restored.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(restored.getBody().trusted()).extracting(CertificateInfo::thumbprint).containsExactly(thumbprint);
    assertThat(restored.getBody().rejected()).extracting(CertificateInfo::thumbprint).doesNotContain(thumbprint);
  }

  @Test
  @Order(6)
  void invalidCertificateRequestsAreRejected() {
    assertThat(rest.postForEntity(url("/api/certificates/trust"), json(Map.of("thumbprint", "../secret")), String.class)
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(rest.postForEntity(url("/api/certificates/trust"), json(Map.of("thumbprint", UNKNOWN_THUMBPRINT)), String.class)
        .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(rest.exchange(url("/api/certificates/trusted/" + UNKNOWN_THUMBPRINT), HttpMethod.DELETE, null, String.class)
        .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(rest.exchange(url("/api/certificates/rejected/xyz"), HttpMethod.DELETE, null, String.class)
        .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

    // A form or text/plain POST, which another web site could send without a CORS preflight.
    HttpHeaders text = new HttpHeaders();
    text.setContentType(MediaType.TEXT_PLAIN);
    assertThat(rest.postForEntity(url("/api/certificates/trust"), new HttpEntity<>(UNKNOWN_THUMBPRINT, text), String.class)
        .getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
  }

  private ConnectionInfo info() {
    return connection.snapshot(subscription.info());
  }

  private URI url(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  private static HttpEntity<Map<String, String>> json(Map<String, String> body) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    return new HttpEntity<>(body, headers);
  }

  private static List<Path> files(Path dir) {
    try (Stream<Path> files = Files.list(dir)) {
      return files.filter(Files::isRegularFile).toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
