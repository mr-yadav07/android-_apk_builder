# ESP32 RGB Controller firmware

Target: ESP32 Arduino core 2.x/3.x, NimBLE-Arduino 2.x, Adafruit NeoPixel.

## Existing controller firmware
Keep the existing BLE Protocol v2 implementation and RGB/effect engine. The Android client in this branch now uses the v2 GATT UUIDs and binary records.

## Add Wi-Fi manager
Copy `Esp32NetworkManager.h` into the existing firmware folder and add one global instance:

```cpp
#include "Esp32NetworkManager.h"
Esp32NetworkManager network;
```

In `setup()`, after serial initialization:
```cpp
network.begin();
```

In `loop()`, call `network.tick()` frequently (do not add delay loops):
```cpp
network.tick();
if (network.takeStatusChanged()) {
  uint8_t payload[64];
  size_t n = network.statusPayload(payload, sizeof(payload));
  if (n) sendFrame(0x31, payload, n); // use your existing BLE frame sender
}
```

In the existing BLE command parser, dispatch extension frames:
```cpp
if (type == 0x30 || type == 0x32) {
  network.handleBleExtension(type, payload, payloadLength);
  return;
}
```
Use the existing frame sender for WIFI_STATUS type 0x31. Do not create a second BLE service or change the existing v2 frame header.

## Relay output
The existing candidate is SWITCH_KIND id 2 (GPIO2). Active-HIGH remains the default to match the current firmware. For active-LOW relay boards, define the inactive/active levels explicitly and initialize the output to the inactive level before enabling the pin. GPIO2 is a strapping pin; retaining it preserves existing wiring, but GPIO26/27 are safer if the board can be rewired.

## Current network behavior
- Credentials persist in Preferences/NVS; passwords are never included in status payloads or discovery beacons.
- ESP32 joins the phone hotspot in station mode and reconnects without reboot using bounded backoff.
- UDP discovery beacon broadcasts `ESP32RGB/2|MAC|IP|4211` to port 4210 every two seconds.
- Incoming UDP packets are currently discarded. This is deliberate: command authentication and the exact Android UDP command protocol must be implemented before LAN control is enabled.
- MQTT/TLS is not enabled yet. It needs the deployment broker hostname, port, device identity/credentials, and CA trust anchor. The firmware does not weaken TLS verification or embed made-up broker settings.

## Wi-Fi BLE extension
The Android app sends the documented extension frames 0x30/0x32 and parses 0x31. These are not in the original firmware. The parser integration above is required before the Wi-Fi screen can work end-to-end. Pair/bond BLE and require encrypted writes before provisioning real hotspot credentials.

## Build
Open `android-project` in Android Studio or run `gradle assembleDebug` with JDK 17 and Gradle 8.2. The GitHub Actions workflow builds the debug APK and uploads it as an artifact.
