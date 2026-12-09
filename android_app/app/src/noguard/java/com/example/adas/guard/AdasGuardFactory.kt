package com.example.adas.guard

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Build without the ADAS-Guard checkout: no guard, the app behaves as before. */
@Suppress("UNUSED_PARAMETER")
fun createAdasGuard(app: Application, scope: CoroutineScope, doerAlive: () -> Boolean): AdasGuard = NoGuard

private object NoGuard : AdasGuard {
    override val available = false
    override val mode: StateFlow<GuardMode> = MutableStateFlow(GuardMode.OFF).asStateFlow()
    override val verdict: StateFlow<GuardVerdict> = MutableStateFlow(GuardVerdict.Off).asStateFlow()
    override fun setMode(mode: GuardMode) = Unit
    override fun stop() = Unit

    @Composable
    override fun HudChip(modifier: Modifier) = Unit

    @Composable
    override fun Console(onClose: () -> Unit) = Unit
}
