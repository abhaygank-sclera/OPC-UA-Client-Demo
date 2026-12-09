package com.example.opcuademo.client.connection;

import com.example.opcuademo.client.model.ConnectionState;
import org.springframework.context.ApplicationEvent;

/** The connection state changed (published synchronously on the thread that changed it). */
public class ConnectionStateChangedEvent extends ApplicationEvent {

  private final ConnectionState previous;
  private final ConnectionState current;

  public ConnectionStateChangedEvent(Object source, ConnectionState previous, ConnectionState current) {
    super(source);
    this.previous = previous;
    this.current = current;
  }

  public ConnectionState getPrevious() {
    return previous;
  }

  public ConnectionState getCurrent() {
    return current;
  }
}
