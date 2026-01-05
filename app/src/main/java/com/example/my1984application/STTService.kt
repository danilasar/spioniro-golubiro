package com.example.my1984application

import android.Manifest
import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat

class STTService : Service() {
    private lateinit var recorder: STTRecorder
    private lateinit var writer: STTWriter
    private lateinit var watchdog: STTWatchdog
    private val handler = Handler(Looper.getMainLooper())

    @RequiresPermission(allOf = [Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION])
    override fun onCreate() {
        super.onCreate()
        writer = STTWriter(this)

        recorder = STTRecorder(this,
            onResult = { audioData ->
                // При сохранении writer сам подтянет GPS и проверит адреса
                writer.saveAudioToFile(audioData)
            },
            onSilenceFallback = {
                // Переходим в режим энергосбережения (Watchdog) быстрее
                startWatchdogMode()
            }
        )

        watchdog = STTWatchdog(this) {
            startRecordingMode()
        }

        startForegroundNotification()
        recorder.init()
        startRecordingMode()
    }

    private fun startRecordingMode() {
        Log.d("STTService", ">>> Режим ЗАПИСИ: активный захват PCM")
        watchdog.stop()
        handler.postDelayed({
            recorder.startListening()
        }, 500) // Даём железу чуть больше времени на переключение
    }

    private fun startWatchdogMode() {
        Log.d("STTService", ">>> Режим ТИШИНЫ: запускаю сторожа")
        recorder.stopCurrent()
        watchdog.startWatching()
    }


    private fun startForegroundNotification() {
        val channelId = "STT_CHANNEL"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channelId, "Recording", NotificationManager.IMPORTANCE_LOW))

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("1984")
            .setContentText("Мониторинг активен (ожидание голоса)")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(1, notification)
    }

    override fun onDestroy() {
        watchdog.stop()
        recorder.destroy()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

}