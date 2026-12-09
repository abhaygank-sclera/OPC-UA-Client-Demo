package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.model.ConnectionState;

/** Thrown when an operation needs an active OPC UA session but there is none. */
public class NotConnectedException extends RuntimeException {

  private final ConnectionState state;

  public NotConnectedException(ConnectionState state, String lastError) {
    super("No active OPC UA session (state " + state + ")" + (lastError == null ? "" : ": " + lastError));
    this.state = state;
  }

  public ConnectionState getState() {
    return state;
  }
}
