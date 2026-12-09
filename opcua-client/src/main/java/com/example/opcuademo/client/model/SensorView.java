package com.example.opcuademo.client.model;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/** API view of a sensor: its metadata (unwrapped), latest reading and MonitoredItem state. */
public record SensorView(
    @JsonUnwrapped SensorDefinition sensor, SensorReading latest, MonitoringInfo monitoring) {}
