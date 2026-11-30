package com.example.esp32rgb

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import javax.net.ssl.SSLSocketFactory
import java.util.UUID

/**
 * MQTT/TLS client matching the ESP32 firmware topic contract:
 * esp32/<MAC>/command and esp32/<MAC>/status.
 * TLS uses Android's system trust store; certificate verification stays enabled.
 */
class MqttRemoteManager {
    companion object { private const val TAG = "MqttRemote" }

    private var client: MqttAsyncClient? = null
    private var commandTopic: String = ""
    private var statusTopic: String = ""
    private var availabilityTopic: String = ""

    private val _status = MutableStateFlow("Disconnected")
    val status: StateFlow<String> = _status
    private val _deviceStates = MutableStateFlow<List<ProtocolV2.DeviceState>>(emptyList())
    val deviceStates: StateFlow<List<ProtocolV2.DeviceState>> = _deviceStates
    private val _candidates = MutableStateFlow<List<ProtocolV2.Candidate>>(emptyList())
    val candidates: StateFlow<List<ProtocolV2.Candidate>> = _candidates
    private val _wifiStatus = MutableStateFlow("Unknown")
    val wifiStatus: StateFlow<String> = _wifiStatus
    private val _udpToken = MutableStateFlow("")
    val udpToken: StateFlow<String> = _udpToken
    private val _deviceMac = MutableStateFlow("")
    val deviceMac: StateFlow<String> = _deviceMac
    private val _wifiDeviceMac = MutableStateFlow("")
    val wifiDeviceMac: StateFlow<String> = _wifiDeviceMac

