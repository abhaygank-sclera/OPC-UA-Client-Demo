# Sample DI devices for the Prosys OPC UA Simulation Server

`ProsysDiGen.java` adds a device structure modelled on OPC UA for Devices (DI, OPC 10000-100) to a
Prosys Simulation Server project. It does this by editing the project files directly, so nothing
has to be entered by hand and no NodeSet import (a Professional feature) is needed.

```
Objects
└── DeviceSet
    ├── Chiller-1          nameplate properties, DeviceHealth, ParameterSet (13 values), Identification
    ├── AirCompressor-1    nameplate properties, DeviceHealth, ParameterSet (12 values), Identification
    └── MainMeter          nameplate properties, DeviceHealth, ParameterSet (18 values), Identification
```

**Nodes and types**
- NodeIds are readable strings in Prosys's `SimulationNodes` namespace, such as
  `s=Chiller-1/ParameterSet/CHWSupplyTemp`.
- Measured values are `AnalogItemType` with `EURange` and UNECE `EngineeringUnits`.
- `State` and `LoadState` are `MultiStateDiscreteType` with `EnumStrings`. `AlarmActive` is
  `TwoStateDiscreteType`.

**Writable values**
- Setpoints, `HoursToService`, `State`, `AlarmActive` and `DeviceHealth` are Prosys *Constant*
  values that clients can write.
- `DeviceHealth` uses Int32 0–4 for `DeviceHealthEnumeration`.

**Identification**
- It is a folder that *Organizes* the nameplate properties; it holds no copies of them.
- MethodSet is left out because Prosys's free edition cannot create methods.

## How Prosys computes the signals

Every Prosys signal is computed from the clock, not from the time the server started.

- **Waveforms:** Period and Time Offset are in seconds, and the phase follows the time of day.
- **Random:** every Random node gets the same fraction of its range on each tick. Only one value
  per device is Random. The phase voltages use sinusoids with different periods, so they never
  read the same value.
- **Counter:** the value is `Min + (ticks × Increment) mod (Max − Min)`, where ticks are
  simulation intervals since 1970. The tool therefore sets Max so that the counters
  (RunHours, LoadedHours, energy) read about their start values on the day it runs and then climb.
  If you change the simulation interval later, the counters jump.

## Running it

Prosys must be closed. While it runs, it autosaves over its files.

**Where Prosys keeps the project**
- While it runs, it keeps a working copy (`simconf/` in the data folder) and
  `project.uasim.autosave` next to the project.
- On **File > Exit** it saves the project and removes both. Only the project file is left.
- At start it extracts `project.uasim.autosave` if that exists and differs from the project.
  Otherwise it extracts the project.
- The project file is the one named in `projectArchiveFile` in
  `%USERPROFILE%/.prosysopc/prosys-opc-ua-simulation-server/applicationSettings.xml`.

```bash
# 1. Close Prosys (File > Exit) and back up the project file.
# 2. Add the devices (exit code 3 and no change if DeviceSet is already there):
java tools/prosys/ProsysDiGen.java zip "%USERPROFILE%/project.uasim" "%USERPROFILE%/project.uasim"
# 3. Start Prosys. DeviceSet appears under Objects.
java tools/prosys/ProsysDiGen.java check "%USERPROFILE%/project.uasim"
```

If Prosys was not closed cleanly (crash, killed), `project.uasim.autosave` and `simconf/` may
still be there. Back them up and update them too, the autosave first:

```bash
java tools/prosys/ProsysDiGen.java zip "%USERPROFILE%/project.uasim.autosave" "%USERPROFILE%/project.uasim.autosave"
java tools/prosys/ProsysDiGen.java dir "%USERPROFILE%/.prosysopc/prosys-opc-ua-simulation-server/simconf"
```

**What the tool does**
- It only appends nodes; every existing node stays as it was.
- It parses the result and checks that every NodeId is unique and that every reference and
  simulation points to an existing node. It writes nothing if a check fails.
- It needs Java 17 or newer: `java File.java` runs the source directly.

**Trying it on a copy first**
- `--port N` also changes the OPC UA port in `serverSettings.xml`.
- Start a second Prosys on the copy with the bundled Java, bypassing the one-instance launcher:
  ```
  jre\bin\java -cp "lib\*;.install4j\i4jruntime.jar" com.prosysopc.ua.app.Main --data-dir <copy>
  ```

**Removing it:** restore the backup, or delete `DeviceSet` in Prosys's Objects view.
