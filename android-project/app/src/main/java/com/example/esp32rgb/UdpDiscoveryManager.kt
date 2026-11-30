package com.example.esp32rgb

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class DiscoveredEsp32(
    val mac: String,
    val ip: String,
    val udpPort: Int,
    val lastSeenMs: Long
)

/**
 * Receives ESP32RGB/2 UDP beacons on port 4210.
 * Runs on a dedicated thread; socket close unblocks receive() during stop().
 */
class UdpDiscoveryManager {
    companion object {
        private const val TAG = "UdpDiscovery"
        private const val PORT = 4210
        private const val PREFIX = "ESP32RGB/2|"
    }

    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var worker: Thread? = null
    private val _devices = MutableStateFlow<List<DiscoveredEsp32>>(emptyList())
    val devices: StateFlow<List<DiscoveredEsp32>> = _devices
    private val _candidates = MutableStateFlow<List<ProtocolV2.Candidate>>(emptyList())
    val candidates: StateFlow<List<ProtocolV2.Candidate>> = _candidates
    private val _deviceStates = MutableStateFlow<List<ProtocolV2.DeviceState>>(emptyList())
    val deviceStates: StateFlow<List<ProtocolV2.DeviceState>> = _deviceStates
    private val _wifiStatus = MutableStateFlow("Unknown")
    val wifiStatus: StateFlow<String> = _wifiStatus
    private val _wifiDeviceMac = MutableStateFlow("")
    val wifiDeviceMac: StateFlow<String> = _wifiDeviceMac
    @Volatile private var activeToken = ""

    @Synchronized
    fun start() {
        if (running.get()) return
        try {
            val udp = DatagramSocket(null)
            udp.reuseAddress = true
            udp.broadcast = true
            udp.bind(InetSocketAddress(PORT))
            udp.soTimeout = 1500
            socket = udp
            running.set(true)
            worker = thread(name = "esp32-udp-discovery", isDaemon = true) {
                val buffer = ByteArray(256)
                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        udp.receive(packet)
                        val bytes = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                        if (bytes.size >= 38 && activeToken.isNotBlank()) {
                            val token = String(bytes, 0, 32, StandardCharsets.US_ASCII)
                            if (token.equals(activeToken, ignoreCase = true)) {
                                handleProtocolFrame(bytes.copyOfRange(32, bytes.size))
                                continue
                            }
                        }
                        val message = String(bytes, StandardCharsets.UTF_8)
                        parse(message)?.let { found ->
                            val updated = found.copy(lastSeenMs = System.currentTimeMillis())
                            _devices.value = (_devices.value.filterNot { it.mac == updated.mac } + updated)
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        val cutoff = System.currentTimeMillis() - 10000
                        _devices.value = _devices.value.filter { it.lastSeenMs >= cutoff }
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "UDP receive stopped", e)
                    }
                }
            }
        } catch (e: Exception) {
            running.set(false)
            Log.e(TAG, "Unable to bind UDP discovery port $PORT", e)
        }
    }

    fun sendCommand(mac: String, token: String, protocolFrame: ByteArray): Boolean {
        if (!token.matches(Regex("[0-9A-Fa-f]{32}")) || protocolFrame.size !in 6..514) return false
        val decoded = ProtocolV2.parseFrame(protocolFrame) ?: return false
        if (decoded.first == ProtocolV2.WIFI_CONFIG || decoded.first == ProtocolV2.WIFI_CLEAR) return false
        val device = _devices.value.firstOrNull { it.mac.equals(mac, ignoreCase = true) } ?: return false
        return try {
            val udp = socket ?: return false
            activeToken = token.uppercase()
            val prefix = activeToken.toByteArray(StandardCharsets.US_ASCII)
            val datagram = ByteArray(prefix.size + protocolFrame.size)
            prefix.copyInto(datagram, 0)
            protocolFrame.copyInto(datagram, prefix.size)
            val target = InetAddress.getByName(device.ip)
            udp.send(DatagramPacket(datagram, datagram.size, target, device.udpPort))
            true
        } catch (e: Exception) {
            Log.w(TAG, "Local UDP command send failed", e)
            false
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        socket?.close()
        socket = null
        worker = null
        _devices.value = emptyList()
        _candidates.value = emptyList()
        _deviceStates.value = emptyList()
        _wifiStatus.value = "Unknown"
        _wifiDeviceMac.value = ""
        activeToken = ""
    }

    private fun handleProtocolFrame(data: ByteArray) {
        val frame = ProtocolV2.parseFrame(data) ?: return
        when (frame.first) {
            ProtocolV2.CAPS -> ProtocolV2.parseCaps(frame.second)?.let { _candidates.value = it.second }
            ProtocolV2.STATUS_MSG -> ProtocolV2.parseStatus(frame.second)?.let { _deviceStates.value = it }
            ProtocolV2.UPDATE -> ProtocolV2.parseStatus(frame.second)?.let { updates ->
                val merged = _deviceStates.value.associateBy { it.kind to it.id }.toMutableMap()
                updates.forEach { merged[it.kind to it.id] = it }
                _deviceStates.value = merged.values.toList()
            }
            ProtocolV2.WIFI_STATUS -> {
                val p = frame.second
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
                            if (tokenLen == 32 && tokenEnd < p.size) {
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
        }
    }

    private fun parse(message: String): DiscoveredEsp32? {
        if (!message.startsWith(PREFIX)) return null
        val parts = message.split('|')
        if (parts.size != 4) return null
        val mac = parts[1].trim()
        val ip = parts[2].trim()
        val port = parts[3].toIntOrNull() ?: return null
        if (mac.isBlank() || ip.isBlank() || port !in 1..65535) return null
        return DiscoveredEsp32(mac, ip, port, System.currentTimeMillis())
    }
}
