package com.example.opcuademo.client.model;

/** Which rule classified a Variable as a sensor. */
public enum DetectionRule {
  /** TypeDefinition is (a subtype of) AnalogItemType, AnalogUnitType, DataItemType or a discrete item type. */
  TYPE_DEFINITION,
  /** The Variable has an EngineeringUnits or EURange property. */
  ENGINEERING_PROPERTY,
  /** Fallback heuristic: numeric/boolean, readable, name matches the configured pattern. */
  NAME_HEURISTIC,
  /** Any readable Variable ({@code opcua.discovery.include-all-variables=true}). */
  ANY_VARIABLE,
  /**
   * Not chosen by discovery: monitored only while a device it belongs to is open on the Devices page
   * ({@code GET /api/devices/live}).
   */
  ON_DEMAND
}
