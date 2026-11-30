# ESP32 RGB Controller – Protocol v2 integration

## Android client
The Android client now targets the firmware's Protocol v2 GATT service:
- Service: `a6c60001-6b9f-4d8e-a251-5bd248e8c101`
- Command: `a6c60002-6b9f-4d8e-a251-5bd248e8c101`
- Events: `a6c60003-6b9f-4d8e-a251-5bd248e8c101`

Frames are `EC 53 02 type len16LE payload`. Legacy UI strings are translated into binary SWITCH_SET, RGB_SET, and EFFECT_SET records. CAPS and STATUS notifications are parsed into app state.

## Wi-Fi extension contract (must be enabled in firmware)
This branch reserves:
- `0x30 WIFI_CONFIG`: payload `ssidLen:u8, passwordLen:u8, ssid UTF-8, password UTF-8`
- `0x31 WIFI_STATUS`: payload `state:u8, ssidLen:u8, ssid, ipLen:u8, ip`
- `0x32 WIFI_CLEAR`: empty payload

States: 0 disconnected, 1 connecting, 2 connected, 3 saved/reconnecting. Credentials must never be returned in status frames or serial logs. Persist with Preferences/NVS; reconnect asynchronously with exponential backoff. The Android app already exposes `configureWifi`, `clearWifiCredentials`, and a Wi-Fi status flow to the UI layer.

**Important:** these Wi-Fi opcodes are an extension, not part of the existing firmware command set until the matching firmware handler is integrated. Do not send them to an unmodified firmware build.

## Relay
Relay is SWITCH candidate id 2. The Android method `setRelay(on)` emits the existing SWITCH_SET command. Firmware defaults should remain configurable for active-HIGH/active-LOW relay boards. GPIO2 is retained for wiring compatibility, but is a boot-strapping pin; use a safer output such as GPIO26/27 if rewiring is possible.

## Local and remote networking
Wi-Fi station mode connects to the same phone hotspot as the Android device. Keep BLE available as provisioning/fallback. UDP discovery is for same-LAN control; MQTT over TLS is for remote control. Broker endpoint and device credentials must be configured separately; do not disable TLS certificate validation or hard-code credentials.

## Security and limitations
BLE GATT does not automatically guarantee encryption. Pair/bond the ESP32 and require encrypted writes before provisioning production Wi-Fi credentials. The current app sends credentials only in the explicit provisioning frame and never logs them. Until firmware implements opcodes 0x30–0x32, Wi-Fi provisioning is not yet end-to-end operational.
