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
import kotlinx.coroutines.flow.StateFlow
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

    private val state = ObdSourceState()
    override val connectionState: StateFlow<ObdConnectionState> = state.connectionState
    override val telemetry: StateFlow<VehicleTelemetry> = state.telemetry
    override val lastError: StateFlow<String?> = state.lastError

    private var scope: CoroutineScope? = null
    @Volatile private var socket: BluetoothSocket? = null

    @Synchronized override fun start() {
        if (scope != null) return
        val session = state.begin()
        val device = pairedAdapter(appContext)
        if (device == null) {
            fail(session, "No paired adapter found")
            return
        }
        // Connecting, reading and writing all block, so everything runs on the IO dispatcher.
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        session.enter(ObdConnectionState.CONNECTING)
        s.launch {
            val open = connect(device, session)
            if (open == null) {
                fail(session, "Could not reach ${device.name}. Check that it is plugged in and the ignition is on.")
                return@launch
            }
            session.enter(ObdConnectionState.INITIALIZING)
            val output = open.outputStream
            val link = Elm327Link { output.write(it); output.flush() }
            launch {
                readUntilClosed(open, link)
                fail(session, "Adapter disconnected")
            }
            try {
                if (!runElm327Session(link, session, slowDataWanted, SystemClock::elapsedRealtime)) {
                    fail(session, "The adapter does not answer. Unplug it and plug it in again.")
                }
            } catch (e: IOException) {
                fail(session, "Adapter disconnected")
            }
        }
    }

    @Synchronized override fun stop() {
        state.end()
        release()
    }

    private fun release() {
        scope?.cancel()
        scope = null
        closeSocket() // also ends a blocked connect() or read()
    }

    private suspend fun connect(device: BluetoothDevice, session: ObdSourceState.Session): BluetoothSocket? {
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
            var candidate: BluetoothSocket? = null
            try {
                candidate = open() ?: continue
                if (!adopt(candidate, session)) return null
                candidate.connect()
                return candidate
            } catch (e: Exception) {
                Log.w(TAG, "connect way ${i + 1} failed: ${e.message}")
                try { candidate?.close() } catch (_: IOException) {}
            }
        }
        return null
    }

    /** Makes [candidate] the socket that [stop] closes, unless [stop] has already run: then nobody else would. */
    @Synchronized private fun adopt(candidate: BluetoothSocket, session: ObdSourceState.Session): Boolean {
        if (session.isCurrent) socket = candidate else candidate.close()
        return session.isCurrent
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

    /** Ends [session] with an error. One that is already over changes nothing, above all not its successor. */
    @Synchronized private fun fail(session: ObdSourceState.Session, reason: String) {
        if (!session.isCurrent) return
        Log.w(TAG, "OBD error: $reason")
        session.fail(reason)
        release()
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