    @Synchronized
    fun connect(
        host: String,
        port: Int,
        username: String,
        password: String,
        deviceMac: String
    ): Boolean {
        val cleanHost = host.trim()
        val cleanMac = deviceMac.trim().uppercase()
        if (cleanHost.isBlank() || port !in 1..65535 ||
            !cleanMac.matches(Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) return false
        disconnect()
        _deviceStates.value = emptyList()
        _candidates.value = emptyList()
        _wifiStatus.value = "Unknown"
        _udpToken.value = ""
        _wifiDeviceMac.value = ""

        _deviceMac.value = cleanMac
        commandTopic = "esp32/$cleanMac/command"
        statusTopic = "esp32/$cleanMac/status"
        availabilityTopic = "esp32/$cleanMac/availability"
        return try {
            val mqtt = MqttAsyncClient(
                "ssl://$cleanHost:$port",
                "ESP32RGB-Android-" + UUID.randomUUID(),
                MemoryPersistence()
            )
            client = mqtt
            mqtt.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String) {
                    if (client !== mqtt) return
                    _status.value = "Broker connected • ESP32 status unknown"
                    try {
                        mqtt.subscribe(statusTopic, 1)
                        mqtt.subscribe(availabilityTopic, 1)
                        mqtt.publish(commandTopic, MqttMessage(ProtocolV2.emptyRequest(ProtocolV2.CAPS_REQUEST)))
                        mqtt.publish(commandTopic, MqttMessage(ProtocolV2.emptyRequest(ProtocolV2.STATUS_REQUEST)))
                    } catch (e: Exception) { Log.e(TAG, "MQTT subscription failed", e) }
                }

                override fun connectionLost(cause: Throwable?) {
                    if (client !== mqtt) return
                    _status.value = "Connection lost"
                    if (cause != null) Log.w(TAG, "MQTT connection lost", cause)
                }

                override fun messageArrived(topic: String, message: MqttMessage) {
                    if (client !== mqtt) return
                    if (topic == availabilityTopic) {
                        val online = String(message.payload, Charsets.UTF_8).equals("online", ignoreCase = true)
                        _status.value = if (online) "Broker connected • ESP32 online" else "Broker connected • ESP32 offline"
                        return
                    }
                    if (topic != statusTopic) return
                    ProtocolV2.parseFrame(message.payload)?.let { frame ->
                        when (frame.first) {
                            ProtocolV2.CAPS -> ProtocolV2.parseCaps(frame.second)?.let { _candidates.value = it.second }
                            ProtocolV2.WIFI_STATUS -> {
                                val p = frame.second
                                _udpToken.value = ""
                                _wifiDeviceMac.value = ""
                                if (p.size >= 3) {
                                    val state = p[0].toInt() and 0xFF
                                    val label = when (state) { 0 -> "Disconnected"; 1 -> "Connecting"; 2 -> "Connected"; 3 -> "Reconnecting"; else -> "Unknown" }
                                    val ssidLen = p[1].toInt() and 0xFF
                                    val ssidEnd = 2 + ssidLen
                                    if (ssidEnd < p.size) {
                                        val ssid = p.copyOfRange(2, ssidEnd).toString(Charsets.UTF_8)
                                        val ipLen = p[ssidEnd].toInt() and 0xFF
                                        val ipEnd = ssidEnd + 1 + ipLen
                                        val ip = if (ipEnd <= p.size) p.copyOfRange(ssidEnd + 1, ipEnd).toString(Charsets.UTF_8) else ""
                                        if (ipEnd < p.size) {
                                            val tokenLen = p[ipEnd].toInt() and 0xFF
                                            val tokenEnd = ipEnd + 1 + tokenLen
                                            if (tokenLen == 32 && tokenEnd <= p.size) {
                                                val token = p.copyOfRange(ipEnd + 1, tokenEnd).toString(Charsets.UTF_8)
                                                if (token.matches(Regex("[0-9A-Fa-f]{32}"))) _udpToken.value = token
                                            }
                                            if (tokenEnd < p.size) {
                                                val macLen = p[tokenEnd].toInt() and 0xFF
                                                val macEnd = tokenEnd + 1 + macLen
                                                if (macLen in 12..17 && macEnd <= p.size) {
                                                    val mac = p.copyOfRange(tokenEnd + 1, macEnd).toString(Charsets.UTF_8)
                                                    if (mac.matches(Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) _wifiDeviceMac.value = mac.uppercase()
                                                }
                                            }
                                        }
                                        _wifiStatus.value = listOf(label, ssid, ip, _wifiDeviceMac.value).filter { it.isNotBlank() }.joinToString(" • ")
                                    } else _wifiStatus.value = label
                                }
                            }
                            ProtocolV2.STATUS_MSG ->
                                ProtocolV2.parseStatus(frame.second)?.let { _deviceStates.value = it }
                            ProtocolV2.UPDATE ->
                                ProtocolV2.parseStatus(frame.second)?.let { updates ->
                                    val merged = _deviceStates.value.associateBy { it.kind to it.id }.toMutableMap()
                                    updates.forEach { merged[it.kind to it.id] = it }
                                    _deviceStates.value = merged.values.toList()
                                }
                        }
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken) = Unit
            })

            val options = MqttConnectOptions().apply {
                setCleanSession(true)
                setAutomaticReconnect(true)
                setConnectionTimeout(12)
                setKeepAliveInterval(30)
                setSocketFactory(SSLSocketFactory.getDefault() as SSLSocketFactory)
                setHttpsHostnameVerificationEnabled(true)
                if (username.isNotBlank()) {
                    setUserName(username)
                    setPassword(password.toCharArray())
                }
            }
            _status.value = "Connecting to TLS broker"
            mqtt.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken) {
                    if (client === mqtt) _status.value = "Broker connected • ESP32 status unknown"
                }

                override fun onFailure(asyncActionToken: IMqttToken, exception: Throwable) {
                    if (client !== mqtt) return
                    _status.value = "Connection failed"
                    Log.e(TAG, "MQTT connect failed", exception)
                }
            })
            true
        } catch (e: Exception) {
            _status.value = "Connection failed"
            Log.e(TAG, "Unable to start MQTT client", e)
            false
        }
    }

    @Synchronized
    fun publishCommand(frame: ByteArray): Boolean {
        val mqtt = client ?: return false
        if (!mqtt.isConnected || frame.size !in 6..514) return false
        return try {
            val message = MqttMessage(frame).apply {
                setQos(1)
                setRetained(false)
            }
            mqtt.publish(commandTopic, message)
            true
        } catch (e: Exception) {
            Log.e(TAG, "MQTT command publish failed", e)
            false
        }
    }

    @Synchronized
    fun disconnect() {
        val old = client
        client = null
        try {
            if (old?.isConnected == true) old.disconnect()
            old?.close()
        } catch (e: Exception) {
            Log.w(TAG, "MQTT disconnect cleanup failed", e)
        }
        _status.value = "Disconnected"
        _deviceMac.value = ""
    }
}
