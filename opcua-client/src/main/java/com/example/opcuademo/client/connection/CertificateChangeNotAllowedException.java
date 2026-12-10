package com.example.opcuademo.client.connection;

/** Changing the trust list through the API is turned off ({@code opcua.allow-trust-list-change=false}). */
public class CertificateChangeNotAllowedException extends RuntimeException {

  public CertificateChangeNotAllowedException() {
    super("Changing the certificate trust list from the web page is turned off (opcua.allow-trust-list-change=false)");
  }
}
