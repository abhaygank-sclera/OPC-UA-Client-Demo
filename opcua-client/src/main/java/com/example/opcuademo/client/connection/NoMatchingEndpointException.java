package com.example.opcuademo.client.connection;

/** The server offers no endpoint for the configured security policy, mode and identity type. */
public class NoMatchingEndpointException extends Exception {

  public NoMatchingEndpointException(String message) {
    super(message);
  }
}
