package com.example.opcuademo.client.config;

/**
 * The rules that find devices, strongest first (docs/DEVICE-DETECTION.md, section 4). A device
 * reports the first rule that matched it.
 */
public enum DeviceRule {
  /** Matches {@code opcua.devices.paths} or {@code opcua.devices.types}; folders too. */
  CONFIGURED,
  /** Its type is DI ComponentType or a subtype (DeviceType, SoftwareType, vendor types). */
  DI_TYPE,
  /** A direct child of DI's DeviceSet or Machinery's Machines, or of an Object named so below Objects. */
  ENTRY_POINT,
  /** It or its type has HasInterface to a DI or Machinery nameplate interface. */
  NAMEPLATE_INTERFACE,
  /** It has an Identification group holding Properties. */
  IDENTIFICATION,
  /** It has Properties with nameplate names (Manufacturer, SerialNumber, AssetId, ...). */
  NAMEPLATE_PROPERTIES,
  /**
   * Its type comes from a vendor namespace and it owns variables itself, or devices are among
   * its parts (HasComponent): an assembly, the parent of those devices.
   */
  VENDOR_TYPE,
  /** Fallback for variables no device claims: the nearest Object above them that is not a folder. */
  STRUCTURE
}
