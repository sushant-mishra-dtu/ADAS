package com.example.adas.obd

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What a Bluetooth source publishes. Its callbacks and its polling run on other threads and can still
 * arrive after their connection was closed. So each connection writes through its own [Session], and
 * only the latest one is heard: a lost adapter stays lost and its old values stay gone.
 */
internal class ObdSourceState {
    private val _connectionState = MutableStateFlow(ObdConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ObdConnectionState> = _connectionState.asStateFlow()

    private val _telemetry = MutableStateFlow(VehicleTelemetry())
    val telemetry: StateFlow<VehicleTelemetry> = _telemetry.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var current: Session? = null

    /** Starts a connection; every earlier one falls silent. */
    @Synchronized fun begin(): Session {
        _lastError.value = null
        return Session().also { current = it }
    }

    /** Ends the running connection, if any, and clears its values. */
    @Synchronized fun end() = close(ObdConnectionState.DISCONNECTED)

    private fun close(state: ObdConnectionState) {
        current = null
        _telemetry.value = VehicleTelemetry()
        _connectionState.value = state
    }

    inner class Session : Elm327Listener {
        val isCurrent: Boolean get() = synchronized(this@ObdSourceState) { current === this }

        private fun ifCurrent(change: () -> Unit) = synchronized(this@ObdSourceState) {
            if (current === this) change()
        }

        fun enter(state: ObdConnectionState) = ifCurrent { _connectionState.value = state }

        fun fail(reason: String) = ifCurrent {
            _lastError.value = reason
            close(ObdConnectionState.ERROR)
        }

        override fun onCarConnected() = ifCurrent {
            _lastError.value = null
            _connectionState.value = ObdConnectionState.CONNECTED
        }

        override fun onWaitingForCar() = ifCurrent {
            _lastError.value = WAITING_FOR_CAR
            _connectionState.value = ObdConnectionState.INITIALIZING
        }

        override fun onTelemetry(transform: (VehicleTelemetry) -> VehicleTelemetry) = ifCurrent {
            _telemetry.value = transform(_telemetry.value).copy(updatedAtMs = System.currentTimeMillis())
        }
    }
}
