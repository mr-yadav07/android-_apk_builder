#pragma once

#include <Arduino.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <PubSubClient.h>
#include <vector>
#include <cstring>
#include "MqttConfig.h"

/**
 * Optional MQTT/TLS remote-control bridge.
 * Commands are complete Protocol v2 BLE frames published as binary payloads.
 * Topics: esp32/<MAC>/command and esp32/<MAC>/status.
 */
class Esp32MqttRelay {
public:
    using CommandHandler = void (*)(const uint8_t*, size_t);

    void begin(const String& mac, CommandHandler handler) {
        deviceMac = mac;
        commandHandler = handler;
        commandTopic = String("esp32/") + deviceMac + "/command";
        statusTopic = String("esp32/") + deviceMac + "/status";
        availabilityTopic = String("esp32/") + deviceMac + "/availability";
#if MQTT_ENABLE
        if (strlen(MQTT_HOST) == 0 || strlen(MQTT_ROOT_CA) < 100) {
            Serial.println("MQTT disabled: configure host and CA certificate");
            enabled = false;
            return;
        }
        tlsClient.setCACert(MQTT_ROOT_CA);
        mqtt.setServer(MQTT_HOST, MQTT_PORT);
        singleton() = this;
        mqtt.setCallback(mqttCallback);
        mqtt.setBufferSize(600);
        mqtt.setKeepAlive(30);
        mqtt.setSocketTimeout(5);
        enabled = true;
#else
        enabled = false;
#endif
    }

    void tick() {
#if MQTT_ENABLE
        if (!enabled || WiFi.status() != WL_CONNECTED) return;
        if (mqtt.connected()) {
            mqtt.loop();
            return;
        }
        const uint32_t now = millis();
        if (int32_t(now - retryAt) < 0) return;
        String clientId = String("ESP32RGB-") + deviceMac;
        bool connected = false;
        if (strlen(MQTT_USERNAME) == 0) {
            connected = mqtt.connect(clientId.c_str(), availabilityTopic.c_str(), 1, true, "offline");
        } else {
            connected = mqtt.connect(clientId.c_str(), MQTT_USERNAME, MQTT_PASSWORD,
                                     availabilityTopic.c_str(), 1, true, "offline");
        }
        if (connected) {
            retryDelayMs = 1500;
            mqtt.subscribe(commandTopic.c_str(), 1);
            mqtt.publish(availabilityTopic.c_str(), "online", true);
            justConnected = true;
            const String registration = String("ESP32RGB/2|") + deviceMac + "|" +
                                        WiFi.localIP().toString() + "|4211";
            mqtt.publish("esp32/register", registration.c_str(), false);
        } else {
            retryAt = now + retryDelayMs;
            retryDelayMs = retryDelayMs < 15000 ? retryDelayMs * 2 : 30000;
        }
#endif
    }

    bool takeConnected() {
        const bool value = justConnected;
        justConnected = false;
        return value;
    }

    bool connected() const {
#if MQTT_ENABLE
        return enabled && mqtt.connected();
#else
        return false;
#endif
    }

    void publishFrame(uint8_t type, const std::vector<uint8_t>& payload) {
#if MQTT_ENABLE
        if (!connected() || payload.size() > 508) return;
        uint8_t frame[514] = {0xEC, 0x53, 0x02, type,
                              uint8_t(payload.size()), uint8_t(payload.size() >> 8)};
        if (!payload.empty()) memcpy(frame + 6, payload.data(), payload.size());
        mqtt.publish(statusTopic.c_str(), frame, uint16_t(payload.size() + 6), false);
#endif
    }

private:
    static Esp32MqttRelay*& singleton() {
        static Esp32MqttRelay* instance = nullptr;
        return instance;
    }
    static void mqttCallback(char* topic, uint8_t* payload, unsigned int length) {
        Esp32MqttRelay* self = singleton();
        if (!self || !self->commandHandler || self->commandTopic != topic || length < 6 || length > 514) return;
        self->commandHandler(payload, length);
    }

    WiFiClientSecure tlsClient;
    PubSubClient mqtt{tlsClient};
    String deviceMac;
    String commandTopic;
    String statusTopic;
    String availabilityTopic;
    CommandHandler commandHandler = nullptr;
    bool enabled = false;
    bool justConnected = false;
    uint32_t retryAt = 0;
    uint32_t retryDelayMs = 1500;
};
