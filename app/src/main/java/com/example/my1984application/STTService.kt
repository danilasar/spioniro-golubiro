package com.example.my1984application

import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat

class STTService : Service() {
    private lateinit var recorder: STTRecorder
    private lateinit var writer: STTWriter
    private lateinit var watchdog: STTWatchdog
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        writer = STTWriter(this)

        // 1. Инициализируем Recorder.
        // Если он замолкает (onSilenceFallback), включаем сторожа через наш метод.
        recorder = STTRecorder(this,
            onResult = { text -> writer.appendText(text) },
            onSilenceFallback = { handler.postDelayed({ startWatchdogMode() }, 30000) }
        )

        // 2. Инициализируем Сторожа.
        // Если он слышит звук, переходим в режим записи через наш метод.
        watchdog = STTWatchdog(this) {
            startRecordingMode()
        }

        startForegroundNotification()
        recorder.init()

        startRecordingMode()

        scheduleAutoSave()
    }

    // Режим "Тяжелый": Распознавание речи
    private fun startRecordingMode() {
        Log.d("STT", ">>> Переход в режим ЗАПИСИ: останавливаю сторожа")
        watchdog.stop()

        // Пауза 300мс нужна, чтобы Hardware успел освободить микрофон для SpeechRecognizer
        handler.postDelayed({
            recorder.startListening()
        }, 300)
    }

    // Режим "Легкий": Мониторинг шума (Экономия батареи)
    private fun startWatchdogMode() {
        Log.d("STT", ">>> Переход в режим ТИШИНЫ: запускаю сторожа")
        // Recorder уже сам остановился (вызвав ошибку тишины),
        // но на всякий случай можно вызвать метод сброса внутри него
        watchdog.startWatching()
    }

    private fun scheduleAutoSave() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                writer.saveBufferToFile()
                handler.postDelayed(this, 5 * 60 * 1000L)
            }
        }, 5 * 60 * 1000L)
    }

    private fun startForegroundNotification() {
        val channelId = "STT_CHANNEL"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channelId, "Recording", NotificationManager.IMPORTANCE_LOW))

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("1984")
            .setContentText("Мониторинг активен (Ожидание голоса)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(1, notification)
    }

    override fun onDestroy() {
        watchdog.stop()
        recorder.destroy()
        writer.saveBufferToFile()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}