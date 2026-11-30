#pragma once

#include <Arduino.h>
#include <WiFi.h>
#include <WiFiUdp.h>
#include <Preferences.h>
#include <mutex>
#include <cstring>
#include <esp_random.h>

/**
 * Non-blocking Wi-Fi station manager for ESP32 RGB Controller.
 *
 * BLE integration:
 *   network.handleBleExtension(type, payload, payloadLen);
 *   network.tick(); // call frequently from loop()
 *   if (network.takeStatusChanged()) notify BLE with network.statusPayload(...)
 *
 * Wi-Fi extension opcodes: 0x30 CONFIG, 0x31 STATUS, 0x32 CLEAR.
 */
class Esp32NetworkManager {
public:
    static constexpr uint8_t WIFI_CONFIG = 0x30;
    static constexpr uint8_t WIFI_STATUS = 0x31;
    static constexpr uint8_t WIFI_CLEAR  = 0x32;
    static constexpr uint16_t DISCOVERY_PORT = 4210;

    enum State : uint8_t { DISCONNECTED = 0, CONNECTING = 1, CONNECTED = 2, RECONNECTING = 3 };

    using UdpCommandHandler = void (*)(const uint8_t*, size_t);

    void setUdpCommandHandler(UdpCommandHandler handler) { commandHandler = handler; }

    bool begin() {
        prefs.begin("rgb-net", false);
        ssid = prefs.getString("ssid", "");
        password = prefs.getString("pass", "");
        WiFi.mode(WIFI_STA); // Start the radio before drawing the per-device random token.
        // Rotate the UDP secret on every boot so captured packets cannot be replayed after reboot.
        static const char HEX[] = "0123456789ABCDEF";
        uint8_t randomBytes[16];
        esp_fill_random(randomBytes, sizeof(randomBytes));
        udpToken = "";
        udpToken.reserve(32);
        for (size_t i = 0; i < sizeof(randomBytes); ++i) {
            udpToken += HEX[randomBytes[i] >> 4];
            udpToken += HEX[randomBytes[i] & 0x0F];
        }
        lastUdpSequence = 0;
        WiFi.persistent(false);
        WiFi.setAutoReconnect(false);
        udp.begin(DISCOVERY_PORT);
        if (ssid.length()) startConnect();
        else setState(DISCONNECTED);
        return true;
    }

    // Returns false for malformed or unsupported BLE extension frames.
    bool handleBleExtension(uint8_t type, const uint8_t* payload, size_t length) {
        if (type == WIFI_CLEAR) {
            if (length != 0) return false;
            std::lock_guard<std::mutex> lock(pendingMutex);
            pendingClear = true;
            pendingConfig = false;
            return true;
        }
        if (type != WIFI_CONFIG || payload == nullptr || length < 2) return false;
        const size_t ssidLen = payload[0];
        const size_t passLen = payload[1];
        if (ssidLen == 0 || ssidLen > 32 || passLen > 63 ||
            length != 2 + ssidLen + passLen) return false;

        String newSsid;
        String newPassword;
        newSsid.reserve(ssidLen);
        newPassword.reserve(passLen);
        for (size_t i = 0; i < ssidLen; ++i) newSsid += char(payload[2 + i]);
        for (size_t i = 0; i < passLen; ++i) newPassword += char(payload[2 + ssidLen + i]);
        {
            std::lock_guard<std::mutex> lock(pendingMutex);
            pendingSsid = newSsid;
            pendingPassword = newPassword;
            pendingConfig = true;
            pendingClear = false;
        }
        return true;
    }

    bool configure(const String& newSsid, const String& newPassword) {
        if (!newSsid.length() || newSsid.length() > 32 || newPassword.length() > 63) return false;
        ssid = newSsid;
        password = newPassword;
        prefs.putString("ssid", ssid);
        prefs.putString("pass", password);
        retryDelayMs = 1500;
        startConnect();
        statusChanged = true;
        return true;
    }

