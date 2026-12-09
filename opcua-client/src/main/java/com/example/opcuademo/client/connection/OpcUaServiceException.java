package com.example.opcuademo.client.connection;

import java.util.Optional;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

/** An OPC UA service call failed; carries the StatusCode when the server or stack reported one. */
public class OpcUaServiceException extends RuntimeException {

  private final transient StatusCode statusCode;

  public OpcUaServiceException(String message, StatusCode statusCode, Throwable cause) {
    super(message, cause);
    this.statusCode = statusCode;
  }

  /** Wraps any failure of an OPC UA call, extracting the StatusCode from UaException causes. */
  public static OpcUaServiceException of(String operation, Throwable t) {
    Throwable cause = ConnectionFailureHints.unwrap(t);
    StatusCode status = ConnectionFailureHints.statusCode(cause).orElse(null);
    return new OpcUaServiceException(operation + " failed: " + ConnectionFailureHints.describe(cause), status, cause);
  }

  public Optional<StatusCode> getStatusCode() {
    return Optional.ofNullable(statusCode);
  }
}
