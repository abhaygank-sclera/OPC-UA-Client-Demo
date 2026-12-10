package com.example.opcuademo.client.connection;

import org.springframework.context.ApplicationEvent;

/**
 * The connection snapshot changed without a state change, e.g. a failed connection attempt set a
 * new {@code lastError}, {@code nextRetryAt} or rejected server certificate while the state stayed
 * CONNECTING. Published on the connection thread.
 */
public class ConnectionInfoChangedEvent extends ApplicationEvent {

  public ConnectionInfoChangedEvent(Object source) {
    super(source);
  }
}
