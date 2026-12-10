package com.example.opcuademo.client.api;

import com.example.opcuademo.client.connection.CertificateService;
import com.example.opcuademo.client.model.CertificateOverview;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The client certificate and the trust list for server certificates (the web page's Certificates
 * dialog). Changing requests need {@code opcua.allow-trust-list-change=true}, otherwise 403.
 *
 * <p>Trusting takes a JSON body on purpose: a browser sends such a request to another site only
 * after a CORS preflight, which this API does not answer, so other web pages cannot trust a
 * certificate in the background. DELETE needs a preflight anyway.
 */
@RestController
@RequestMapping("/api/certificates")
@Tag(name = "Certificates", description = "The client certificate and the trust list for server certificates")
public class CertificateController {

  private static final MediaType PKIX_CERT = MediaType.parseMediaType("application/pkix-cert");

  /** Body of {@code POST /api/certificates/trust}. */
  public record TrustRequest(
      @Schema(description = "SHA-1 thumbprint of a rejected certificate, 40 hex digits",
          example = "3b73d3f69c160c9b37c3881eaa29acfb3c027aa9") String thumbprint) {}

  private final CertificateService certificates;

  public CertificateController(CertificateService certificates) {
    this.certificates = certificates;
  }

  @GetMapping
  @Operation(summary = "The client certificate, the trusted, issuer and rejected server certificates, and the "
      + "server certificate rejected at the last connection attempt")
  public CertificateOverview overview() {
    return certificates.overview();
  }

  @GetMapping("/client")
  @Operation(summary = "Download the client certificate (DER), to import it into a server's trust list")
  public ResponseEntity<byte[]> clientCertificate() {
    return ResponseEntity.ok()
        .contentType(PKIX_CERT)
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("client-certificate.der").build().toString())
        .body(certificates.clientCertificateDer());
  }

  @PostMapping(path = "/trust", consumes = MediaType.APPLICATION_JSON_VALUE)
  @Operation(summary = "Trust a rejected server certificate",
      description = "Moves it from pki/rejected/certs to pki/trusted/certs (CA certificates of its chain go to "
          + "pki/issuer/certs) and, if the client is waiting to retry the connection, retries now.")
  public CertificateOverview trust(@RequestBody TrustRequest request) {
    return certificates.trust(request.thumbprint());
  }

  @DeleteMapping("/trusted/{thumbprint}")
  @Operation(summary = "Remove a server certificate from the trust list",
      description = "It moves back to the rejected certificates. An open session stays; the next new secure "
          + "channel to that server is refused.")
  public CertificateOverview removeTrust(@Parameter(description = "SHA-1 thumbprint, 40 hex digits") @PathVariable String thumbprint) {
    return certificates.removeTrust(thumbprint);
  }

  @DeleteMapping("/rejected/{thumbprint}")
  @Operation(summary = "Delete a rejected server certificate",
      description = "If the client keeps connecting to that server, the next attempt rejects it again.")
  public CertificateOverview deleteRejected(@Parameter(description = "SHA-1 thumbprint, 40 hex digits") @PathVariable String thumbprint) {
    return certificates.deleteRejected(thumbprint);
  }
}
