package com.example.adas

import android.content.Context
import android.media.AudioAttributes
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.adas.AdasViewModel.AlertLevel
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** One engine per resumed camera session. Never queue old frames during TTS startup. */
internal suspend fun playWarnings(context: Context, model: AdasViewModel) = coroutineScope {
    val initialized = CompletableDeferred<Int>()
    val speaker = TextToSpeech(context) { initialized.complete(it) }
    try {
        if (initialized.await() != TextToSpeech.SUCCESS ||
            speaker.setLanguage(Locale.ENGLISH) < TextToSpeech.LANG_AVAILABLE
        ) {
            Log.w("WarningSpeech", "English speech unavailable")
            return@coroutineScope
        }
        speaker.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        val cadence = WarningCadence()
        fun silence() {
            speaker.stop()
            cadence.reset()
        }
        // The board can withdraw trust even when detection frames stop arriving.
        launch {
            model.alertState.collect { alert ->
                if (alert.level == AlertLevel.UNAVAILABLE) silence()
            }
        }
        // A stalled or failed detector replaces the banner with "Alerts off": cut speech too.
        launch {
            model.health.collect { if (it != DetectorHealth.RUNNING) silence() }
        }
        model.warningFrames.collect {
            val warning = model.currentWarning()
            val now = SystemClock.elapsedRealtime()
            if (cadence.shouldSpeak(warning, now) && warning != null) {
                // Only the words grow. The cadence never sees this, so no warning is held back by it.
                val text = if (model.throttleStillPressed && !warning.simulated) warning.text + THROTTLE_SPEECH
                    else warning.text
                val result = speaker.speak(text, TextToSpeech.QUEUE_FLUSH, null, "adas-warning")
                if (result == TextToSpeech.ERROR) {
                    Log.w("WarningSpeech", "Speech request failed")
                    cadence.speechFailed(now)
                }
            }
        }
    } finally {
        speaker.stop()
        speaker.shutdown()
    }
}

private fun AdasViewModel.currentWarning(): SpokenWarning? {
    if (health.value != DetectorHealth.RUNNING) return null
    return spokenWarning(
        alertState.value.level,
        collisionAssessment.value.primary?.label,
        warningSpeed.value.let { shownLane(laneState.value, it.kmh, it.source == SpeedSource.SIM) }.departure,
        dmsState.value.warning,
        isDmsSimulated.value
    )
}
