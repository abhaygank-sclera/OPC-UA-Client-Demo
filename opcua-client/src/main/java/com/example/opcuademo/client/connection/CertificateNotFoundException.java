package com.example.opcuademo.client.connection;

/** No certificate with this thumbprint in the requested part of the trust list (HTTP 404). */
public class CertificateNotFoundException extends RuntimeException {

  public CertificateNotFoundException(String where, String thumbprint) {
    super("No " + where + " certificate with SHA-1 thumbprint " + thumbprint);
  }
}
