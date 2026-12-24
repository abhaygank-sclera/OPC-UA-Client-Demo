# Telling devices, their properties and their variables apart

This document collects what the OPC UA standards say about recognising, in any server's address
space:

* which Objects are **devices**,
* which nodes are a device's **properties** (nameplate, identification, settings), and
* which nodes are its **variables** (measurements, parameters, process data),

and turns it into a detection algorithm, which this client implements.

> **Status:** implemented (section 7 says how, and where it differs from the first plan). It is
> the default (`opcua.devices.detection: standard`); `structure` brings back the simpler rule the
> client used first. How it fits into the rest of the client is in
> [HOW-IT-WORKS.md, section 6](HOW-IT-WORKS.md#6-device-detection-and-device-data).

* [1. In short](#1-in-short)
* [2. Words used](#2-words-used)
* [3. What the standards say](#3-what-the-standards-say)
* [4. Detection algorithm](#4-detection-algorithm)
* [5. Applied to the servers in this project](#5-applied-to-the-servers-in-this-project)
* [6. Limits](#6-limits)
* [7. Implementation in this client](#7-implementation-in-this-client)
* [8. Which folders hold device values](#8-which-folders-hold-device-values)
* [9. Sources](#9-sources)

---

## 1. In short

| Question | Standard answer | Strength |
|---|---|---|
| Is this Variable a **property** or a **data variable**? | Property: reached with **HasProperty**, type **PropertyType**, always a leaf. Data variable: reached with **HasComponent**, type **BaseDataVariableType** or a subtype. | Firm rule of the core specification (Part 3). Works on every server. |
| Is this Object only a **group**? | Type **FolderType** or a subtype (DI's FunctionalGroupType too); the standard containers **ParameterSet**, **MethodSet** (DI) and **SignalSet** (PA-DIM); the standard DI Objects **DeviceSet**, **DeviceFeatures**, **NetworkSet** and **DeviceTopology**. | Firm for FolderType; container names come from companion specifications. |
| Is this Object **server infrastructure**? | Type **ServerType** (Server), **AliasNameCategoryType** (Aliases), subtypes of **BaseEventType** and **StateMachineType**; the Types and Views folders. | Firm: these types are defined by the core specification. |
| Is this Object a **device**? | The core specification has **no device marker**. Companion specifications give two standard entry points: **DI `DeviceSet`** (devices are instances of subtypes of DI **ComponentType**) and **Machinery `Machines`**. Nameplate **interfaces** and an **Identification** group mark devices anywhere. | Firm where the server implements DI or Machinery; otherwise a fallback is needed. |

So a client can extract devices dynamically by checking the strongest markers first and falling
back to the structure rule this client already uses (section 4). It cannot be exact on every
server: OPC UA lets a server model its data however it likes, and a device can only be found if
its structure or types say so somewhere. Section 6 lists where it works, where it guesses and
where it fails; a per-server setting (rule 0) covers servers whose model says nothing.

---

## 2. Words used

| Word | Meaning |
|---|---|
| **Object** | A node that stands for a thing: a device, a part, a folder, the server itself. |
| **Variable** | A node that holds a value. It is either a *Property* or a *DataVariable*. |
| **Property** | A Variable that describes its parent (Manufacturer, SerialNumber, EngineeringUnits). |
| **DataVariable** | A Variable that is part of its parent's content (Temperature, Power, a parameter). |
| **TypeDefinition** | The type of an Object or Variable, linked with the *HasTypeDefinition* reference. Every Object and Variable has exactly one. |
| **HasSubtype** | Links a type to its subtypes. "X is a subtype of Y" is found by following it. |
| **Folder** | An Object of type FolderType: it only groups other nodes. |
| **Interface** | An ObjectType that a node "implements", linked with *HasInterface* (e.g. the nameplate interfaces of DI). |
| **AddIn** | An Object that adds a feature to its parent, linked with *HasAddIn* (e.g. Machinery's Identification). |
| **Namespace** | Every NodeId belongs to a namespace URI. Namespace 0 (`http://opcfoundation.org/UA/`) holds what the core specification defines. |

---

## 3. What the standards say

Quotes are verbatim from the specification pages unless marked *(summary)*.

### 3.1 Property or data variable

This is a firm rule of the core specification and the most useful one: it needs no companion
specification.

| | **Property** | **DataVariable** |
|---|---|---|
| Reached with | **HasProperty** (`i=46`): a Property "shall be the TargetNode of at least one HasProperty Reference" and "shall not be the TargetNode of any HasComponent Reference" (Part 3 §5.6.3) | **HasComponent** (`i=47`): "a HasComponent Reference pointing to a Variable Node identifies it as a DataVariable" (Part 3 §5.6.4) |
| TypeDefinition | **PropertyType** (`i=68`): "all Properties shall point to the PropertyType" (Part 3 §5.6.3); "It is not allowed to subtype this VariableType" (Part 5 §7.3) | **BaseDataVariableType** (`i=63`) or a subtype (Part 5 §7.4), e.g. **DataItemType** (`i=2365`), **AnalogItemType** (`i=2368`) |
| Children | None: "Properties are the leaf of any hierarchy" (Part 3 §5.6.3); "Properties are not allowed to have Properties" (Part 3 §4.5.2) | Only when complex: "DataVariables may have additional DataVariables, but only if they are complex" (Part 3 §4.5.3) |
| Meaning | "Properties are used to define the characteristics of Nodes" (Part 3 §5.6.3) | "DataVariables represent the content of an Object" (Part 3 §4.5.3) |

Data Access (Part 8 §3.1.1) describes DataItems as "live automation data, that is, data that
represents currently valid information"; an AnalogItem is a "DataItem that represents
continuously-variable physical quantities" (§3.1.2). Their EngineeringUnits and EURange are
Properties of the variable.

**Consequence:** the children of a variable (EngineeringUnits, EURange, a structure's fields,
Prosys' ValueSimulation) belong to that variable, never directly to the device.

### 3.2 Folder or object with meaning

* **FolderType** (`i=61`): "Instances of this ObjectType are used to organise the AddressSpace into
  a hierarchy of Nodes" (Part 5 §6.6); they "have no other semantic than organizing of the
  AddressSpace" (Part 3 §5.5.3). Subtypes count as folders too.
* **Organizes vs HasComponent:** "HasComponent References identify the DataVariables, the Methods
  and Objects contained in the Object", while Organizes "should be used only for Objects of the
  ObjectType FolderType" (Part 3 §5.5.1). Because that is a *should*, Organizes alone is not a
  reliable folder marker; the TypeDefinition is.
* **BaseObjectType** (`i=58`) is the fallback type: "Servers should avoid using this ObjectType and
  use a more specific type, if possible" (Part 5 §6.2). Many servers still use it for everything,
  so it says nothing either way.
* **Standard containers** (companion specifications, section 3.4): DI's **ParameterSet** and
  **MethodSet** are "standard containers for systems that have a flat list of Parameters or
  Methods with unique names" (DI §4.3); DI's **FunctionalGroupType** is a subtype of FolderType,
  "used to structure Nodes like Properties, Parameters and Methods according to their application"
  (DI §4.4.1); PA-DIM's **SignalSet** is "a container object for the process variables of the
  device" (PA-DIM §7.1.2).

### 3.3 Server infrastructure

The core specification describes its standard nodes as "standardised instances used for
diagnostics or as entry points to server-specific Nodes" (Part 5, Scope). They can be recognised
by type, so no NodeId or namespace rule is needed:

| Node | TypeDefinition | What it is |
|---|---|---|
| `Server` (`i=2253`) | **ServerType** (`i=2004`) | "The Server Object … is based on the ServerType" (Part 5 §4.1): ServerStatus, ServerCapabilities, ServerDiagnostics, VendorServerInfo, ServerRedundancy, Namespaces. |
| `Aliases` (`i=23470`) | **AliasNameCategoryType** (`i=23456`) | "The AliasNameCategoryType is a subtype of FolderType" (Part 17 §6.3.1); "This is the root folder for all alias related Objects" (§9.2). Alternate names for other nodes, not device data. |
| Alarms, conditions, events | subtypes of **BaseEventType** (`i=2041`) | Event notifiers, not devices. |
| State machines | subtypes of **StateMachineType** (`i=2299`) | The state of something else (e.g. a device's operating state). |
| `Types` (`i=86`), `Views` (`i=87`) | FolderType | Type definitions and views, outside `Objects`. |

All of the TypeDefinitions above were checked against the Prosys server used in this project.

### 3.4 Devices

The core specification defines no "device" type. Part 3 only says that Objects "are used to
represent systems, system components, real-world objects and software objects" (§5.5.1). Devices
are defined by **companion specifications**, which a server may or may not implement. A client can
tell which ones it implements from the server's **NamespaceArray** (section 4, step 0).

#### DI: OPC 10000-100 "Devices" (namespace `http://opcfoundation.org/UA/DI/`)

The base for most device-related companion specifications.

| Topic | What the specification says |
|---|---|
| **Entry point** | **`DeviceSet`** (`i=5001`), organized by the Objects folder: "The DeviceSet Object is the starting point to locate Devices." It "shall either directly or indirectly reference all instances of a subtype of ComponentType"; for a device made of parts "only the root instance shall be referenced from the DeviceSet Object" (§4.9). |
| **What a device is** | An instance of a subtype of **ComponentType** (`i=15063`, abstract). Its subtypes are **DeviceType** (`i=1002`) and **SoftwareType** (`i=15106`). "There will be no instances of a DeviceType itself, only of concrete subtypes" (§4.7), e.g. a vendor's `XyzTransmitterType`. All derive from **TopologyElementType** (`i=1001`, abstract), whose other subtypes **BlockType** (`i=1003`) and **ConnectionPointType** (`i=6308`) are parts of a device, not devices. |
| **Properties** | The nameplate, as Properties from the interfaces **IVendorNameplateType** (`i=15035`): Manufacturer, ManufacturerUri, Model, ProductCode, HardwareRevision, SoftwareRevision, DeviceRevision, DeviceManual, DeviceClass, SerialNumber, ProductInstanceUri, RevisionCounter (§4.5.2); and **ITagNameplateType** (`i=15048`): AssetId, ComponentName. ComponentType applies both (§4.6). |
| **Variables** | Parameters in **`ParameterSet`** (`i=5002` in TopologyElementType), linked with HasComponent, type BaseDataVariableType or a subtype (§4.3). A Parameter is "synonymous to an OPC UA DataVariable" (§3.1.9). Methods are in **`MethodSet`** (`i=5003`). |
| **Groups** | **FunctionalGroupType** (`i=1005`) instances Organize the same Properties, Parameters and Methods by purpose. Standard names: Identification, Configuration, Tuning, Maintenance, Diagnostics, Statistics, Status, Operational ("Parameters and Methods useful for during normal operation, like process data"), OperationCounters (§4.4). "A FunctionalGroup called Identification can be used to organize identification information" (§4.4.2); `Identification` is `i=6014` in TopologyElementType. |
| **Health** | `DeviceHealth` from **IDeviceHealthType** (`i=15051`) is a **DataVariable** (HasComponent), not a Property (§4.7). |
| **Client discovery** | Only the DeviceSet rule. The specification gives no recipe such as "find all DeviceType instances". |

#### Machinery: OPC 40001-1 (namespace `http://opcfoundation.org/UA/Machinery/`)

| Topic | What the specification says |
|---|---|
| **Entry point** | **`Machines`** (`i=1001`), a FolderType organized by the Objects folder. "All machines shall be easy to find in an OPC UA Server" (§5.2). *(summary of §9.2:)* all Objects representing Machines "shall be referenced directly from this Object", and clients "shall not access it via its parent but directly via its standardized NodeId". |
| **What a machine is** | Whatever `Machines` references. "The specification intentionally does not define an ObjectType representing a MachineryItem" (§6.3.1); a MachineryItem is a "Machine or component of a Machine" (§3.2.1). |
| **Properties** | The **Identification AddIn**: "The AddIn MachineIdentificationType with the default name "2:Identification"" (§8.1), linked with HasAddIn. **MachineIdentificationType** (`i=1012`) derives from **MachineryItemIdentificationType** (`i=1004`), a subtype of DI's FunctionalGroupType; all its members are Properties (Manufacturer, SerialNumber, ProductInstanceUri, Model, YearOfConstruction, AssetId, Location, …) through **IMachineryItemVendorNameplateType** (`i=1003`), **IMachineVendorNameplateType** (`i=1010`) and **IMachineTagNameplateType** (`i=1011`) (§8.2–8.6). |
| **Parts** | Components in a **MachineComponentsType** (`i=1006`) object; "All components of a machine shall be easy to find" (§5.4). Each identifiable component has its own Identification. |
| **Variables** | Not prescribed by Machinery; other companion specifications built on it add them. |

#### PA-DIM: OPC 30081 (process automation devices)

* "Instances of PADIMType represent devices in the real-world" (§6.1). PADIMType is built from a
  set of interfaces, among them DI's IDeviceHealthType (§6.1); its supertype is defined in §7.2,
  which was not read.
* **Process values** are separated from the rest: "The ISignalSetType provides the interface to
  process variables of the device", and the **SignalSet** is "a container object for the process
  variables of the device" (§7.1.2).

#### Markers any client can check

* **Interfaces:** "Clients can detect the implementation of Interfaces by filtering for the
  HasInterface Reference" (Part 3 §4.10.2). **HasInterface** (`i=17603`) is a
  *non-hierarchical* reference: a normal browse of the hierarchy does not return it, so it needs
  its own Browse. Interfaces may be applied to the Object or to its ObjectType.
* **AddIns:** "To identify instances as an AddIn, the HasAddIn Reference or a subtype shall be
  used" (Part 3 §4.10.3). **HasAddIn** (`i=17604`) is a subtype of HasComponent, so a normal browse
  of the hierarchy already returns it.

Both reference types were checked on the Prosys server used in this project.

### 3.5 What the standards do not give

* **No core device flag.** Without DI or Machinery, a server has no standard way to say "this is
  a device".
* **No "find all instances of a type" service in practice.** *(summary of Part 4 §5.10:)* the Query
  service set is "Deprecated in version 1.05.06 because the Service Set has not been adopted by
  OPC UA Applications". A client has to browse.
* **OPC 10000-21 (Device Onboarding)** is not about the address space. Its scope is "the life cycle
  of Devices and Composites and mechanisms to verify their authenticity, set up their security and
  maintain their configuration" (§1): certificates, tickets and registrars. A device's identity
  (manufacturer, model, serial number, ProductInstanceUri) is carried in certificates and signed
  tickets there, not in device nodes.

### 3.6 NodeId reference

NodeIds are given with the namespace URI (`nsu=`), because the namespace *index* differs from
server to server.

| Standard | Name | NodeId |
|---|---|---|
| Core | Objects folder / Server / Aliases | `i=85` / `i=2253` / `i=23470` |
| Core | BaseObjectType / FolderType | `i=58` / `i=61` |
| Core | PropertyType / BaseDataVariableType | `i=68` / `i=63` |
| Core | DataItemType / AnalogItemType | `i=2365` / `i=2368` |
| Core | ServerType / AliasNameCategoryType | `i=2004` / `i=23456` |
| Core | BaseEventType / StateMachineType | `i=2041` / `i=2299` |
| Core | HasProperty / HasComponent / HasInterface / HasAddIn | `i=46` / `i=47` / `i=17603` / `i=17604` |
| DI | DeviceSet | `nsu=http://opcfoundation.org/UA/DI/;i=5001` |
| DI | TopologyElementType / ComponentType | `nsu=http://opcfoundation.org/UA/DI/;i=1001` / `;i=15063` |
| DI | DeviceType / SoftwareType | `nsu=http://opcfoundation.org/UA/DI/;i=1002` / `;i=15106` |
| DI | BlockType / ConnectionPointType | `nsu=http://opcfoundation.org/UA/DI/;i=1003` / `;i=6308` |
| DI | FunctionalGroupType | `nsu=http://opcfoundation.org/UA/DI/;i=1005` |
| DI | ParameterSet / MethodSet / Identification (in TopologyElementType) | `nsu=http://opcfoundation.org/UA/DI/;i=5002` / `;i=5003` / `;i=6014` |
| DI | IVendorNameplateType / ITagNameplateType / IDeviceHealthType | `nsu=http://opcfoundation.org/UA/DI/;i=15035` / `;i=15048` / `;i=15051` |
| Machinery | Machines | `nsu=http://opcfoundation.org/UA/Machinery/;i=1001` |
| Machinery | MachineIdentificationType / MachineryItemIdentificationType | `nsu=http://opcfoundation.org/UA/Machinery/;i=1012` / `;i=1004` |
| Machinery | MachineComponentsType | `nsu=http://opcfoundation.org/UA/Machinery/;i=1006` |
| Machinery | IMachineryItemVendorNameplateType / IMachineVendorNameplateType / IMachineTagNameplateType | `nsu=http://opcfoundation.org/UA/Machinery/;i=1003` / `;i=1010` / `;i=1011` |

Core NodeIds were checked on the Prosys server; DI and Machinery numbers come from the official
CSV files in [OPCFoundation/UA-Nodeset](https://github.com/OPCFoundation/UA-Nodeset) (branch
`latest`).

---

## 4. Detection algorithm

Language-neutral; section 7 maps it onto this client, and section 6 lists its limits.

### Step 0: which standards does the server implement?

Read the server's **NamespaceArray** (`i=2255`, read on every session anyway). The DI rules apply
only if it contains `http://opcfoundation.org/UA/DI/`; the Machinery rules only if it contains
`http://opcfoundation.org/UA/Machinery/`. When they apply, read the entry points `DeviceSet` and
`Machines` directly by NodeId (Machinery asks clients to do exactly that).

**Half-done DI.** Some servers copy the DI layout without the DI namespace: an Object named
`DeviceSet` (or `Machines`) under the Objects folder, in the server's own namespace. Prosys is an
example (section 5). When the standard entry point is missing, an Object directly below `Objects`
whose BrowseName is `DeviceSet` or `Machines` (in any namespace) is used as the entry point
instead. This is a match on the name only, so rule 2 marks it as a heuristic.

### Step 1: skip infrastructure by type

While browsing from `Objects`, skip every Object whose TypeDefinition is **ServerType**,
**AliasNameCategoryType**, or a subtype of **BaseEventType** or **StateMachineType**, with its
subtree. Subtypes are found by following HasSubtype in the server's type hierarchy. Paths a user
lists in a configuration (this client's `opcua.devices.exclude-paths`) are skipped as well.

### Step 2: find the devices, strongest rule first

Each device records the rule that found it (`detectedBy`). The first matching rule wins.

| # | `detectedBy` | Test on an Object | Kind |
|---|---|---|---|
| 0 | `CONFIGURED` | It matches a device **path** or **type** configured for this server (see below). Checked first, and it also applies to folders. | Manual override |
| 1 | `DI_TYPE` | Its TypeDefinition is a subtype of DI **ComponentType** (DeviceType, SoftwareType, vendor subtypes), wherever it is found. | Standard |
| 2 | `ENTRY_POINT` | It is referenced **directly** from an entry point: DI **DeviceSet** or Machinery **Machines** (by NodeId), or, on a half-done DI server, from an Object named `DeviceSet` or `Machines` below `Objects` (step 0). DI's own DeviceFeatures, a child of DeviceSet, is no device. Only direct children count: DI references "only the root instance" of a device from DeviceSet, and Machinery references every machine directly from Machines. | Standard (by NodeId); heuristic (by name) |
| 3 | `NAMEPLATE_INTERFACE` | It, or its ObjectType, has **HasInterface** to IVendorNameplateType, ITagNameplateType or a subtype (e.g. Machinery's nameplate interfaces). | Standard |
| 4 | `IDENTIFICATION` | It has a child named **Identification** (a FunctionalGroup, a folder or a HasAddIn AddIn) that holds Properties. | Standard name (DI, Machinery) |
| 5 | `NAMEPLATE_PROPERTIES` | It has Properties whose BrowseNames are nameplate names from IVendorNameplateType / ITagNameplateType (Manufacturer, Model, SerialNumber, ProductInstanceUri, AssetId, …). | Heuristic on standard names |
| 6 | `VENDOR_TYPE` | Its TypeDefinition comes from a namespace other than 0, is not a folder, event or state-machine type, and is not a known container (e.g. MachineComponentsType); and it owns Properties or DataVariables itself, or has devices among its parts (HasComponent, HasOrderedComponent, HasAddIn: an assembly, whose parts then list it as their parent; repeated for assemblies of assemblies). | Heuristic |
| 7 | `REPEATED_LAYOUT` | For servers that are only folders: it holds the **same variables as a sibling**, at the same paths below it, at least 2 (a gateway's `Channel1/Meter1` and `Channel1/Meter2` with the same tags). Folders count. Only where no rule above found a device at it, above it or below it; groups (ParameterSet, DeviceSet), excluded Objects and what lies below a Variable never qualify. Layouts are compared along each node's first path. | Heuristic, fallback |
| 8 | `STRUCTURE` | Only for variables that no device above claims: the **nearest Object above the variable that is not a folder or container** (the rule this client uses today). DI's standard Objects (DeviceSet, DeviceFeatures, NetworkSet, DeviceTopology, by NodeId) are groups too, so `DeviceTopology` with its property `OnlineAccess` is no device. | Fallback |

**Rule 0, configured devices.** For a server whose model says nothing about devices (for example a
gateway that shows every device as a plain folder of tags), the devices can be named per server:

```yaml
opcua:
  devices:
    # Browse-path globs, the same syntax as exclude-paths: * = one segment, ** = any depth.
    paths: ["Objects/Channel1/*"]            # every child of Channel1 is a device, folder or not
    # TypeDefinitions, with their subtypes: a type name or a NodeId with namespace URI.
    types: ["PumpType", "nsu=http://example.com/plant/;i=1001"]
```

A configured device keeps everything below it: its sub-folders are passed through as groups
(step 3), so its variables are listed with their path, e.g. `Status/Running`. Both lists are
empty by default, and then rule 0 does nothing.

```mermaid
flowchart TD
  A[Object reached while browsing] --> B{Infrastructure type?<br/>ServerType, AliasNameCategoryType,<br/>BaseEventType, StateMachineType}
  B -- yes --> X[Skip it and its subtree]
  B -- no --> K{Configured device path<br/>or type for this server?}
  K -- yes --> D0[Device: CONFIGURED]
  K -- no --> C{Subtype of<br/>DI ComponentType?}
  C -- yes --> D1[Device: DI_TYPE]
  C -- no --> M{Direct child of DeviceSet<br/>or Machines?}
  M -- yes --> D2[Device: ENTRY_POINT]
  M -- no --> N{HasInterface to a nameplate<br/>interface, on it or its type?}
  N -- yes --> D3[Device: NAMEPLATE_INTERFACE]
  N -- no --> I{Identification child<br/>holding Properties?}
  I -- yes --> D4[Device: IDENTIFICATION]
  I -- no --> P{Properties with<br/>nameplate names?}
  P -- yes --> D5[Device: NAMEPLATE_PROPERTIES]
  P -- no --> V{Vendor type that owns<br/>Properties or DataVariables,<br/>or has devices as parts?}
  V -- yes --> D6[Device: VENDOR_TYPE]
  V -- no --> R{No device at, above or below it,<br/>and a sibling with the same<br/>variables at the same paths?}
  R -- yes --> D7[Device: REPEATED_LAYOUT]
  R -- no --> G{Folder or container?<br/>FolderType, FunctionalGroup,<br/>ParameterSet, MethodSet, SignalSet}
  G -- yes --> T[Pass through: groups for its parent]
  G -- no --> S[Part of the device above it,<br/>or STRUCTURE device if there is none]
```

### Step 3: the device boundary

From each device, walk its hierarchical children:

* **Pass through** folders (FolderType and its subtypes, so DI's FunctionalGroups too) and the
  containers **ParameterSet**, **MethodSet** and **SignalSet**. Variables below them are listed
  with their path below the device, e.g. `ParameterSet/Power` or `Motor/RPM` (Prosys' `Motor` is a
  folder).
* **Stop at sub-devices:** a child Object that matches rules 0–7 itself is a device of its own,
  shown under its parent (DI: "only the root instance shall be referenced from the DeviceSet").
* **Absorb unmarked parts:** any other child Object (a DI BlockType, a plain `Parameter` object
  that is no container) is a part of the device, and its variables are listed the same way, e.g.
  `Parameter/Power`. Today such an object becomes a device of its own.
* **Do not descend below variables** (section 3.1).

### Step 4: the role of each member

| Role | Test | Example |
|---|---|---|
| `PROPERTY` | Reached with HasProperty, or TypeDefinition PropertyType. Flag it as **identification** when it is a nameplate Property or sits in the Identification group. | Manufacturer, SerialNumber, AssetId |
| `VALUE` | A DataVariable (HasComponent, BaseDataVariableType or a subtype). Note **parameter** when it is in ParameterSet, **signal** when in SignalSet. | Power, CHWSupplyTemp, Pressure |
| `METHOD` | A Method in MethodSet or on the device. | Reset, FactoryReset |

### Step 5: duplicates and cycles

The same node is often reachable several ways: DeviceSet and an Identification group that
Organizes the nameplate, a device under DeviceSet and in a topology, Favorites folders. Key every
node by its NodeId with namespace URI, keep a visited set, and count each node once, with the
role from the reference that defines it (HasProperty or HasComponent), not from Organizes.

---

## 5. Applied to the servers in this project

Checked on the live servers on 2026-12-10.

**Prosys Simulation Server.** Its NamespaceArray has no DI and no Machinery namespace, so the
standard rules 1 and 3 and the standard entry points do not apply. Its `DeviceSet` is a
BaseObjectType in the Prosys namespace (`3:DeviceSet`), not DI's: a half-done DI layout, so it is
used as the entry point by name (step 0).

| Object | Type | Expected `detectedBy` | Why |
|---|---|---|---|
| `DeviceSet/Chiller-1`, `AirCompressor-1`, `MainMeter` | BaseObjectType | `ENTRY_POINT` (by name) | Direct children of Prosys' `DeviceSet`. Rules 4 and 5 would also match: each has an `Identification` FolderType child (HasComponent) holding the nameplate Properties. Values in `ParameterSet` |
| `DeviceSet/Water Pump` | BaseObjectType | `ENTRY_POINT` (by name) | Direct child of `DeviceSet`. Rule 5 would also match (Property `AssetId`, an ITagNameplateType name). `ParameterSet/Power` (AnalogItemType) is its value |
| `MyObjects/MyDevice` | `MyDeviceType` (Prosys SampleAddressSpace namespace) | `VENDOR_TYPE` | A vendor-defined type that owns variables |
| `TestFolder/Pump1` | BaseObjectType | `STRUCTURE` | No markers; owns `Pressure` and, through the `Motor` folder, `RPM`. With `paths: ["Objects/TestFolder/Pump1"]` it would be `CONFIGURED` |
| `Server`, `Aliases`, alarms, `LimitState` | ServerType, AliasNameCategoryType, event and state-machine types | skipped | Step 1 |

**Demo server (`demo-server`).** It has no companion-specification namespaces and models
everything as BaseObjectType, so `AHU1`, `Zone3` and `TT-101` are `STRUCTURE` devices, as today.

---

## 6. Limits

No method can find the devices exactly on every server. OPC UA lets each server model its data
however it likes, and a device can only be found if the server's structure or types say "this is
a device" somewhere. This section says how far each part can be trusted, what it cannot find, and
what has not been verified yet.

### 6.1 How reliable each part is

| Part | Reliability | What goes wrong |
|---|---|---|
| **Property or variable** (section 3.1) | Very reliable: the core specification requires it ("shall") | A server that breaks the rule, e.g. links a variable only with Organizes. Its TypeDefinition then decides: `PropertyType` means property, anything else a value. |
| **Skipping infrastructure** (step 1) | Very reliable: every Object and Variable "shall" have a type | A server that does not publish its type hierarchy. Subtypes are then recognised by type name only (`...EventType`, `...StateMachineType`), as the client already does while the hierarchy is being read. |
| **Rule 1** (DI type), **rule 2** by NodeId (standard entry points) | Reliable, but only on servers that implement DI or Machinery | DI implemented halfway: devices below the DI `DeviceSet` but typed `BaseObjectType` are still found by rule 2. |
| **Rule 3** (nameplate interface), **rule 4** (Identification) | Reliable when present | Many servers have neither, and then these rules say nothing. |
| **Rule 2 by name**, **rules 5 and 6** | Educated guesses | False positive: an Object with a `Model` Property that is no device; a vendor type for a whole production line, which then counts as one device. False negative: a device without nameplate and without a type of its own. |
| **Rule 7** (repeated layout) | A guess | False positive: two alike folders that are no devices, e.g. test data sorted into `Static` and `Dynamic` (the VDMS list still tells test data apart by its names, section 8). False negative: a single device, or alike devices whose tags differ. |
| **Rule 8** (structure) | A guess, as today | See 6.2. |
| **Rule 0** (configured) | Exactly what is configured | Has to be kept up to date per server; a wrong path or type finds nothing. |

### 6.2 What it cannot find

| Situation | Example | Result | What helps |
|---|---|---|---|
| **Devices modelled as plain folders** | A gateway server that shows each device as a folder of tags: `Channel1/Device1/Tag1` | Found by rule 7 when two or more devices of one folder have the same tags. A device with a layout of its own is not found: its tags count as "outside devices" (VDMS still lists their folder). This happened to Prosys' `Pump1` while it was a folder. | Rule 0: `paths: ["Objects/Channel1/*"]` |
| **Devices that exist only in names** | Tags sorted by measurement: `Temperatures/Pump1_Temp`, `Pressures/Pump1_Press` | Nothing in the structure groups Pump1's values. | Not covered. A later extension could group variables by a name pattern (e.g. the part before `_`). |
| **Flat servers** | All variables in one folder | No devices. | Not covered (as above). |
| **Devices deeper than `max-depth`** | More than 15 levels below the browse roots | Not reached by discovery. | Raise `opcua.discovery.max-depth`, or add a browse root. |
| **Devices reached only through non-hierarchical references** | A custom non-hierarchical reference from a plant model | Not reached: discovery follows hierarchical references only. | Add the device's parent as a browse root. |
| **Nodes hidden from the client's user** | Access rights, browse restrictions | Not seen. | Connect with a user that may browse them. |
| **Nodes on another server** | References to a remote server | Skipped (counted as `skippedNodes`). | None. |

### 6.3 Not verified yet

* Neither real server in this project (Prosys, the demo server in its default form) implements DI
  or Machinery. Rules 1, 2 (by NodeId) and 3 are tested against the demo server's optional
  DI-shaped devices (`demo.di-devices: true`, `DeviceDetectionIT`), which follow the
  specification's NodeIds, but not against a real DI or Machinery server.
* The cost of the extra HasInterface browse on very large servers has not been measured.

### 6.4 Safety nets

* Every device shows the rule that found it (`detectedBy`), so a wrong result is visible on the
  Devices page and in the API.
* Rules can be switched off per server (`opcua.devices.rules`), and
  `opcua.devices.detection: structure` switches back to the structure rule alone.
* Rule 0 names the devices by hand where the server's model says nothing.
* `opcua.discovery.exclude-paths` and `opcua.devices.exclude-paths` remove what does not belong.

---

## 7. Implementation in this client

Implemented on 2026-12-10. The runtime behaviour is described in
[HOW-IT-WORKS.md, section 6](HOW-IT-WORKS.md#6-device-detection-and-device-data); this section maps
the algorithm onto the code and lists where the implementation differs from the first plan.

### Settings

| Setting | Default | Purpose |
|---|---|---|
| `opcua.devices.detection` | `standard` | `standard`: rules 0–8. `structure`: only rule 8, as before. |
| `opcua.devices.rules` | all nine | The rules that may fire. The order is fixed (section 4). |
| `opcua.devices.paths` | `[]` | Rule 0: browse-path globs of devices, folders allowed. |
| `opcua.devices.types` | `[]` | Rule 0: ObjectTypes (NodeId or BrowseName) whose instances, subtypes included, are devices. |
| `opcua.devices.exclude-paths` | `Objects/ServerControl` | Never devices, with everything below them (unchanged). Device detection only: discovery still records them and monitors their variables; `opcua.discovery.exclude-paths` skips them there too. |
| `opcua.discovery.exclude-types` | ServerType, AliasNameCategoryType, BaseEventType, StateMachineType | Step 1: skipped by discovery with their subtree, subtypes included. `[]` turns it off. |

### Where each part is

| Part of the algorithm | Code |
|---|---|
| Step 1, infrastructure by type | `AddressSpaceCrawler.follow` with `discovery/TypeRefs.java`; subtypes through the ObjectTypeTree, which a crawl waits up to 15 s for (with the other type trees) and otherwise runs without. The Server, Types and Views NodeId check stays. |
| HasInterface markers | `AddressSpaceCrawler.readInterfaces`, `AddressSpaceBrowser.interfacesOf`; stored as `interfaces` on `model/NodeSummary.java`. Only for Objects that own a variable, and for their types and supertypes outside namespace 0, each type once. |
| Step 0, entry points | `DeviceClassifier.isEntryPoint`: DI `DeviceSet` and Machinery `Machines` by NodeId with namespace URI, or an Object named so directly below Objects. |
| Step 2, rules 0–6 | `device/DeviceClassifier.java` (`detect`), with type checks from `DeviceService.kinds`. |
| Steps 3 and 5, boundary and duplicates | `device/DeviceIndex.java` (`build` with a classifier): a breadth-first walk upwards over all parents, keyed by NodeId. |
| Rule 7, repeated layout | `DeviceIndex.repeatedLayouts`, run by the standard build after the classifier's rules: a layout number per Object (the names of the variables below it, along first paths), compared among siblings. |
| Rule 8, structure | `DeviceIndex.build` without a classifier (mode `structure`), and the fallback of the standard build. |
| Step 4, roles | `DeviceIndex.kind` and `member`: PROPERTY (with `identification`), VALUE, METHOD. |
| API and page | `DeviceService` (`detectedBy`, `detectedReason`, `parentDevice`, `methods`), `devices.html` ("found by" tag, "part of", nameplate marks, Methods list). |
| Tests | `DeviceClassifierTest` (every rule, sub-devices, rules switched off, the demo layout giving the same result as the structure rule, a gateway's alike folders, a repeated layout never overriding another rule), `VdmsDevicesTest` (no repeated layout on the sample server), `TypeRefsTest`, `DeviceSettingsBindingTest`, `DeviceDetectionIT` (the demo server with `demo.di-devices: true`: DI_TYPE, ENTRY_POINT, NAMEPLATE_INTERFACE and STRUCTURE end to end). |

### Where it differs from the first plan

* **Entry points are not extra browse roots.** DI and Machinery place `DeviceSet` and `Machines`
  below Objects, so discovery already reaches them; they are recognised by their NodeId with
  namespace URI, which is the same on every server.
* **The rule order is fixed.** `opcua.devices.rules` switches rules on and off; a different order
  would only change which label a device gets, not whether it is found.
* **`Identification` is a sub-group** like ParameterSet. Machinery's Identification AddIn
  implements the nameplate interfaces itself; as a group it is never a device, and its
  properties belong to the machine.
* **Rule 6 leaves out DI and Machinery types.** Their other types (FunctionalGroupType,
  MachineComponentsType, AddIn types) are not devices, and their device types are covered by
  rules 1–3.
* **Rule 6 also finds assemblies.** A vendor-typed Object that owns no variable itself but has
  devices among its parts (HasComponent and subtypes) is their parent device, e.g. the OPC
  Foundation sample server's `Boiler #1` above its controllers and transmitters. Only parts
  reached by such a reference count, so an Object that merely organizes devices is not one; and
  only the reference discovery met first is known, so a device that is a part of two Objects
  counts for the first only.
* **Only devices found by a rule absorb plain parts.** A STRUCTURE device takes only variables
  with no device above them, so the result does not depend on the order of discovery.
* **Methods** are listed only in standard mode, and a method alone never makes a device.
* **`exclude-types` keeps the NodeId checks.** The Server object, Types and Views are skipped
  whatever the setting, so `[]` gives exactly the discovery the client had before.

### Risks and how they are handled

| Risk | Handling |
|---|---|
| A server leaves out HasSubtype on the supertype (only the inverse is required, Part 3 §5.5.2) | Milo's type tree is built from the supertypes down, so such a type is missing from it; while it is missing, rules fall back to exact NodeIds and type names |
| The extra HasInterface browse costs time on large servers | Only for Objects that own variables; each type once per run; skipped when `NAMEPLATE_INTERFACE` is off or detection is `structure` |
| A device reachable from DeviceSet and from a topology or Favorites | Counted once by NodeId (step 5) |
| Modular devices | Sub-devices listed with `parentDevice`; a root with only sub-devices is listed too |
| A heuristic rule (2 by name, 5, 6 or 7) misfires on a particular server | Switch it off in `opcua.devices.rules`; `exclude-paths` stays available; `detectedBy` shows which rule fired |
| The server's model says nothing about devices | Rule 0 (`opcua.devices.paths`, `opcua.devices.types`) |
| The new rules give a worse result on a server | `opcua.devices.detection: structure` |

Section 6 lists the cases no rule covers.

---

## 8. Which folders hold device values

VDMS onboards **devices** with all their parts, and lists the folders of values that belong to no
device on their own (`vdms/VdmsDevices.java`). Where a device goes in that list depends on its
**folders**: Objects with Variables directly under them. On many servers most of them have nothing to
do with a device. On the OPC Foundation sample server 14 of 28 hold test data or
memory buffers. Sections 4 to 7 do not tell them apart: rule 6 takes any vendor type that owns
variables, so `Data/Static/Scalar` (ScalarValueObjectType) is a "device" there.

`device/FolderClassifier.java` therefore sorts the folders, for the list in VDMS only. The first rule
that matches wins:

| # | `rule` | Test | `category` |
|---|---|---|---|
| 1 | `EXCLUDED` | It is, or is inside, an event, condition, state machine or `opcua.devices.exclude-paths` | `SYSTEM` |
| 2 | `NAMEPLATE_ONLY` | Every variable is a nameplate Property, e.g. an `Identification` folder | `METADATA` |
| 3 | `DEVICE_MARKER` | Its device, or one above it, was found by one of the rules 0 to 5 (a vendor type, a repeated layout or the structure rule marks nothing) | `DEVICE` |
| 4 | `DATA_TYPE_NAMES` | At least 3 data variables, **all** named as an OPC UA data type, `Value` behind it or not: `Int32`, `DoubleValue` | `SYSTEM` |
| 4 | `ADDRESS_NAMES` | At least 3 data variables, **all** named as a memory address: 6 or more hexadecimal digits with a 0 to 9 among them | `SYSTEM` |
| 5 | `TYPED_ASSEMBLY` | Its device has a vendor type and is a part (HasComponent) of a larger vendor-typed device, or has such parts | `DEVICE` |
| 6 | `NONE` | Anything else, a vendor type on its own included | `UNKNOWN` |

* The **device of a folder** is the Object itself when it is one, else the devices its variables
  belong to (a folder inside a device); all of them must pass.
* **Parts** may sit below folders and plain Objects that are components themselves: the sample
  server's `PipeX001` is a folder type between `Boiler #1` and `FTX001`. A part that is only
  organized does not count.
* **Rule 4 looks at data variables only.** Test and memory objects carry Properties of their own
  (`SimulationActive`, `StartAddress`). Units and ranges decide nothing: the sample server's test
  data has both.
* **No folder name decides anything**, and `UNKNOWN` is shown, not hidden: the demo server's `AHU1`
  and a lone `MyDevice` are real devices with no marker.
* Every result has a `reason`, and `evidence` with what else is known.

**A device's group** in the VDMS list is `DEVICE` when one of its folders is, else `UNKNOWN` when one
is, else `SYSTEM` or `METADATA`. The reason is the one of the folder that decided, e.g. `FCX001: Part
of Boiler #1 (BoilerType)`. A folder of values outside devices keeps its own result.

**It only sorts a list.** What is monitored, forwarded and written never depends on it, so a new result
cannot stop a variable that is onboarded. A user can overrule it per device (or folder) in VDMS ("Show
as device", "Hide"); VDMS stores that.

Limits:

* A gateway that names real tags by register (`400001`, `400002`, …) matches `ADDRESS_NAMES`. Use
  "Show as device", or for many folders `opcua.devices.paths`: rule 3 comes first.
* Until the ObjectTypeTree is read (the first minute or two on a slow server), alarms and state
  machines are still in the inventory. They are `EXCLUDED` by their type names, and gone after the
  next discovery run.

Tests: `FolderClassifierTest`, each rule and the sample server's whole inventory
(`sample-server-nodes.json`, taken on 2026-12-17) with the exact result of every folder;
`VdmsDevicesTest`, the same inventory as VDMS lists it: `Boiler #1` and `Boiler #2` the only `DEVICE`
entries, each with its seven parts, test data and memory `SYSTEM`.

---

## 9. Sources

All read on [reference.opcfoundation.org](https://reference.opcfoundation.org/) (v1.05 core
specifications) and the OPC Foundation's GitHub repository.

| Specification | Pages | Used for |
|---|---|---|
| OPC 10000-3 Address Space Model 1.05.06 | [full text](https://reference.opcfoundation.org/specs/OPC-10000-3/full) | Property vs DataVariable, type definitions, Organizes vs HasComponent, Interfaces, AddIns |
| OPC 10000-4 Services 1.05.07 | [full text](https://reference.opcfoundation.org/specs/OPC-10000-4/full) | Browse; Query deprecated |
| OPC 10000-5 Information Model 1.05.06 | [full text](https://reference.opcfoundation.org/specs/OPC-10000-5/full) | BaseObjectType, FolderType, PropertyType, BaseDataVariableType, ServerType |
| OPC 10000-8 Data Access 1.05.07 | [full text](https://reference.opcfoundation.org/specs/OPC-10000-8/full) | DataItem, AnalogItem |
| OPC 10000-17 Alias Names 1.05.07 | [full text](https://reference.opcfoundation.org/specs/OPC-10000-17/full) | Aliases, AliasNameCategoryType |
| OPC 10000-21 Device Onboarding | [full text](https://reference.opcfoundation.org/specs/OPC-10000-21/full) | Scope only: no address-space device model |
| OPC 10000-100 Devices (DI) 1.05.0 | [§4.3](https://reference.opcfoundation.org/DI/v105/docs/4.3), [§4.4](https://reference.opcfoundation.org/DI/v105/docs/4.4), [§4.5.2](https://reference.opcfoundation.org/DI/v105/docs/4.5.2), [§4.6](https://reference.opcfoundation.org/DI/v105/docs/4.6), [§4.7](https://reference.opcfoundation.org/DI/v105/docs/4.7), [§4.9](https://reference.opcfoundation.org/DI/v105/docs/4.9) | DeviceSet, ComponentType, ParameterSet, FunctionalGroups, nameplate interfaces |
| OPC 40001-1 Machinery 1.04.2 | [full text](https://reference.opcfoundation.org/specs/OPC-40001-1/full) | Machines, Identification AddIn, MachineComponents |
| OPC 30081 PA-DIM 1.02.0 | [full text](https://reference.opcfoundation.org/specs/OPC-30081/full) | PADIMType, SignalSet |
| NodeId lists | [DI](https://github.com/OPCFoundation/UA-Nodeset/blob/latest/DI/Opc.Ua.Di.NodeIds.csv), [Machinery](https://github.com/OPCFoundation/UA-Nodeset/blob/latest/Machinery/Opc.Ua.Machinery.NodeIds.csv) | Numeric NodeIds in section 3.6 |

**How much was read verbatim.** The long "full text" pages could only be read in part. Quotes from
Part 3 (§3–§5), Part 5 (Scope, §4.1, §6.2–§7.4), Part 8, Part 17, Part 21 (§1–§8), DI (the clauses
linked above), Machinery (§3–§8) and PA-DIM (§5–§7.1) are verbatim. Machinery §9.2 and Part 4
§5.10 were only available as summaries and are marked *(summary)* where quoted. Not read: DI
§4.5.3–§4.11 and its annexes, Machinery §11–§13, PA-DIM §7.2 onwards, and Part 7 (profiles: which
standard nodes a server must offer).
