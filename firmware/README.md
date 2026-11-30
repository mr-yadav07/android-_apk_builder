# ESP32 RGB Controller firmware

## Integrated firmware

The branch now contains a complete integrated sketch:

`ESP32_RGB_Controller/ESP32_RGB_Controller.ino`

It targets the classic ESP32 Dev Module and uses:
- NimBLE-Arduino 2.x
- Adafruit NeoPixel
- PubSubClient
- ESP32 Arduino Wi-Fi / Preferences APIs

The candidate map preserves the supplied wiring:
- RGB Strip: ID 1, GPIO18, 64 LEDs
- Relay: ID 2, GPIO2, active-HIGH by default
- RGB 3: ID 3, GPIO5, 64 LEDs

GPIO2 and GPIO5 are ESP32 strapping pins. The firmware keeps them to preserve the existing wiring. External circuits must not force unsafe levels during reset/boot. The relay output is initialized to its inactive level before switching the GPIO to OUTPUT. Change `RELAY_ACTIVE_LEVEL` to `LOW` at the top of the sketch for an active-LOW relay module. Use a relay driver/module with transistor or opto-isolation and flyback protection; never drive a relay coil directly from an ESP32 GPIO. Power the WS2812 strips from a suitable external 5V supply with common ground; do not power 64 LEDs from the ESP32 board regulator. For reliable 5V data signaling, use a 74AHCT125/74HCT level shifter, a 330Ω series resistor at DIN, and a bulk capacitor across the strip's 5V/GND input.

## Wi-Fi provisioning and local discovery

- The app sends SSID/password over an encrypted, bonded BLE GATT write.
- ESP32 stores credentials in Preferences/NVS; the password is never returned in status frames or UDP beacons.
- Wi-Fi connects in station mode to the same phone hotspot used by the Android phone.
- Reconnection is non-blocking and uses bounded backoff.
- ESP32 broadcasts `ESP32RGB/2|MAC|IP|4210` to UDP port 4210 every two seconds.
- Android listens on UDP port 4210 and displays discovered ESP32 IP/MAC alongside BLE Wi-Fi status.
- Local UDP control uses the same Protocol v2 frames, prefixed by a per-boot 128-bit random token (32 uppercase hex bytes) and a 64-bit little-endian sequence number. The ESP32 rejects non-increasing sequence numbers. The token is delivered only in WIFI_STATUS over the encrypted BLE connection or MQTT/TLS; it is never placed in discovery beacons and rotates after reboot.
- The app routes commands over BLE first, then authenticated local UDP when the ESP32 is discovered on the same hotspot, then MQTT/TLS for remote control.
- UDP payloads are not encrypted. The sequence number blocks captured-packet replay, but a LAN attacker who captures the token can forge new commands until the ESP32 reboots and rotates it. Use UDP only on a trusted WPA2 hotspot. Use MQTT/TLS or BLE on untrusted networks.

BLE Wi-Fi extension:
- `0x30 WIFI_CONFIG`: `ssidLen:u8, passwordLen:u8, SSID bytes, password bytes`
- `0x31 WIFI_STATUS`: `state:u8, ssidLen:u8, SSID bytes, ipLen:u8, IP bytes, tokenLen:u8, 32-byte token, macLen:u8, Wi-Fi MAC bytes`
- `0x32 WIFI_CLEAR`: empty payload

Wi-Fi credential handling is deferred from the NimBLE callback to the main loop. The command characteristic requires bonded, encrypted writes using LE Secure Connections (Just Works pairing; encrypted but without MITM authentication).

## MQTT/TLS remote relay

The integrated sketch includes `Esp32MqttRelay.h` and `MqttConfig.h`. The Android app includes an MQTT/TLS client and a remote-control mode, so it can send Protocol v2 commands when BLE is disconnected. Remote MQTT on the ESP32 is deliberately disabled by default:

1. Set `MQTT_ENABLE` to `1`.
2. Set a private MQTT broker hostname and TLS port (normally 8883).
3. Set broker username/password and paste the broker's CA certificate into `MQTT_ROOT_CA`.
4. Configure broker ACLs so this device can publish `esp32/register`, publish `esp32/<MAC>/status` and `esp32/<MAC>/availability`, and subscribe only to `esp32/<MAC>/command`.
5. Enter the same broker hostname and TLS port plus the Android app account username/password and device MAC in the Android app's **Configure remote MQTT** dialog. The Android app account is separate from the ESP32 device account.

No `setInsecure()` TLS bypass is used. The Android client validates the broker certificate using the Android system trust store; the ESP32 validates it using the CA certificate in `MqttConfig.h`. Commands are binary Protocol v2 frames, so BLE and MQTT use the same command parser. Status/feedback frames and retained online/offline presence are published to the device's status and availability topics. Do not deploy on a public anonymous broker for production devices. A private Mosquitto VPS deployment template is in `server/mqtt/`; use separate device and Android app accounts from its ACL example.

## Build

The GitHub Actions workflow `.github/workflows/build-products.yml` compiles:
- Android debug APK (JDK 17, Gradle 8.2)
- ESP32 Dev Module firmware using Arduino CLI

Manual firmware build:
```sh
arduino-cli core install esp32:esp32
arduino-cli lib install NimBLE-Arduino
arduino-cli lib install Adafruit NeoPixel
arduino-cli lib install PubSubClient
arduino-cli compile --fqbn esp32:esp32:esp32 firmware/ESP32_RGB_Controller
```

NVS does not encrypt stored Wi-Fi credentials by default. Enable ESP32 flash encryption and secure boot for production manufacturing. The source is not yet verified on a physical ESP32/relay/LED strip. The GitHub CI compile result is the next software validation gate.
