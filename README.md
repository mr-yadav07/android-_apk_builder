<div align="center">
<img width="1200" height="475" alt="GHBanner" src="https://ai.google.dev/static/site-assets/images/share-ais-513315318.png" />
</div>

# ESP32 RGB Controller

The Android controller and companion ESP32 firmware are in this repository alongside the original AI Studio web project.

## Android app
- Open `android-project` in Android Studio.
- Requires JDK 17 and Android SDK.
- Build debug APK: `gradle testDebugUnitTest assembleDebug`.
- The APK output is `android-project/app/build/outputs/apk/debug/app-debug.apk`.
- BLE uses Protocol v2; Wi-Fi setup uses the phone hotspot. Local control uses authenticated UDP; remote control uses optional MQTT/TLS.

## ESP32 firmware
- Sketch: `firmware/ESP32_RGB_Controller/ESP32_RGB_Controller.ino`.
- Libraries: NimBLE-Arduino 2.x, Adafruit NeoPixel, PubSubClient.
- Board: ESP32 Dev Module.
- Pin map: RGB1 GPIO18 (64 LEDs), Relay GPIO2 (active-HIGH default), RGB3 GPIO5 (64 LEDs).
- Wi-Fi provisioning, UDP, MQTT, relay polarity, and hardware notes: `firmware/README.md`.

## Remote MQTT/TLS
- Mosquitto VPS deployment template: `server/mqtt/README.md`.
- MQTT is disabled in firmware until the broker hostname, device credentials, and CA certificate are configured in `MqttConfig.h`.

## Build status
GitHub Actions builds the Android debug APK and compiles the ESP32 sketch. Check the pull request checks before treating the build as release-ready. Physical hardware testing is still required.

---

# Run and deploy your AI Studio app

This contains everything you need to run your app locally.

View your app in AI Studio: https://ai.studio/apps/f0853f01-7d26-4771-83ae-fc4ad071a622

## Run Locally

**Prerequisites:**  Node.js


1. Install dependencies:
   `npm install`
2. Set the `GEMINI_API_KEY` in [.env.local](.env.local) to your Gemini API key
3. Run the app:
   `npm run dev`
