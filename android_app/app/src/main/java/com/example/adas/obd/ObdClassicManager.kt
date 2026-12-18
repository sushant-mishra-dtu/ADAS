package com.example.adas.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

/**
 * ELM327 over classic Bluetooth (serial port profile), the kind used by most
 * low-cost "ELM327 mini" adapters.
 *
 * Classic adapters need pairing, so this uses one the user has already paired in
 * the phone's Bluetooth settings (PIN 1234 or 0000) and never scans. See
 * [pairedAdapter].
 */
@SuppressLint("MissingPermission") // gated by [canConnect]; the UI requests the runtime grants
class ObdClassicManager(
    context: Context,
    private val slowDataWanted: () -> Boolean
) : TelemetrySource {

    private val appContext = context.applicationContext

    private val _connectionState = MutableStateFlow(ObdConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ObdConnectionState> = _connectionState.asStateFlow()

    private val _telemetry = MutableStateFlow(VehicleTelemetry())
    override val telemetry: StateFlow<VehicleTelemetry> = _telemetry.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var scope: CoroutineScope? = null
    @Volatile private var socket: BluetoothSocket? = null

    override fun start() {
        if (scope != null) return
        _lastError.value = null
        val device = pairedAdapter(appContext)
        if (device == null) {
            fail("No paired adapter found")
            return
        }
        // Connecting, reading and writing all block, so everything runs on the IO dispatcher.
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        _connectionState.value = ObdConnectionState.CONNECTING
        s.launch {
            val open = connect(device)
            if (open == null) {
                if (isActive) fail("Could not reach ${device.name}. Check that it is plugged in and the ignition is on.")
                return@launch
            }
            _connectionState.value = ObdConnectionState.INITIALIZING
            val output = open.outputStream
            val link = Elm327Link { output.write(it); output.flush() }
            launch {
                readUntilClosed(open, link)
                if (isActive) fail("Adapter disconnected")
            }
            try {
                if (!runElm327Session(link, listener, slowDataWanted, SystemClock::elapsedRealtime)) {
                    fail("The adapter does not answer. Unplug it and plug it in again.")
                }
            } catch (e: IOException) {
                if (isActive) fail("Adapter disconnected")
            }
        }
    }

    override fun stop() {
        scope?.cancel()
        scope = null
        closeSocket() // also ends a blocked connect() or read()
        _telemetry.value = VehicleTelemetry()
        _connectionState.value = ObdConnectionState.DISCONNECTED
    }

    private suspend fun connect(device: BluetoothDevice): BluetoothSocket? {
        // Clones differ in what they accept: the standard secure channel, an unauthenticated one, or only
        // RFCOMM channel 1 because their service record is missing. The last has no public API.
        val ways = listOf<() -> BluetoothSocket?>(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            {
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(device, 1) as? BluetoothSocket
            },
        )
        for ((i, open) in ways.withIndex()) {
            kotlin.coroutines.coroutineContext.ensureActive()
            try {
                val candidate = open() ?: continue
                socket = candidate
                candidate.connect()
                return candidate
            } catch (e: Exception) {
                Log.w(TAG, "connect way ${i + 1} failed: ${e.message}")
                closeSocket()
            }
        }
        return null
    }

    private fun readUntilClosed(open: BluetoothSocket, link: Elm327Link) {
        val buffer = ByteArray(256)
        try {
            val input = open.inputStream
            while (true) {
                val n = input.read(buffer)
                if (n < 0) return
                link.onBytes(buffer, n)
            }
        } catch (e: IOException) {
            Log.d(TAG, "read ended: ${e.message}")
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null
    }

    private val listener = object : Elm327Listener {
        override fun onCarConnected() {
            _lastError.value = null
            _connectionState.value = ObdConnectionState.CONNECTED
        }

        override fun onWaitingForCar() {
            _lastError.value = WAITING_FOR_CAR
            _connectionState.value = ObdConnectionState.INITIALIZING
        }

        override fun onTelemetry(transform: (VehicleTelemetry) -> VehicleTelemetry) {
            _telemetry.value = transform(_telemetry.value).copy(updatedAtMs = System.currentTimeMillis())
        }
    }

    private fun fail(reason: String) {
        Log.w(TAG, "OBD error: $reason")
        stop()
        _lastError.value = reason
        _connectionState.value = ObdConnectionState.ERROR
    }

    companion object {
        private const val TAG = "ObdClassicManager"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        private fun canConnect(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

        /** A paired classic (or dual-mode) device with an ELM327-like name, or null. */
        @SuppressLint("MissingPermission")
        fun pairedAdapter(context: Context): BluetoothDevice? {
            if (!canConnect(context)) return null
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            return adapter?.bondedDevices?.firstOrNull {
                it.type != BluetoothDevice.DEVICE_TYPE_LE && isElm327Name(it.name)
            }
        }
    }
}
