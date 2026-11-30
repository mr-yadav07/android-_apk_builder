package com.example.esp32rgb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ESP32 RGB Controller BLE wire protocol v2.
 * Frame: EC 53 | version | type | payloadLength(u16 LE) | payload.
 */
object ProtocolV2 {
    const val VERSION = 2
    const val MAGIC_0 = 0xEC
    const val MAGIC_1 = 0x53

    const val CAPS_REQUEST = 0x01
    const val CAPS = 0x02
    const val SWITCH_SET = 0x10
    const val RGB_SET = 0x11
    const val EFFECT_SET = 0x12
    const val RGB_TRANSITION = 0x13
    const val UPDATE = 0x20
    const val STATUS_REQUEST = 0x21
    const val STATUS_MSG = 0x22

    // Wi-Fi extension reserved for the companion firmware module.
    const val WIFI_CONFIG = 0x30
    const val WIFI_STATUS = 0x31
    const val WIFI_CLEAR = 0x32

    const val SWITCH_KIND = 1
    const val RGB_KIND = 2
    const val EFFECT_KIND = 3

    data class Candidate(val kind: Int, val id: Int, val ledCount: Int, val name: String)
    data class WifiStatus(val state: Int, val ssid: String, val ip: String, val token: String, val mac: String)
    data class DeviceState(
        val kind: Int, val id: Int, val on: Boolean = false,
        val red: Int = 0, val green: Int = 0, val blue: Int = 0,
        val brightness: Int = 0, val effect: Int = 0, val speed: Int = 0
    )

    fun frame(type: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(type in 0..255 && payload.size <= 508)
        return ByteBuffer.allocate(6 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC_0.toByte()).put(MAGIC_1.toByte()).put(VERSION.toByte())
            .put(type.toByte()).putShort(payload.size.toShort()).put(payload).array()
    }

    fun emptyRequest(type: Int) = frame(type)

    fun switchSet(id: Int, on: Boolean) =
        frame(SWITCH_SET, byteArrayOf(1, id.toByte(), if (on) 1 else 0))

    fun rgbSet(id: Int, r: Int, g: Int, b: Int, brightness: Int, on: Boolean): ByteArray {
        val p = byteArrayOf(
            1, id.toByte(), u8(r), u8(g), u8(b), u8(brightness), if (on) 1 else 0
        )
        return frame(RGB_SET, p)
    }

    fun effectSet(id: Int, effect: Int, speed: Int) =
        frame(EFFECT_SET, byteArrayOf(1, id.toByte(), u8(effect), u8(speed)))

    /**
     * Wi-Fi config extension payload:
     * ssidLength:u8, passwordLength:u8, ssid UTF-8 bytes, password UTF-8 bytes.
     * Credentials are never echoed in status frames or logs.
     */
    fun wifiConfig(ssid: String, password: String): ByteArray {
        val s = ssid.toByteArray(Charsets.UTF_8)
        val p = password.toByteArray(Charsets.UTF_8)
        require(s.isNotEmpty() && s.size <= 32) { "SSID must be 1–32 UTF-8 bytes" }
        require(p.size <= 63) { "Password must be at most 63 UTF-8 bytes" }
        val payload = ByteArray(2 + s.size + p.size)
        payload[0] = s.size.toByte()
        payload[1] = p.size.toByte()
        s.copyInto(payload, 2)
        p.copyInto(payload, 2 + s.size)
        return frame(WIFI_CONFIG, payload)
    }

