package com.example.opcuademo.client.connection;

/** The client certificate and trust list are not loaded (yet), e.g. because PKI initialization failed (HTTP 503). */
public class CertificatesUnavailableException extends RuntimeException {

  public CertificatesUnavailableException(String detail) {
    super("The client certificate and trust list are not available" + (detail == null ? "" : ": " + detail));
  }
}
