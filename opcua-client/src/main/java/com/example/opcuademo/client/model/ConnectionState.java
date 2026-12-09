package com.example.opcuademo.client.model;

/** Client connection state as exposed by the API and the health indicator. */
public enum ConnectionState {
  /** Initial connection attempts (GetEndpoints, secure channel, session) are running or being retried. */
  CONNECTING,
  /** A session is active. */
  CONNECTED,
  /** The session was lost; Milo's session state machine is reconnecting. */
  RECONNECTING,
  /** Not connected and not trying (stopped, or a configuration error such as no matching endpoint). */
  DISCONNECTED
}
