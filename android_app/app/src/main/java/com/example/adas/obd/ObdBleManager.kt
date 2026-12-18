package com.example.adas.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real ELM327-over-Bluetooth-LE [TelemetrySource].
 *
 * Pipeline: scan → connect GATT → discover a write+notify characteristic pair
 * (known ELM327 layouts first, then property-based auto-discovery) → enable
 * notifications → run the ELM327 AT handshake → poll OBD-II PID 010D (speed).
 *
 * BLE allows exactly one outstanding GATT operation at a time, so all commands
 * run sequentially through one [Elm327Link]; [runElm327Session] does the polling.
 */
@SuppressLint("MissingPermission") // callers gated by [hasBtPermission]; UI requests the runtime grants
class ObdBleManager(
    context: Context,
    private val slowDataWanted: () -> Boolean
) : TelemetrySource {

    private val appContext = context.applicationContext

    private val state = ObdSourceState()
    override val connectionState: StateFlow<ObdConnectionState> = state.connectionState
    override val telemetry: StateFlow<VehicleTelemetry> = state.telemetry
    override val lastError: StateFlow<String?> = state.lastError

    private var scope: CoroutineScope? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null

    @Volatile private var link: Elm327Link? = null
    private var descriptorWritten: CompletableDeferred<Boolean>? = null

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @Synchronized override fun start() {
        if (scope != null) return
        val session = state.begin()

        if (!hasBtPermission()) {
            fail(session, "Bluetooth permission not granted")
            return
        }
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            fail(session, "Bluetooth is off")
            return
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            fail(session, "BLE not available")
            return
        }

        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s
        scanner = leScanner
        session.enter(ObdConnectionState.SCANNING)
        val callback = scanCallback(session).also { scanCallback = it }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        // No service filter: many ELM327 adapters don't advertise their service
        // UUID. Match by advertised name in the callback instead.
        leScanner.startScan(null, settings, callback)

        s.launch {
            delay(SCAN_TIMEOUT_MS)
            if (scanEnded(session)) {
                fail(session, "No adapter found. Pair a classic ELM327 in the phone's Bluetooth settings first (PIN 1234 or 0000).")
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
        stopScan()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {}
        gatt = null
        link = null
    }

    // ── Scanning ──────────────────────────────────────────────────────────────

    private fun stopScan() {
        try { scanCallback?.let { scanner?.stopScan(it) } } catch (_: Exception) {}
        scanner = null
        scanCallback = null
    }

    /** True for one caller only, the first match or the timeout: both end the scan, on different threads. */
    @Synchronized private fun scanEnded(session: ObdSourceState.Session): Boolean {
        if (!session.isCurrent || scanner == null) return false
        stopScan()
        return true
    }

    private fun scanCallback(session: ObdSourceState.Session) = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = try {
                result.device.name ?: result.scanRecord?.deviceName
            } catch (_: SecurityException) { null } ?: return
            if (!isElm327Name(name)) return
            if (!scanEnded(session)) return
            Log.d(TAG, "Found candidate adapter: $name")
            connect(result.device, session)
        }

        override fun onScanFailed(errorCode: Int) {
            fail(session, "BLE scan failed (code $errorCode)")
        }
    }

    @Synchronized private fun connect(device: BluetoothDevice, session: ObdSourceState.Session) {
        if (!session.isCurrent) return
        session.enter(ObdConnectionState.CONNECTING)
        gatt = device.connectGatt(appContext, false, gattCallback(session), BluetoothDevice.TRANSPORT_LE)
    }

    // ── GATT callbacks ────────────────────────────────────────────────────────

    private fun gattCallback(session: ObdSourceState.Session) = object : android.bluetooth.BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!session.isCurrent) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d(TAG, "GATT connected, discovering services")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail(session, "Adapter disconnected")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(session, "Service discovery failed ($status)")
                return
            }
            val pair = pickCharacteristics(g)
            if (pair == null) {
                fail(session, "No compatible ELM327 GATT service")
                return
            }
            Log.d(TAG, "Using notify=${pair.notify.uuid} write=${pair.write.uuid}")
            startSession(g, pair, session)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (session.isCurrent) descriptorWritten?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // API 33+ delivers the value directly.
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) = handleIncoming(session, value)

        // Pre-33 path.
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) = handleIncoming(session, characteristic.value)
    }

    private fun handleIncoming(session: ObdSourceState.Session, bytes: ByteArray?) {
        if (bytes != null && session.isCurrent) link?.onBytes(bytes)
    }

    // ── Session: init handshake + poll loop ───────────────────────────────────

    @Synchronized private fun startSession(g: BluetoothGatt, chars: CharPair, session: ObdSourceState.Session) {
        if (!session.isCurrent) return
        val s = scope ?: return
        s.launch {
            val elm = Elm327Link { writeToCharacteristic(g, chars.write, it) }
            link = elm
            session.enter(ObdConnectionState.INITIALIZING)
            val ready = CompletableDeferred<Boolean>()
            descriptorWritten = ready
            if (!enableNotifications(g, chars.notify)) {
                fail(session, "Could not enable notifications")
                return@launch
            }
            // Proceed even if the CCCD write isn't confirmed — some stacks notify anyway.
            withTimeoutOrNull(DESCRIPTOR_TIMEOUT_MS) { ready.await() }

            if (!runElm327Session(elm, session, slowDataWanted, SystemClock::elapsedRealtime)) {
                fail(session, "The adapter does not answer. Unplug it and plug it in again.")
            }
        }
    }

    // ── BLE write helpers (version-guarded for the API-33 signature split) ────

    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        if (!g.setCharacteristicNotification(ch, true)) return false
        val cccd = ch.getDescriptor(CCCD_UUID) ?: return false
        val value = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        return true
    }

    private fun writeToCharacteristic(g: BluetoothGatt, ch: BluetoothGattCharacteristic, data: ByteArray) {
        val writeType =
            if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, writeType)
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    // ── Characteristic selection ──────────────────────────────────────────────

    private data class CharPair(
        val notify: BluetoothGattCharacteristic,
        val write: BluetoothGattCharacteristic
    )

    private fun pickCharacteristics(g: BluetoothGatt): CharPair? {
        // 1. Known ELM327 layouts.
        for (t in KNOWN_ELM327_GATT) {
            val svc = g.getService(t.service) ?: continue
            val n = svc.getCharacteristic(t.notify)
            val w = svc.getCharacteristic(t.write)
            if (n != null && w != null && n.canNotify() && w.canWrite()) return CharPair(n, w)
        }
        // 2. Property-based fallback: a single service exposing both roles.
        for (svc in g.services) {
            val n = svc.characteristics.firstOrNull { it.canNotify() }
            val w = svc.characteristics.firstOrNull { it.canWrite() }
            if (n != null && w != null) return CharPair(n, w)
        }
        return null
    }

    private fun BluetoothGattCharacteristic.canNotify(): Boolean =
        properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
            BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0

    private fun BluetoothGattCharacteristic.canWrite(): Boolean =
        properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun hasBtPermission(): Boolean {
        fun granted(p: String) =
            ContextCompat.checkSelfPermission(appContext, p) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            granted(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    /** Ends [session] with an error. One that is already over changes nothing, above all not its successor. */
    @Synchronized private fun fail(session: ObdSourceState.Session, reason: String) {
        if (!session.isCurrent) return
        Log.w(TAG, "OBD error: $reason")
        session.fail(reason)
        release()
    }

    private companion object {
        const val TAG = "ObdBleManager"
        const val SCAN_TIMEOUT_MS = 12_000L
        const val DESCRIPTOR_TIMEOUT_MS = 3_000L
    }
}
