# Private MQTT/TLS broker for ESP32 RGB Controller

This runs Mosquitto on a small VPS using TLS on port 8883. It is the remote-control broker for the ESP32 firmware and Android app. Do not expose an anonymous public broker for device control.

## 1. DNS and TLS certificate

Point a domain such as `mqtt.your-domain.example` to the VPS public IP. Open TCP port 8883 in the VPS firewall.

Obtain a publicly trusted certificate for that hostname with Let's Encrypt (Certbot). Copy the certificate chain and private key to:
- `certs/fullchain.pem`
- `certs/privkey.pem`

Ensure the Mosquitto container user (UID 1883 in the official image) can read both files; for example, use owner 1883 and mode 640. Do not make the private key world-readable.

The Android app uses Android's system CA store. The ESP32 must be configured with the issuing CA certificate in `firmware/ESP32_RGB_Controller/MqttConfig.h`.

## 2. Create MQTT users

Copy `config/acl.example` to `config/acl`, then replace the MAC in topic paths with the real ESP32 MAC and set two distinct usernames. Use a colon-free device username such as `esp32_AABBCCDDEEFF`; the MAC in MQTT topics remains colon-separated.

Create the password file using the Mosquitto container:
```sh
mkdir -p config certs data log
cp config/acl.example config/acl
docker run --rm -it --user 0:0 -v "$PWD/config:/mosquitto/config" eclipse-mosquitto:2 \
  mosquitto_passwd -c /mosquitto/config/passwords ESP32_DEVICE_USERNAME
docker run --rm -it --user 0:0 -v "$PWD/config:/mosquitto/config" eclipse-mosquitto:2 \
  mosquitto_passwd /mosquitto/config/passwords ESP32_ANDROID_APP
sudo chown 1883:1883 config/passwords config/acl
sudo chmod 640 config/passwords config/acl
sudo mkdir -p data log
sudo chown -R 1883:1883 data log
```

Use strong, different passwords. Do not commit `config/passwords`, `config/acl`, private keys, or broker secrets.

The ACL grants:
- ESP32 device account: publish registration/status/availability for its own MAC and subscribe only to its own command topic.
- Android app account: subscribe to device status/availability and publish commands.

## 3. Configure ESP32

Edit `firmware/ESP32_RGB_Controller/MqttConfig.h`:
- set `MQTT_ENABLE 1`
- set `MQTT_HOST` to the broker domain (hostname only)
- keep `MQTT_PORT 8883`
- set the ESP32 device username/password
- paste the CA certificate that validates the broker's server certificate into `MQTT_ROOT_CA`

The certificate must be a valid PEM CA chain/trust anchor. Do not use `setInsecure()`.

## 4. Configure Android

Open **Remote setup** in the app and enter:
- broker hostname
- TLS port 8883
- Android app username/password (not the ESP32 device account)
- the ESP32 MAC address shown by local UDP discovery or BLE device status

The app and ESP32 use these topics:
- `esp32/<MAC>/command` — Android publishes Protocol v2 binary frames; ESP32 subscribes
- `esp32/<MAC>/status` — ESP32 publishes CAPS, STATUS, UPDATE, and Wi-Fi status frames
- `esp32/<MAC>/availability` — retained `online` / Last Will `offline`
- `esp32/register` — ESP32 registration beacon

## 5. Start the broker

```sh
docker compose up -d
docker compose logs -f mqtt
```

Verify only TCP 8883 is publicly exposed. Keep SSH restricted. Back up the password file, ACL, and certificate renewal configuration securely.

## Notes

- This broker is independent of the Android phone hotspot. The ESP32 first joins the phone hotspot over Wi-Fi, then opens the outbound TLS connection to the VPS.
- UDP discovery and token-authenticated local commands remain on the hotspot; MQTT/TLS carries remote commands when the phone is elsewhere.
- The broker is not enabled in firmware until `MQTT_ENABLE` and the device credentials/CA are configured.
