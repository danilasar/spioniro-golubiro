package com.example.my1984application

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.util.Log


class STTWatchdog(
    private val context: Context,
    private val onVoiceDetected: () -> Unit
) {
    @Volatile private var isWatching = false
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val CHECK_INTERVAL = 20000L // 20 секунд между проверками
    private val SAMPLE_DURATION = 500 // мс аудио для анализа
    private val THRESHOLD = 800

    private fun isMicrophoneBusy(): Boolean {
        if (audioManager.mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) return true
        if (audioManager.activeRecordingConfigurations.isNotEmpty()) return true
        if (audioManager.activePlaybackConfigurations.isNotEmpty()) return true
        if (audioManager.isMusicActive) return true
        return false
    }

    private val checkRunnable = object : Runnable {
        override fun run() {
            if (!isWatching) return

            // Выполняем аудио операции в фоновом потоке
            Thread {
                try {
                    if (isMicrophoneBusy()) {
                        handler.removeCallbacks(this)
                        handler.postDelayed(this, CHECK_INTERVAL)
                        return@Thread
                    }

                    val sampleRate = 8000
                    val bufferSize = (sampleRate * SAMPLE_DURATION) / 1000
                    val minBufSize = AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )

                    @SuppressLint("MissingPermission")
                    val record = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minOf(minBufSize, bufferSize * 2)
                    )

                    if (record.state != AudioRecord.STATE_INITIALIZED) {
                        record.release()
                        handler.removeCallbacks(this)
                        handler.postDelayed(this, CHECK_INTERVAL)
                        return@Thread
                    }

                    val buffer = ShortArray(bufferSize)

                    record.startRecording()
                    val read = record.read(buffer, 0, buffer.size)
                    record.stop()
                    record.release()

                    if (read > 0) {
                        val avgLevel = buffer.take(read)
                            .sumOf { kotlin.math.abs(it.toInt()) } / read

                        if (avgLevel > THRESHOLD) {
                            Log.d("STTWatchdog", "Звук пойман ($avgLevel). Пробуждение.")
                            isWatching = false
                            handler.post { onVoiceDetected() }
                            return@Thread
                        }
                    }

                    handler.removeCallbacks(this)
                    handler.postDelayed(this, CHECK_INTERVAL)

                } catch (e: Exception) {
                    Log.e("STTWatchdog", "Ошибка: ${e.message}")
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, CHECK_INTERVAL)
                }
            }.start()
        }
    }

    fun startWatching() {
        if (isWatching) return
        isWatching = true
        Log.d("STTWatchdog", "Сторож заступил на пост")
        handler.post(checkRunnable)
    }

    fun stop() {
        isWatching = false
        handler.removeCallbacks(checkRunnable)
        Log.d("STTWatchdog", "Сторож ушёл с поста")
    }
}
