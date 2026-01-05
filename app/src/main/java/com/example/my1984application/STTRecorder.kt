package com.example.my1984application

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

class STTRecorder(
    private val context: Context,
    private val onResult: (String) -> Unit,
    private val onSilenceFallback: () -> Unit
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var error7Counter = 0
    private var deepError7Counter = 0
    private var isAfterShortSleep = false

    private val restartRunnable = Runnable { startListening() }

    fun init() {
        if (speechRecognizer != null) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(createListener())
        }
    }

    // Метод для принудительной остановки извне (из Сервиса)
    fun stopCurrent() {
        handler.removeCallbacks(restartRunnable)
        speechRecognizer?.stopListening()
    }

    fun startListening() {
        // Очищаем старые задачи перед новым стартом
        handler.removeCallbacks(restartRunnable)

        if (isMicrophoneBusy()) {
            Log.d("STT", "Микрофон занят. Ждем 10 сек...")
            scheduleNextStart(10000)
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }

        try {
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            scheduleNextStart(5000)
        }
    }

    private fun isMicrophoneBusy(): Boolean {
        if (audioManager.mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioManager.activeRecordingConfigurations.isNotEmpty()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager.activePlaybackConfigurations.isNotEmpty()) return true
        if (audioManager.isMusicActive) return true
        return false
    }

    private fun scheduleNextStart(ms: Long) {
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, ms)
    }

    private fun createListener() = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) {
            Log.d("STT", "Recognizer: Слушаю...")
        }

        override fun onRmsChanged(rmsdB: Float) {}

        override fun onResults(results: Bundle?) {
            resetSilenceCounters()
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let {
                Log.d("STTRecorder", "Зафиксирован текст: $it")
                onResult(it)
            }
            // Голос есть — продолжаем слушать активно
            scheduleNextStart(1000)
        }

        override fun onError(error: Int) {
            Log.d("STT", "Ошибка: $error (Streak: $error7Counter)")
            var shouldScheduleNext = true

            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                error7Counter++
                if (isAfterShortSleep) deepError7Counter++

                when {
                    // ЕСЛИ ТИШИНА ЗАТЯНУЛАСЬ
                    isAfterShortSleep && deepError7Counter >= 3 -> {
                        Log.d("STT", "Переход на Акустический затвор")
                        resetSilenceCounters()
                        shouldScheduleNext = false
                        onSilenceFallback() // Включаем Сторожа
                    }
                    error7Counter >= 3 && !isAfterShortSleep -> {
                        isAfterShortSleep = true
                        scheduleNextStart(30000) // Небольшая пауза перед последней попыткой
                    }
                    else -> scheduleNextStart(2000)
                }
            } else {
                // Другие ошибки (8, 9 и т.д.)
                val delay = if (error == 8 || error == 9) 10000L else 2000L
                resetSilenceCounters()
                scheduleNextStart(delay)
            }
        }

        private fun resetSilenceCounters() {
            error7Counter = 0
            deepError7Counter = 0
            isAfterShortSleep = false
        }

        override fun onBeginningOfSpeech() {}
        override fun onEndOfSpeech() {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(p: Bundle?) {}
        override fun onEvent(eventType: Int, p: Bundle?) {}
    }

    fun destroy() {
        stopCurrent()
        speechRecognizer?.destroy()
        speechRecognizer = null
    }
}