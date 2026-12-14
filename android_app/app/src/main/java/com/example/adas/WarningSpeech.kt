package com.example.adas

import android.content.Context
import android.media.AudioAttributes
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.adas.AdasViewModel.AlertLevel
import com.example.adas.lane.DepartureSide
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** One engine per resumed camera session. Never queue old frames during TTS startup. */
internal suspend fun playWarnings(context: Context, model: AdasViewModel) = coroutineScope {
    val resumedAt = SystemClock.elapsedRealtime()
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
        // The board can withdraw trust even when detection frames stop arriving.
        launch {
            model.alertState.collect { alert ->
                if (alert.level == AlertLevel.UNAVAILABLE) speaker.stop()
            }
        }
        model.warningFrames.collect {
            val warning = spokenWarning(
                model.alertState.value.level,
                model.collisionAssessment.value.primary?.label,
                if (model.lastLaneUpdateMs >= resumedAt) model.laneState.value.departure else DepartureSide.NONE,
                model.dmsState.value.warning,
                model.isDmsSimulated.value
            )
            if (cadence.shouldSpeak(warning, SystemClock.elapsedRealtime()) && warning != null) {
                val result = speaker.speak(warning.text, TextToSpeech.QUEUE_FLUSH, null, "adas-warning")
                if (result == TextToSpeech.ERROR) Log.w("WarningSpeech", "Speech request failed")
            }
        }
    } finally {
        speaker.stop()
        speaker.shutdown()
    }
}