    void clearCredentials() {
        prefs.remove("ssid");
        prefs.remove("pass");
        ssid = "";
        password = "";
        WiFi.disconnect(true, true);
        retryAt = 0;
        setState(DISCONNECTED);
        statusChanged = true;
    }

    void tick() {
        bool doClear = false;
        bool doConfig = false;
        String nextSsid;
        String nextPassword;
        {
            std::lock_guard<std::mutex> lock(pendingMutex);
            doClear = pendingClear;
            doConfig = pendingConfig;
            if (doConfig) {
                nextSsid = pendingSsid;
                nextPassword = pendingPassword;
            }
            pendingClear = false;
            pendingConfig = false;
        }
        if (doClear) clearCredentials();
        if (doConfig) configure(nextSsid, nextPassword);

        const uint32_t now = millis();
        const bool connectedNow = WiFi.status() == WL_CONNECTED;
        if (connectedNow) {
            if (state != CONNECTED) {
                retryDelayMs = 1500;
                setState(CONNECTED);
            }
            if (uint32_t(now - lastBeaconAt) >= 2000) {
                lastBeaconAt = now;
                sendDiscoveryBeacon();
            }
            // Local UDP envelope: 32-byte per-boot token, 64-bit increasing sequence, then Protocol v2 frame.
            int packetSize = udp.parsePacket();
            if (packetSize > 0) {
                uint8_t packet[554];
                if (packetSize <= int(sizeof(packet))) {
                    const int received = udp.read(packet, sizeof(packet));
                    if (received >= 46 && udpToken.length() == 32 &&
                        memcmp(packet, udpToken.c_str(), 32) == 0) {
                        uint64_t sequence = 0;
                        for (uint8_t n = 0; n < 8; ++n) sequence |= uint64_t(packet[32 + n]) << (8 * n);
                        const size_t frameOffset = 40;
                        if (sequence > lastUdpSequence &&
                            packet[frameOffset] == 0xEC && packet[frameOffset + 1] == 0x53 &&
                            packet[frameOffset + 2] == 2 &&
                            packet[frameOffset + 3] != WIFI_CONFIG && packet[frameOffset + 3] != WIFI_CLEAR &&
                            commandHandler) {
                            lastUdpSequence = sequence;
                            lastUdpPeer = udp.remoteIP();
                            lastUdpPeerPort = udp.remotePort();
                            lastUdpPeerAt = now;
                            hasUdpPeer = true;
                            commandHandler(packet + frameOffset, size_t(received - frameOffset));
                        }
                    }
                } else {
                    while (udp.available()) udp.read();
                }
            }
            return;
        }

        if (state == CONNECTED) {
            setState(RECONNECTING);
            retryAt = now + retryDelayMs;
        }
        if (ssid.length() && state != CONNECTING && int32_t(now - retryAt) >= 0) {
            startConnect();
        }
        if (state == CONNECTING && uint32_t(now - connectStartedAt) > 15000) {
            WiFi.disconnect(false, false);
            setState(RECONNECTING);
            retryAt = now + retryDelayMs;
            retryDelayMs = (retryDelayMs < 15000) ? retryDelayMs * 2 : 30000;
        }
    }

    State getState() const { return state; }
    bool connected() const { return state == CONNECTED && WiFi.status() == WL_CONNECTED; }
    bool takeStatusChanged() {
        const bool changed = statusChanged;
        statusChanged = false;
        return changed;
    }
    String getSsid() const { return ssid; }
    String getIp() const { return connected() ? WiFi.localIP().toString() : String(""); }
    String getDeviceId() const { return WiFi.macAddress(); }
    String getUdpToken() const { return udpToken; }

    void sendUdpFrame(const uint8_t* frame, size_t length) {
        if (!connected() || !hasUdpPeer || uint32_t(millis() - lastUdpPeerAt) > 60000 ||
            !frame || length < 6 || length > 514 || udpToken.length() != 32) return;
        if (!udp.beginPacket(lastUdpPeer, lastUdpPeerPort)) return;
        udp.write(reinterpret_cast<const uint8_t*>(udpToken.c_str()), 32);
        udp.write(frame, length);
        udp.endPacket();
    }

