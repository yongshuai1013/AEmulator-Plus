# Emulated Bluetooth and the Bluetooth manager

Added 2026-12-05. VM settings › **Emulated Bluetooth (manager)** (full restart needed). It replaces *Host Bluetooth*: the guest gets
an adapter that exists only in the emulator, and the ⋮ menu gets **Bluetooth manager** while the VM runs.

The guest side is unchanged: the same `/dev/aemu_bluetooth` protocol (`BluetoothProtocol.kt`) and the same guest service. Only the
host side behind `BtBackend` is new, so what the guest can do is what the existing bridge client can do.

## Manager

- **Devices**: fake devices from templates (heart rate, battery, device info, UART over GATT, serial echo, headset, blank). Each reports
  whatever you set: name, address, class of device, type (classic / LE / dual), signal and jitter, raw advertisement (or built from
  manufacturer data, TX power and service UUIDs), GATT services/characteristics/values, serial (RFCOMM) services, paired state,
  needs-pairing, connect delay, "connections fail", max MTU. Characteristics can notify a fixed value, a counter or random bytes on an
  interval, and answer writes by rules (`match hex = reply hex`). Serial ports echo, answer by rules, stream data, or stay silent.
  In range / paired / shared switches act live; "Disconnect" and "send now" act on open connections.
- **VMs**: machines running at the same time find each other in a scan. A VM's guest is reachable on serial services it listens
  on; fake devices marked *Shared with VMs* are reachable over serial **and GATT**. Pairing between VMs succeeds at once and is sent to the other VM, whose guest sees bonding then bonded too;
  the pairing is saved with the VM's Bluetooth settings, so it outlasts a restart; removing it in the guest (protocol op `BOND_REMOVE`,
  capability `CAP_BOND_REMOVE`, offered only by the emulated adapter, never for the phone's real pairings) unpairs the other VM too, or when it
  next joins if it was away, and a bonded VM that joins again (for example a watch whose settings were reset) gets the bond repeated. When several listeners wait on one service
  (Wear's play-services keeps a few server sockets), the newest gets an incoming connection first and a refusal falls through to the older ones.
- **Phone**: lists what the phone sees (paired and nearby). Only ticked devices reach the guest; scans, connects, listens and bond
  events for any other address are filtered out. Needs the Bluetooth permission only once something is ticked.
- **Log**: what the guest did with the fake devices.

Data is stored per VM in `files/btemu/<image id>.json`.

## How VMs talk

Each VM is its own Android process, so `BtEmuMesh` uses abstract local sockets named `aemu.btmesh.<package>.<slot>`. A VM connects to
every lower slot, so each pair has one connection. Peers whose uid is not the app's are dropped before any data is read. Frames reuse the
bridge's framing; see `BtEmuMesh.kt`.

## Limits (be aware)

- The guest's Bluetooth service has **no GATT server or advertising**. A guest app cannot act as a BLE peripheral toward another VM;
  use a shared fake device for that. Serial between guests works both ways.
- Guest client by Android version (a client has to speak the guest framework's own Bluetooth interface, which changes between releases):
  4.4 / 4.4W (API 19-20) use the typed client `aemu-bt.jar`: classic Bluetooth **and BLE (GATT)**. 4.1-4.3 and 5.0-7.1 (API 16-18, 21-25)
  use the generic client `aemu-bt-any.jar` (`app/guest-bt-any`): it reads the guest's own interface classes at run time instead of being
  built against one version, so it covers them all, but it is **classic only**: discovery, pairing, serial client and server. No BLE/GATT there
  (the GATT interface is not bridged) and on 4.1 no serial either (Jelly Bean 4.1 opens RFCOMM through the kernel, not through the service).
  Below 4.1 and on other engines nothing changes. If the generic client cannot start it falls back to the placeholder service.
  It was checked against the real aidl-generated code of nine AOSP releases on a JVM (`app/guest-bt-any/test`), never inside a guest.
- Not raw HCI: audio profiles (A2DP/HFP) are not emulated; a headset template can be listed and paired only.
- Ticking a phone device off does not close connections already open to it.
- Strings are English only; the other languages fall back to it.
