package com.example.opcuademo.client.discovery;

/** A discovery run was requested while another one is still running. */
public class DiscoveryInProgressException extends RuntimeException {

  public DiscoveryInProgressException() {
    super("A discovery run is already in progress");
  }
}
