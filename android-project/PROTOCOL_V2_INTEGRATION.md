# Android ↔ ESP32 Protocol v2

The Android app and companion ESP32 sketch use the same GATT service:

- Service: `a6c60001-6b9f-4d8e-a251-5bd248e8c101`
- Command: `a6c60002-6b9f-4d8e-a251-5bd248e8c101`
- Events: `a6c60003-6b9f-4d8e-a251-5bd248e8c101`

Frame: `EC 53 02 type payloadLength:u16LE payload`.

Implemented commands include CAPS, SWITCH_SET, RGB_SET, EFFECT_SET, RGB_TRANSITION, UPDATE and STATUS_REQUEST. Wi-Fi provisioning uses extension opcodes 0x30 CONFIG, 0x31 STATUS and 0x32 CLEAR. WIFI_STATUS appends a 32-byte per-device UDP token and the ESP32 Wi-Fi station MAC after the SSID and IP fields. The Wi-Fi MAC may differ from the BLE address; use the Wi-Fi MAC for UDP discovery and MQTT topics.

The Android GATT manager serializes descriptor/characteristic operations and negotiates MTU before sending the larger credential frame. The ESP32 command characteristic requires bonded encrypted writes; Android may show the system Bluetooth pairing prompt on first connection.

## Network paths

- BLE: direct control and provisioning; remains the fallback path.
- UDP: same-hotspot discovery and local control on port 4210. Beacon format: `ESP32RGB/2|MAC|IP|4210`. Commands use `[token:32 ASCII hex][sequence:u64 little-endian][Protocol v2 frame]`. The token is generated on each boot and delivered through encrypted BLE status or MQTT/TLS; the device accepts only strictly increasing sequence values. UDP is not encrypted, so a LAN attacker who captures the token can forge commands until reboot. Use only on a trusted WPA2 hotspot.
- MQTT/TLS: optional remote path. Firmware topic names are `esp32/<MAC>/command` and `esp32/<MAC>/status`. It remains disabled until a private broker hostname, account, and trusted CA certificate are set in `firmware/ESP32_RGB_Controller/MqttConfig.h`.

See [firmware/README.md](../firmware/README.md) for wiring, firmware build and MQTT configuration.