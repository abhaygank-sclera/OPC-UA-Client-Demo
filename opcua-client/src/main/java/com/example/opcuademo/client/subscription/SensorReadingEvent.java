package com.example.opcuademo.client.subscription;

import com.example.opcuademo.client.model.SensorReading;
import org.springframework.context.ApplicationEvent;

/**
 * A new value notification of a sensor. Published on the "opcua-data" thread (never on a Milo
 * thread); listeners should return quickly.
 */
public class SensorReadingEvent extends ApplicationEvent {

  private final SensorReading reading;
  private final SensorReading previous;

  public SensorReadingEvent(Object source, SensorReading reading, SensorReading previous) {
    super(source);
    this.reading = reading;
    this.previous = previous;
  }

  public SensorReading getReading() {
    return reading;
  }

  /** The reading before this one, or null. */
  public SensorReading getPrevious() {
    return previous;
  }
}
