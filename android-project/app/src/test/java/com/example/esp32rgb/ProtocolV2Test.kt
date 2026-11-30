package com.example.esp32rgb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class ProtocolV2Test {
    @Test
    fun frameRoundTripPreservesTypeAndPayload() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val encoded = ProtocolV2.frame(ProtocolV2.STATUS_REQUEST, payload)
        val decoded = ProtocolV2.parseFrame(encoded)
        assertNotNull(decoded)
        assertEquals(ProtocolV2.STATUS_REQUEST, decoded!!.first)
        assertArrayEquals(payload, decoded.second)
        assertEquals(4, encoded[4].toInt() and 0xFF)
        assertEquals(0, encoded[5].toInt() and 0xFF)
    }

    @Test
    fun switchCommandMatchesFirmwareRecordLayout() {
        val frame = ProtocolV2.switchSet(2, true)
        assertArrayEquals(
            byteArrayOf(0xEC.toByte(), 0x53, 2, ProtocolV2.SWITCH_SET.toByte(), 3, 0, 1, 2, 1),
            frame
        )
    }

    @Test
    fun wifiConfigUsesLengthPrefixedUtf8Credentials() {
        val frame = ProtocolV2.wifiConfig("hotspot", "12345678")
        val decoded = ProtocolV2.parseFrame(frame)!!
        assertEquals(ProtocolV2.WIFI_CONFIG, decoded.first)
        assertEquals(7, decoded.second[0].toInt() and 0xFF)
        assertEquals(8, decoded.second[1].toInt() and 0xFF)
        assertEquals("hotspot", decoded.second.copyOfRange(2, 9).toString(Charsets.UTF_8))
        assertEquals("12345678", decoded.second.copyOfRange(9, 17).toString(Charsets.UTF_8))
    }

    @Test
    fun statusParserReadsSwitchRgbAndEffectRecords() {
        val payload = byteArrayOf(
            3,
            1, 2, 1,
            2, 1, 255.toByte(), 10, 20, 200.toByte(), 1,
            3, 1, 2, 128.toByte()
        )
        val states = ProtocolV2.parseStatus(payload)
        assertNotNull(states)
        assertEquals(3, states!!.size)
        assertEquals(true, states[0].on)
        assertEquals(255, states[1].red)
        assertEquals(10, states[1].green)
        assertEquals(2, states[2].effect)
        assertEquals(128, states[2].speed)
    }

    @Test
    fun capabilitiesParserReadsVariableCandidateRecords() {
        val payload = byteArrayOf(
            5, 'E'.code.toByte(), 'S'.code.toByte(), 'P'.code.toByte(), '3'.code.toByte(), '2'.code.toByte(),
            2,
            1, 2, 5, 'R'.code.toByte(), 'e'.code.toByte(), 'l'.code.toByte(), 'a'.code.toByte(), 'y'.code.toByte(),
            2, 1, 64, 0, 9, 'R'.code.toByte(), 'G'.code.toByte(), 'B'.code.toByte(), ' '.code.toByte(),
            'S'.code.toByte(), 't'.code.toByte(), 'r'.code.toByte(), 'i'.code.toByte(), 'p'.code.toByte(),
            0
        )
        val parsed = ProtocolV2.parseCaps(payload)
        assertNotNull(parsed)
        assertEquals("ESP32", parsed!!.first)
        assertEquals(2, parsed.second.size)
        assertEquals("Relay", parsed.second[0].name)
        assertEquals(64, parsed.second[1].ledCount)
        assertEquals("RGB Strip", parsed.second[1].name)
    }

    @Test
    fun udpEnvelopeAddsTokenAndLittleEndianSequence() {
        val token = "0123456789ABCDEF0123456789ABCDEF"
        val frame = ProtocolV2.switchSet(2, true)
        val sequence = 0x0102030405060708L
        val envelope = ProtocolV2.udpEnvelope(token, sequence, frame)
        assertEquals(32 + 8 + frame.size, envelope.size)
        assertEquals(token, envelope.copyOfRange(0, 32).toString(Charsets.US_ASCII))
        assertArrayEquals(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1), envelope.copyOfRange(32, 40))
        assertArrayEquals(frame, envelope.copyOfRange(40, envelope.size))
    }

    @Test
    fun wifiStatusParserReadsSsidIpUdpTokenAndWifiMac() {
        val token = "0123456789ABCDEF0123456789ABCDEF".toByteArray(Charsets.UTF_8)
        val mac = "AA:BB:CC:DD:EE:FF".toByteArray(Charsets.UTF_8)
        val payload = byteArrayOf(2, 4) + "test".toByteArray(Charsets.UTF_8) +
            byteArrayOf(7) + "1.2.3.4".toByteArray(Charsets.UTF_8) +
            byteArrayOf(32) + token + byteArrayOf(17) + mac
        val wifi = ProtocolV2.parseWifiStatus(payload)
        assertNotNull(wifi)
        assertEquals(2, wifi!!.state)
        assertEquals("test", wifi.ssid)
        assertEquals("1.2.3.4", wifi.ip)
        assertEquals(String(token), wifi.token)
        assertEquals("AA:BB:CC:DD:EE:FF", wifi.mac)
    }

    @Test
    fun malformedFramesAreRejected() {
        assertNull(ProtocolV2.parseFrame(byteArrayOf(0, 1, 2)))
        val valid = ProtocolV2.frame(ProtocolV2.STATUS_REQUEST)
        assertNull(ProtocolV2.parseFrame(valid.copyOf(valid.size - 1)))
    }
}
