package ru.danilasar.spionirogolubiro

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.widget.TextView
import android.widget.ScrollView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggle: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var logTextView: TextView
    private lateinit var logScrollView: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        Log.d("1984application", "Запуск MainActivity")
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        // Инициализация View
        btnToggle = findViewById(R.id.btnToggleService)
        tvStatus = findViewById(R.id.tvStatus)
        logTextView = findViewById(R.id.logTextView)
        logScrollView = findViewById(R.id.logScrollView)

        val rootLayout: View = findViewById(R.id.main)  // Явное указание типа
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        checkPermissions()

        startLogReader()

        btnToggle.setOnClickListener {
            if (isServiceRunning(STTService::class.java)) {
                stopSTTService()
            } else {
                startSTTService()
            }
        }

        Handler(Looper.getMainLooper()).postDelayed({
            if (!isServiceRunning(STTService::class.java)) {
                startSTTService()
            }
            updateUI()
        }, 1000)
    }

    private fun startSTTService() {
        Log.d("MainActivity", "Запуск сервиса")
        val intent = Intent(this, STTService::class.java).apply {
            action = "ACTION_START"
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Ошибка запуска: ${e.message}")
        }
        updateUI()
    }

    private fun stopSTTService() {
        Log.d("MainActivity", "Остановка сервиса")
        val intent = Intent(this, STTService::class.java)
        stopService(intent)

        Handler(Looper.getMainLooper()).postDelayed({ updateUI() }, 300)
    }

    private fun startLogReader() {
        Thread {
            try {
                Runtime.getRuntime().exec("logcat -c")
                Thread.sleep(100)

                val process = Runtime.getRuntime().exec("logcat -v time *:D")
                val reader = process.inputStream.bufferedReader()

                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    line?.let { currentLine ->
                        if (currentLine.contains(packageName) ||
                            currentLine.contains("STT") ||
                            currentLine.contains("Watchdog")) {
                            updateUiWithLog(currentLine)
                        }
                    }
                }
            } catch (e: Exception) {
                updateUiWithLog("Ошибка Logcat: ${e.message}")
            }
        }.start()
    }

    private fun updateUiWithLog(line: String) {
        runOnUiThread {
            logTextView.append("$line\n")
            logScrollView.post {
                logScrollView.fullScroll(View.FOCUS_DOWN)
            }
            if (logTextView.lineCount > 500) {
                val text = logTextView.text
                logTextView.text = text.subSequence(text.length / 2, text.length)
            }
        }
    }

    private fun updateUI() {
        val isRunning = isServiceRunning(STTService::class.java)
        if (isRunning) {
            btnToggle.text = "Остановить мониторинг"
            btnToggle.setIconResource(android.R.drawable.ic_media_pause)

            tvStatus.text = "Статус: Работает"
            tvStatus.setTextColor(com.google.android.material.color.MaterialColors.getColor(tvStatus, com.google.android.material.R.attr.colorError))
        } else {
            btnToggle.text = "Запустить мониторинг"
            btnToggle.setIconResource(android.R.drawable.ic_media_play)

            tvStatus.text = "Статус: Остановлен"
            tvStatus.setTextColor(com.google.android.material.color.MaterialColors.getColor(tvStatus, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
    }

    private fun isServiceRunning(serviceClass: Class<*>): Boolean {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        for (service in manager.getRunningServices(Int.MAX_VALUE)) {
            if (serviceClass.name == service.service.className) {
                return true
            }
        }
        return false
    }

    override fun onResume() {
        super.onResume()
        updateUI()
    }

    private fun checkPermissions() {
        val permissionsList = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionsList.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            permissionsList.add(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE)
        }

        ActivityCompat.requestPermissions(this, permissionsList.toTypedArray(), 100)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                Log.e("MainActivity", "Не удалось запросить исключение батареи")
            }
        }
    }
}