    fun udpEnvelope(token: String, sequence: Long, protocolFrame: ByteArray): ByteArray {
        require(token.matches(Regex("[0-9A-Fa-f]{32}"))) { "UDP token must be 32 hexadecimal characters" }
        require(sequence > 0) { "UDP sequence must be positive" }
        require(protocolFrame.size in 6..514 && parseFrame(protocolFrame) != null) { "Invalid Protocol v2 frame" }
        val type = protocolFrame[3].toInt() and 0xFF
        require(type != WIFI_CONFIG && type != WIFI_CLEAR) { "Wi-Fi credentials cannot be sent over UDP" }
        val tokenBytes = token.uppercase().toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(tokenBytes.size + 8 + protocolFrame.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(tokenBytes)
            .putLong(sequence)
            .put(protocolFrame)
            .array()
    }

    fun parseFrame(data: ByteArray): Pair<Int, ByteArray>? {
        if (data.size < 6 || (data[0].toInt() and 0xFF) != MAGIC_0 ||
            (data[1].toInt() and 0xFF) != MAGIC_1 ||
            (data[2].toInt() and 0xFF) != VERSION) return null
        val type = data[3].toInt() and 0xFF
        val len = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
        if (len != data.size - 6) return null
        return type to data.copyOfRange(6, data.size)
    }

    fun parseCaps(payload: ByteArray): Pair<String, List<Candidate>>? {
        try {
            var i = 0
            val deviceNameLen = payload[i++].toInt() and 0xFF
            if (i + deviceNameLen >= payload.size) return null
            val deviceName = payload.copyOfRange(i, i + deviceNameLen).toString(Charsets.UTF_8)
            i += deviceNameLen
            val count = payload[i++].toInt() and 0xFF
            val candidates = ArrayList<Candidate>(count)
            repeat(count) {
                val kind = payload[i++].toInt() and 0xFF
                val id = payload[i++].toInt() and 0xFF
                val leds = if (kind == RGB_KIND) {
                    val n = (payload[i].toInt() and 0xFF) or ((payload[i + 1].toInt() and 0xFF) shl 8)
                    i += 2
                    n
                } else 0
                val nameLen = payload[i++].toInt() and 0xFF
                if (i + nameLen > payload.size) return null
                val name = payload.copyOfRange(i, i + nameLen).toString(Charsets.UTF_8)
                i += nameLen
                candidates += Candidate(kind, id, leds, name)
            }
            return deviceName to candidates
        } catch (_: IndexOutOfBoundsException) {
            return null
        }
    }

    fun parseWifiStatus(payload: ByteArray): WifiStatus? {
        try {
            var i = 0
            val state = payload[i++].toInt() and 0xFF
            val ssidLen = payload[i++].toInt() and 0xFF
            if (i + ssidLen >= payload.size) return null
            val ssid = payload.copyOfRange(i, i + ssidLen).toString(Charsets.UTF_8)
            i += ssidLen
            val ipLen = payload[i++].toInt() and 0xFF
            if (i + ipLen >= payload.size) return null
            val ip = payload.copyOfRange(i, i + ipLen).toString(Charsets.UTF_8)
            i += ipLen
            val tokenLen = payload[i++].toInt() and 0xFF
            if (tokenLen != 0 && tokenLen != 32) return null
            if (i + tokenLen >= payload.size) return null
            val token = payload.copyOfRange(i, i + tokenLen).toString(Charsets.UTF_8)
            i += tokenLen
            val macLen = payload[i++].toInt() and 0xFF
            if (macLen != 0 && macLen != 17) return null
            if (i + macLen != payload.size) return null
            val mac = payload.copyOfRange(i, i + macLen).toString(Charsets.UTF_8)
            if (token.isNotEmpty() && !token.matches(Regex("[0-9A-Fa-f]{32}"))) return null
            if (mac.isNotEmpty() && !mac.matches(Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) return null
            return WifiStatus(state, ssid, ip, token, mac.uppercase())
        } catch (_: IndexOutOfBoundsException) {
            return null
        }
    }

    fun parseStatus(payload: ByteArray): List<DeviceState>? {
        try {
            var i = 0
            val count = payload[i++].toInt() and 0xFF
            val states = ArrayList<DeviceState>(count)
            repeat(count) {
                val kind = payload[i++].toInt() and 0xFF
                val id = payload[i++].toInt() and 0xFF
                when (kind) {
                    SWITCH_KIND -> {
                        val on = payload[i++].toInt() != 0
                        states += DeviceState(kind, id, on = on)
                    }
                    RGB_KIND -> {
                        val r = payload[i++].toInt() and 0xFF
                        val g = payload[i++].toInt() and 0xFF
                        val b = payload[i++].toInt() and 0xFF
                        val brightness = payload[i++].toInt() and 0xFF
                        val on = payload[i++].toInt() != 0
                        states += DeviceState(kind, id, on, r, g, b, brightness)
                    }
                    EFFECT_KIND -> {
                        val effect = payload[i++].toInt() and 0xFF
                        val speed = payload[i++].toInt() and 0xFF
                        states += DeviceState(kind, id, effect = effect, speed = speed)
                    }
                    else -> return null
                }
            }
            return if (i == payload.size) states else null
        } catch (_: IndexOutOfBoundsException) {
            return null
        }
    }

    private fun u8(value: Int) = (value.coerceIn(0, 255) and 0xFF).toByte()
}
