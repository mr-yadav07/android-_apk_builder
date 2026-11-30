package com.example.esp32rgb

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.example.esp32rgb.ui.screens.MainAppLayout
import com.example.esp32rgb.ui.theme.ESP32RGBControllerTheme

class MainActivity : ComponentActivity() {

    private lateinit var bleManager: BleManager
    private lateinit var udpDiscoveryManager: UdpDiscoveryManager
    private lateinit var mqttRemoteManager: MqttRemoteManager

    // Permission state tracker
    private var permissionsGranted by mutableStateOf(false)

    // Android 12+ (API 31+) permissions
    private val api31Permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )

    // Legacy permissions for scanner below Android 12
    private val legacyPermissions = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION
    )

    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            api31Permissions
        } else {
            legacyPermissions
        }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        permissionsGranted = allGranted
        if (!allGranted) {
            Toast.makeText(this, "BLE scanning requires disabled permissions.", Toast.LENGTH_LONG).show()
        }
    }

    private val bluetoothEnableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Handled in UI layer checking adapter.isEnabled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bleManager = BleManager(applicationContext)
        udpDiscoveryManager = UdpDiscoveryManager(applicationContext)
        mqttRemoteManager = MqttRemoteManager()
        udpDiscoveryManager.start()
        checkPermissions()

        setContent {
            ESP32RGBControllerTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val connectionState by bleManager.connectionState.collectAsState()
                    val scannedDevices by bleManager.scannedDevices.collectAsState()
                    val isScanning by bleManager.isScanning.collectAsState()
                    val lastCommand by bleManager.lastCommand.collectAsState()
                    val bleWifiStatus by bleManager.wifiStatus.collectAsState()
                    val mqttWifiStatus by mqttRemoteManager.wifiStatus.collectAsState()
                    val bleUdpToken by bleManager.udpToken.collectAsState()
                    val mqttUdpToken by mqttRemoteManager.udpToken.collectAsState()
                    val bleMac by bleManager.deviceMac.collectAsState()
                    val mqttMac by mqttRemoteManager.deviceMac.collectAsState()
                    val bleWifiMac by bleManager.wifiDeviceMac.collectAsState()
                    val mqttWifiMac by mqttRemoteManager.wifiDeviceMac.collectAsState()
                    val udpWifiMac by udpDiscoveryManager.wifiDeviceMac.collectAsState()
                    val udpDevices by udpDiscoveryManager.devices.collectAsState()
                    val localNetworkStatus = udpDevices.joinToString { it.ip + " (" + it.mac + ")" }
                    val mqttStatus by mqttRemoteManager.status.collectAsState()
                    val bleCandidates by bleManager.candidates.collectAsState()
                    val mqttCandidates by mqttRemoteManager.candidates.collectAsState()
                    val bleStates by bleManager.deviceStates.collectAsState()
                    val mqttStates by mqttRemoteManager.deviceStates.collectAsState()
                    val udpCandidates by udpDiscoveryManager.candidates.collectAsState()
                    val udpStates by udpDiscoveryManager.deviceStates.collectAsState()
                    val udpWifiStatus by udpDiscoveryManager.wifiStatus.collectAsState()
                    val bleActive = bleManager.connectionState.value != ConnectionState.DISCONNECTED
                    val mqttActive = mqttStatus.startsWith("Broker connected") || mqttStatus.startsWith("Connecting")
                    val candidates = when {
                        bleActive -> bleCandidates
                        mqttActive -> mqttCandidates
                        else -> udpCandidates.ifEmpty { bleCandidates.ifEmpty { mqttCandidates } }
                    }
                    val deviceStates = when {
                        bleActive -> bleStates
                        mqttActive -> mqttStates
                        else -> udpStates.ifEmpty { bleStates.ifEmpty { mqttStates } }
                    }
                    val wifiStatus = when {
                        bleActive -> bleWifiStatus
                        mqttActive -> mqttWifiStatus
                        else -> when {
                            udpWifiStatus != "Unknown" -> udpWifiStatus
                            bleWifiStatus != "Not configured" -> bleWifiStatus
                            else -> mqttWifiStatus
                        }
                    }
                    val activeMac = when {
                        bleActive -> bleWifiMac.ifBlank { bleMac }
                        mqttActive -> mqttWifiMac.ifBlank { mqttMac }
                        else -> udpWifiMac.ifBlank { mqttWifiMac.ifBlank { bleWifiMac.ifBlank { bleMac.ifBlank { udpDevices.singleOrNull()?.mac ?: "" } } } }
                    }
                    val udpToken = when {
                        bleActive -> bleUdpToken
                        mqttActive -> mqttUdpToken
                        else -> bleUdpToken.ifBlank { mqttUdpToken }
                    }
                    val localUdpReady = activeMac.isNotBlank() && udpToken.isNotBlank() &&
                        udpDevices.any { it.mac.equals(activeMac, ignoreCase = true) }

                    LaunchedEffect(localUdpReady, activeMac, udpToken) {
                        if (localUdpReady) {
                            udpDiscoveryManager.sendCommand(activeMac, udpToken, ProtocolV2.emptyRequest(ProtocolV2.CAPS_REQUEST))
                            delay(100)
                            udpDiscoveryManager.sendCommand(activeMac, udpToken, ProtocolV2.emptyRequest(ProtocolV2.STATUS_REQUEST))
                        }
                    }

                    MainAppLayout(
                        connectionState = connectionState,
                        scannedDevices = scannedDevices,
                        isScanning = isScanning,
                        lastCommand = lastCommand,
                        wifiStatus = wifiStatus,
                        localNetworkStatus = localNetworkStatus,
                        localUdpReady = localUdpReady,
                        mqttStatus = mqttStatus,
                        candidates = candidates,
                        deviceStates = deviceStates,
                        permissionsGranted = permissionsGranted,
                        bluetoothEnabled = isBluetoothEnabled(),
                        onRequestPermissions = { requestPermissions() },
                        onEnableBluetooth = { enableBluetooth() },
                        onStartScan = { bleManager.startScanning() },
                        onStopScan = { bleManager.stopScanning() },
                        onConnect = { device -> bleManager.connect(device) },
                        onDisconnect = { bleManager.disconnect() },
                        onConfigureWifi = { ssid, password ->
                            if (!bleManager.configureWifi(ssid, password)) Toast.makeText(this, "Wi-Fi provisioning write failed", Toast.LENGTH_SHORT).show()
                        },
                        onClearWifi = { bleManager.clearWifiCredentials() },
                        onSetRelay = { on ->
                            val frame = bleManager.encodeRelay(on, candidates)
                            val bleSent = bleManager.connectionState.value == ConnectionState.CONNECTED &&
                                bleManager.sendRawFrame(frame, if (on) "RELAY:1" else "RELAY:0")
                            val udpSent = !bleSent && activeMac.isNotBlank() &&
                                udpDiscoveryManager.sendCommand(activeMac, udpToken, frame)
                            val mqttSent = if (!bleSent && !udpSent) mqttRemoteManager.publishCommand(frame) else false
                            if (!bleSent && !udpSent && !mqttSent) Toast.makeText(this, "No BLE, local UDP or MQTT connection", Toast.LENGTH_SHORT).show()
                        },
                        onWriteCommand = { cmd ->
                            val frame = bleManager.encodeCommand(cmd)
                            val bleSent = frame != null && bleManager.connectionState.value == ConnectionState.CONNECTED &&
                                bleManager.sendRawFrame(frame, cmd)
                            val udpSent = !bleSent && frame != null && activeMac.isNotBlank() &&
                                udpDiscoveryManager.sendCommand(activeMac, udpToken, frame)
                            val mqttSent = if (!bleSent && !udpSent && frame != null) mqttRemoteManager.publishCommand(frame) else false
                            if (!bleSent && !udpSent && !mqttSent) Toast.makeText(this, "No BLE, local UDP or MQTT connection", Toast.LENGTH_SHORT).show()
                        },
                        onConnectMqtt = { host, port, username, password, mac ->
                            if (!mqttRemoteManager.connect(host, port, username, password, mac)) {
                                Toast.makeText(this, "MQTT settings invalid", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDisconnectMqtt = { mqttRemoteManager.disconnect() },
                        onSelectRgb = { id -> bleManager.selectRgbCandidate(id, candidates) },
                        onOpenSettings = { openAppSettings() }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (::udpDiscoveryManager.isInitialized) udpDiscoveryManager.stop()
        if (::bleManager.isInitialized) bleManager.disconnect()
        if (::mqttRemoteManager.isInitialized) mqttRemoteManager.disconnect()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        checkPermissions()
    }

    private fun checkPermissions() {
        permissionsGranted = requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermissions() {
        permissionLauncher.launch(requiredPermissions)
    }

    private fun isBluetoothEnabled(): Boolean {
        return try {
            val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
            bluetoothManager.adapter?.isEnabled ?: false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun enableBluetooth() {
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
        val adapter = bluetoothManager.adapter
        if (adapter != null && !adapter.isEnabled) {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            bluetoothEnableLauncher.launch(intent)
        }
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }
}
