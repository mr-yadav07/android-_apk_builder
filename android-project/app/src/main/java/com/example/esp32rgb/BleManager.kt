package com.example.esp32rgb

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import java.util.ArrayDeque

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("a6c60001-6b9f-4d8e-a251-5bd248e8c101")
        val COMMAND_UUID: UUID = UUID.fromString("a6c60002-6b9f-4d8e-a251-5bd248e8c101")
        val EVENT_UUID: UUID = UUID.fromString("a6c60003-6b9f-4d8e-a251-5bd248e8c101")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val TAG = "BleManager"
    }

    private val adapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
    }
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var eventCharacteristic: BluetoothGattCharacteristic? = null
    private var lastDevice: BluetoothDevice? = null
    private var shouldReconnect = false
    private var reconnectDelay = 1500L
    private var rgbRed = 255
    private var rgbGreen = 0
    private var rgbBlue = 255
    private var rgbBrightness = 200
    private var rgbPower = true
    private var activeRgbId = 1
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var servicesReady = false
    private var notificationReady = false
    private var negotiatedMtu = 23
    private var inFlightBytes: ByteArray? = null
    private var authRetryCount = 0

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState
    private val _scannedDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val scannedDevices: StateFlow<List<BluetoothDevice>> = _scannedDevices
    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning
    private val _lastCommand = MutableStateFlow("")
    val lastCommand: StateFlow<String> = _lastCommand
    private val _deviceName = MutableStateFlow("ESP32")
    val deviceName: StateFlow<String> = _deviceName
    private val _deviceMac = MutableStateFlow("")
    val deviceMac: StateFlow<String> = _deviceMac
    private val _candidates = MutableStateFlow<List<ProtocolV2.Candidate>>(emptyList())
    val candidates: StateFlow<List<ProtocolV2.Candidate>> = _candidates
    private val _deviceStates = MutableStateFlow<List<ProtocolV2.DeviceState>>(emptyList())
    val deviceStates: StateFlow<List<ProtocolV2.DeviceState>> = _deviceStates
    private val _wifiStatus = MutableStateFlow("Not configured")
    val wifiStatus: StateFlow<String> = _wifiStatus
    private val _udpToken = MutableStateFlow("")
    val udpToken: StateFlow<String> = _udpToken
    private val _wifiDeviceMac = MutableStateFlow("")
    val wifiDeviceMac: StateFlow<String> = _wifiDeviceMac

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val list = _scannedDevices.value
            if (list.none { it.address == device.address }) _scannedDevices.value = list + device
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(0, it) }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "BLE scan failed: $errorCode")
            _isScanning.value = false
        }
    }

    fun startScanning() {
        val a = adapter ?: return
        if (!a.isEnabled) return
        val scanner = a.bluetoothLeScanner ?: return
        _scannedDevices.value = emptyList()
        _isScanning.value = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        scanner.startScan(listOf(filter), settings, scanCallback)
        handler.postDelayed({ stopScanning() }, 12000)
    }

    fun stopScanning() {
        val scanner = adapter?.bluetoothLeScanner
        if (_isScanning.value && scanner != null) {
            try { scanner.stopScan(scanCallback) } catch (_: Exception) { }
        }
        _isScanning.value = false
    }

    fun connect(device: BluetoothDevice) {
        stopScanning()
        closeGatt()
        lastDevice = device
        _deviceMac.value = device.address
        shouldReconnect = true
        reconnectDelay = 1500L
        _connectionState.value = ConnectionState.CONNECTING
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else device.connectGatt(context, false, gattCallback)
    }

    fun disconnect() {
        shouldReconnect = false
        handler.removeCallbacksAndMessages(null)
        closeGatt()
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    private fun closeGatt() {
        try { gatt?.disconnect() } catch (_: Exception) { }
        try { gatt?.close() } catch (_: Exception) { }
        gatt = null
        commandCharacteristic = null
        eventCharacteristic = null
        writeQueue.clear()
        writeInFlight = false
        servicesReady = false
        notificationReady = false
        negotiatedMtu = 23
        inFlightBytes = null
        authRetryCount = 0
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                _connectionState.value = ConnectionState.CONNECTED
                reconnectDelay = 1500L
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                commandCharacteristic = null
                eventCharacteristic = null
                _connectionState.value = if (shouldReconnect) ConnectionState.RECONNECTING else ConnectionState.DISCONNECTED
                if (shouldReconnect) scheduleReconnect()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            Log.d(TAG, "Negotiated MTU=$negotiatedMtu status=$status")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = g.getService(SERVICE_UUID) ?: run {
                Log.e(TAG, "Protocol v2 service missing")
                disconnect()
                return
            }
            commandCharacteristic = service.getCharacteristic(COMMAND_UUID)
            eventCharacteristic = service.getCharacteristic(EVENT_UUID)
            if (commandCharacteristic == null || eventCharacteristic == null) {
                Log.e(TAG, "Protocol v2 characteristics missing")
                disconnect()
                return
            }
            servicesReady = true
            enableEvents(g, eventCharacteristic!!)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Notification subscription failed: $status")
                return
            }
            notificationReady = true
            sendFrame(ProtocolV2.emptyRequest(ProtocolV2.CAPS_REQUEST))
            sendFrame(ProtocolV2.emptyRequest(ProtocolV2.STATUS_REQUEST))
            pumpWrites()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            synchronized(this@BleManager) {
                val completed = inFlightBytes
                writeInFlight = false
                inFlightBytes = null
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    authRetryCount = 0
                    pumpWrites()
                    return
                }
                Log.w(TAG, "BLE write failed: $status")
                // Encrypted characteristics may first return ATT authentication/encryption errors
                // while Android starts the system bonding flow. Retry the same frame after pairing.
                if ((status == 5 || status == 15) && completed != null && authRetryCount < 3) {
                    authRetryCount++
                    writeQueue.addFirst(completed)
                    handler.postDelayed({ pumpWrites() }, 1500)
                    return
                }
                authRetryCount = 0
                pumpWrites()
            }
        }

        @Deprecated("Deprecated by Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleNotification(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            handleNotification(value)
        }
    }

    private fun enableEvents(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(CCCD_UUID) ?: run {
            Log.e(TAG, "Events characteristic has no CCCD descriptor")
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!g.writeDescriptor(descriptor)) Log.e(TAG, "Could not queue notification subscription")
    }

    private fun handleNotification(bytes: ByteArray) {
        val parsed = ProtocolV2.parseFrame(bytes) ?: run {
            Log.w(TAG, "Discarded malformed BLE event frame")
            return
        }
        when (parsed.first) {
            ProtocolV2.CAPS -> ProtocolV2.parseCaps(parsed.second)?.let {
                _deviceName.value = it.first
                _candidates.value = it.second
            }
            ProtocolV2.STATUS_MSG ->
                ProtocolV2.parseStatus(parsed.second)?.let { _deviceStates.value = it }
            ProtocolV2.UPDATE ->
                ProtocolV2.parseStatus(parsed.second)?.let { updates ->
                    val merged = _deviceStates.value.associateBy { it.kind to it.id }.toMutableMap()
                    updates.forEach { merged[it.kind to it.id] = it }
                    _deviceStates.value = merged.values.toList()
                }
            ProtocolV2.WIFI_STATUS -> {
                // Firmware status extension: [state:u8][ssidLength:u8][ssid bytes][ipLength:u8][ip bytes]
                val p = parsed.second
                if (p.isNotEmpty()) {
                    _udpToken.value = ""
                    _wifiDeviceMac.value = ""
                    val state = p[0].toInt() and 0xFF
                    val label = when (state) { 0 -> "Disconnected"; 1 -> "Connecting"; 2 -> "Connected"; 3 -> "Saved, reconnecting"; else -> "Unknown" }
                    _wifiStatus.value = if (p.size >= 2) {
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
                                    if (tokenEnd < p.size) {
                                        val macLen = p[tokenEnd].toInt() and 0xFF
                                        val macEnd = tokenEnd + 1 + macLen
                                        if (macLen in 12..17 && macEnd <= p.size) {
                                            val mac = p.copyOfRange(tokenEnd + 1, macEnd).toString(Charsets.UTF_8)
                                            if (mac.matches(Regex("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$"))) _wifiDeviceMac.value = mac.uppercase()
                                        }
                                    }
                                }
                            }
                            listOf(label, ssid, ip, _wifiDeviceMac.value).filter { it.isNotBlank() }.joinToString(" • ")
                        } else label
                    } else label
                }
            }
        }
    }

    private fun scheduleReconnect() {
        val delay = reconnectDelay
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(30000L)
        handler.postDelayed({
            val device = lastDevice ?: return@postDelayed
            if (shouldReconnect && _connectionState.value == ConnectionState.RECONNECTING) {
                closeGatt()
                _connectionState.value = ConnectionState.CONNECTING
                gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                } else device.connectGatt(context, false, gattCallback)
            }
        }, delay)
    }

    fun encodeCommand(command: String): ByteArray? {
        return when {
            command.startsWith("POWER:") -> {
                rgbPower = command.substringAfter(':').toIntOrNull() != 0
                ProtocolV2.rgbSet(activeRgbId, rgbRed, rgbGreen, rgbBlue, rgbBrightness, rgbPower)
            }
            command.startsWith("BRIGHT:") -> {
                rgbBrightness = command.substringAfter(':').toIntOrNull()?.coerceIn(0, 255) ?: return null
                ProtocolV2.rgbSet(activeRgbId, rgbRed, rgbGreen, rgbBlue, rgbBrightness, rgbPower)
            }
            command.startsWith("COLOR:") -> {
                val c = command.substringAfter(':').split(',').mapNotNull { it.toIntOrNull() }
                if (c.size != 3) return null
                rgbRed = c[0].coerceIn(0, 255)
                rgbGreen = c[1].coerceIn(0, 255)
                rgbBlue = c[2].coerceIn(0, 255)
                rgbPower = true
                ProtocolV2.rgbSet(activeRgbId, rgbRed, rgbGreen, rgbBlue, rgbBrightness, true)
            }
            command.startsWith("EFFECT:") -> {
                val uiEffect = command.substringAfter(':').toIntOrNull() ?: return null
                val firmwareEffect = when (uiEffect) { 1 -> 0; 2 -> 1; 3 -> 2; 4 -> 4; else -> return null }
                ProtocolV2.effectSet(activeRgbId, firmwareEffect, 128)
            }
            command.startsWith("RELAY:") -> {
                val relayId = _candidates.value.firstOrNull { it.kind == ProtocolV2.SWITCH_KIND }?.id ?: 2
                ProtocolV2.switchSet(relayId, command.substringAfter(':').toIntOrNull() != 0)
            }
            else -> null
        }
    }

    fun writeCommand(command: String): Boolean {
        val packet = encodeCommand(command) ?: return false
        return sendFrame(packet, command)
    }

    fun selectRgbCandidate(id: Int, knownCandidates: List<ProtocolV2.Candidate> = _candidates.value): Boolean {
        val valid = knownCandidates.any { it.kind == ProtocolV2.RGB_KIND && it.id == id }
        if (valid) activeRgbId = id
        return valid
    }

    fun encodeRelay(
        on: Boolean,
        knownCandidates: List<ProtocolV2.Candidate> = _candidates.value
    ): ByteArray {
        val relayId = knownCandidates.firstOrNull { it.kind == ProtocolV2.SWITCH_KIND }?.id ?: 2
        return ProtocolV2.switchSet(relayId, on)
    }

    fun sendRawFrame(bytes: ByteArray, label: String = "Protocol v2 frame"): Boolean =
        sendFrame(bytes, label)

    fun setRelay(on: Boolean) = sendFrame(encodeRelay(on), "RELAY:${if (on) 1 else 0}")

    fun configureWifi(ssid: String, password: String): Boolean = try {
        sendFrame(ProtocolV2.wifiConfig(ssid, password), "Wi-Fi credentials sent")
    } catch (e: IllegalArgumentException) {
        Log.e(TAG, "Invalid Wi-Fi credentials", e)
        false
    }

    fun clearWifiCredentials(): Boolean = sendFrame(
        ProtocolV2.frame(ProtocolV2.WIFI_CLEAR), "Clear saved Wi-Fi"
    )

    @Synchronized
    private fun sendFrame(bytes: ByteArray, label: String = "Protocol v2 frame"): Boolean {
        if (gatt == null || commandCharacteristic == null || !servicesReady) return false
        if (bytes.size > negotiatedMtu - 3) return false
        writeQueue.addLast(bytes.copyOf())
        _lastCommand.value = label
        pumpWrites()
        return true
    }

    @Synchronized
    private fun pumpWrites() {
        val g = gatt ?: return
        val characteristic = commandCharacteristic ?: return
        if (!servicesReady || !notificationReady || writeInFlight || writeQueue.isEmpty()) return
        val next = writeQueue.removeFirst()
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        characteristic.value = next
        inFlightBytes = next
        writeInFlight = true
        if (!g.writeCharacteristic(characteristic)) {
            writeInFlight = false
            inFlightBytes = null
            writeQueue.addFirst(next)
            Log.w(TAG, "GATT write queue rejected; retrying shortly")
            handler.postDelayed({ pumpWrites() }, 100)
        }
    }
}
