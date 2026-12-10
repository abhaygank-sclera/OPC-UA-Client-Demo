package com.example.opcuademo.client.config;

/** How the Devices page finds devices: {@code opcua.devices.detection}. */
public enum DeviceDetection {
  /** The rules of {@link DeviceRule}, strongest first; the structure rule only for what is left. */
  STANDARD,
  /** Only the structure rule: the nearest Object above a variable that is not a folder. */
  STRUCTURE
}
