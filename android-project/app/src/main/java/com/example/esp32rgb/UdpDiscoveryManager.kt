package com.example.esp32rgb

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class DiscoveredEsp32(
    val mac: String,
    val ip: String,
    val controlPort: Int,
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
                        val message = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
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

    @Synchronized
    fun stop() {
        running.set(false)
        socket?.close()
        socket = null
        worker = null
        _devices.value = emptyList()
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
