package com.example.opcuademo.client.handler;

import com.example.opcuademo.client.model.SensorDefinition;

/**
 * Logic attached to particular sensors: it receives every new reading of the sensors it matches.
 * The configured handlers ({@code opcua.handlers}) forward readings over HTTP; any Spring bean
 * implementing this interface is attached the same way.
 *
 * <p>{@link #offer} runs on the thread that processes the subscription's notifications, so it must
 * return at once: queue the reading and do the work on a thread of the handler's own.
 */
public interface SensorHandler {

  /** Unique name, shown by {@code GET /api/handlers}. */
  String name();

  /** Whether this handler wants the readings of this sensor; asked again whenever the sensors change. */
  boolean matches(SensorDefinition sensor);

  /** Takes one reading of a matched sensor; must not block. */
  void offer(ForwardedReading reading);

  /** Counters and state for {@code GET /api/handlers}. */
  HandlerStatus status();

  /** Called once before the first reading. */
  default void start() {}

  /** Called once when the client stops; the last readings may be flushed here. */
  default void stop() {}
}
