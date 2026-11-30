#pragma once

// Remote MQTT is disabled until a private broker endpoint, account, and CA
// trust anchor are configured. Never replace certificate validation with
// WiFiClientSecure::setInsecure().
#define MQTT_ENABLE 0
#define MQTT_HOST ""
#define MQTT_PORT 8883
#define MQTT_USERNAME ""
#define MQTT_PASSWORD ""
#define MQTT_ROOT_CA R"MQTT_CA(
-----BEGIN CERTIFICATE-----
PASTE_THE_BROKER_CA_CERTIFICATE_HERE
-----END CERTIFICATE-----
)MQTT_CA"
