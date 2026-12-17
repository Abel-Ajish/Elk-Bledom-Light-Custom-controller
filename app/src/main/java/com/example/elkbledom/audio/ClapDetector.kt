package com.example.elkbledom.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlin.math.max
import kotlin.math.sqrt

/**
 * On-device double-clap detector. Audio is analysed in memory only:
 * no recording, files, network calls or third-party services.
 */
object ClapDetector {
    @SuppressLint("MissingPermission") // Caller catches permission denial and reports it in the UI.
    fun doubleClaps(): Flow<Unit> = flow {
        val sampleRate = 16_000
        val frameSize = 1024
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBuffer > 0) { "Microphone is not available on this device." }

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuffer, frameSize * 2)
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            "Could not initialise the microphone. Check microphone permission."
        }

        val samples = ShortArray(frameSize)
        var noiseFloor = 500.0
        var lastPeakAt = 0L
        var firstClapAt = 0L
        var clapCount = 0

        try {
            recorder.startRecording()
            while (currentCoroutineContext().isActive) {
                val count = recorder.read(samples, 0, samples.size)
                if (count <= 0) continue
                var peak = 0
                var sumSquares = 0.0
                for (i in 0 until count) {
                    val value = samples[i].toInt()
                    val absolute = kotlin.math.abs(value)
                    if (absolute > peak) peak = absolute
                    sumSquares += value.toDouble() * value.toDouble()
                }
                val rms = sqrt(sumSquares / count)
                val now = SystemClock.elapsedRealtime()
                val threshold = max(5_000.0, noiseFloor * 4.2)
                if (rms < threshold * 0.55) noiseFloor = noiseFloor * 0.94 + rms * 0.06

                val transient = peak > threshold && rms > max(850.0, noiseFloor * 2.2)
                if (transient && now - lastPeakAt >= 170L) {
                    lastPeakAt = now
                    if (clapCount == 0 || now - firstClapAt > 900L) {
                        firstClapAt = now
                        clapCount = 1
                    } else {
                        clapCount = 0
                        firstClapAt = 0L
                        emit(Unit)
                    }
                } else if (clapCount > 0 && now - firstClapAt > 900L) {
                    clapCount = 0
                    firstClapAt = 0L
                }
            }
        } finally {
            try { recorder.stop() } catch (_: IllegalStateException) { }
            recorder.release()
        }
    }.flowOn(Dispatchers.IO)
}