    // Output payload for BLE WIFI_STATUS (not a full EC 53 frame).
    // [state:u8][ssidLen:u8][ssid][ipLen:u8][ip]
    size_t statusPayload(uint8_t* out, size_t capacity) const {
        if (!out || capacity < 3) return 0;
        const String shownSsid = connected() ? WiFi.SSID() : ssid;
        const String ip = getIp();
        const String mac = WiFi.macAddress();
        const size_t sLen = shownSsid.length() < 32 ? shownSsid.length() : 32;
        const size_t ipLen = ip.length() < 15 ? ip.length() : 15;
        const size_t tLen = udpToken.length() < 32 ? udpToken.length() : 32;
        const size_t macLen = mac.length() < 17 ? mac.length() : 17;
        const size_t needed = 5 + sLen + ipLen + tLen + macLen;
        if (capacity < needed) return 0;
        size_t i = 0;
        out[i++] = uint8_t(state);
        out[i++] = uint8_t(sLen);
        for (size_t n = 0; n < sLen; ++n) out[i++] = uint8_t(shownSsid[n]);
        out[i++] = uint8_t(ipLen);
        for (size_t n = 0; n < ipLen; ++n) out[i++] = uint8_t(ip[n]);
        out[i++] = uint8_t(tLen);
        for (size_t n = 0; n < tLen; ++n) out[i++] = uint8_t(udpToken[n]);
        out[i++] = uint8_t(macLen);
        for (size_t n = 0; n < macLen; ++n) out[i++] = uint8_t(mac[n]);
        return i;
    }

private:
    Preferences prefs;
    WiFiUDP udp;
    std::mutex pendingMutex;
    String pendingSsid;
    String pendingPassword;
    bool pendingConfig = false;
    bool pendingClear = false;
    String ssid;
    String password;
    String udpToken;
    UdpCommandHandler commandHandler = nullptr;
    IPAddress lastUdpPeer;
    uint16_t lastUdpPeerPort = 0;
    uint32_t lastUdpPeerAt = 0;
    bool hasUdpPeer = false;
    uint64_t lastUdpSequence = 0;
    State state = DISCONNECTED;
    bool statusChanged = false;
    uint32_t retryAt = 0;
    uint32_t connectStartedAt = 0;
    uint32_t lastBeaconAt = 0;
    uint32_t retryDelayMs = 1500;
    std::mutex pendingMutex;
    String pendingSsid;
    String pendingPassword;
    bool pendingConfig = false;
    bool pendingClear = false;

    void processPendingConfig() {
        String newSsid;
        String newPassword;
        bool doConfig = false;
        bool doClear = false;
        {
            std::lock_guard<std::mutex> guard(pendingMutex);
            if (pendingClear) {
                doClear = true;
                pendingClear = false;
            } else if (pendingConfig) {
                newSsid = pendingSsid;
                newPassword = pendingPassword;
                pendingSsid = "";
                pendingPassword = "";
                pendingConfig = false;
                doConfig = true;
            }
        }
        if (doClear) clearCredentials();
        else if (doConfig) configure(newSsid, newPassword);
    }

    void setState(State next) {
        if (state != next) {
            state = next;
            statusChanged = true;
        }
    }

    void startConnect() {
        if (!ssid.length()) { setState(DISCONNECTED); return; }
        WiFi.mode(WIFI_STA);
        WiFi.begin(ssid.c_str(), password.c_str());
        connectStartedAt = millis();
        retryAt = connectStartedAt + 15000;
        setState(CONNECTING);
    }

    void sendDiscoveryBeacon() {
        if (!connected()) return;
        const String packet = String("ESP32RGB/2|") + WiFi.macAddress() + "|" +
                              WiFi.localIP().toString() + "|4210";
        udp.beginPacket(IPAddress(255, 255, 255, 255), DISCOVERY_PORT);
        udp.write(reinterpret_cast<const uint8_t*>(packet.c_str()), packet.length());
        udp.endPacket();
    }
};
