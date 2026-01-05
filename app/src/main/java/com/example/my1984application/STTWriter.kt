package com.example.my1984application

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.LocationServices
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class STTWriter(private val context: Context) {
    private val buffer = StringBuilder()
    // Базовый путь до папки Стенограммы
    private val baseFolderPath = "/sdcard/FOS/Obsidian/Личное/Стенограммы/"
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)

    fun appendText(text: String) {
        buffer.append(text).append(" ")
    }

    fun saveBufferToFile() {
        val text = buffer.toString().trim()
        if (text.isEmpty()) return

        val now = Date()
        val timestamp = System.currentTimeMillis()

        // Форматируем части пути согласно запросу: yy.MM / dd / HH.mm.ss
        val folderMonth = SimpleDateFormat("yy.MM", Locale.getDefault()).format(now)
        val folderDay = SimpleDateFormat("dd", Locale.getDefault()).format(now)
        val fileName = SimpleDateFormat("HH.mm.ss", Locale.getDefault()).format(now)

        // Собираем полный путь к папке назначения
        val targetDirPath = "$baseFolderPath$folderMonth/$folderDay/"

        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            fusedLocationClient.lastLocation.addOnCompleteListener { task ->
                val loc = if (task.isSuccessful) task.result else null
                finalizeWrite(timestamp, loc, text, targetDirPath, fileName)
            }
        } else {
            finalizeWrite(timestamp, null, text, targetDirPath, fileName)
        }
    }

    private fun finalizeWrite(timestamp: Long, loc: Location?, text: String, targetDirPath: String, fileName: String) {
        try {
            // Создаем все недостающие папки в иерархии (yy.MM/dd/)
            val dir = File(targetDirPath)
            if (!dir.exists()) {
                val created = dir.mkdirs()
                Log.d("STT", "Создание папок $targetDirPath: $created")
            }

            val dateDisplay = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(timestamp))
            val locationDesc = loc?.let { "${it.latitude}, ${it.longitude}" } ?: "Нет данных"
            val fullJson = loc?.let { serializeLocation(it) } ?: JSONObject.NULL

            val content = """
                ---
                Дата и время: $dateDisplay
                Метка времени: $timestamp
                Координаты: $locationDesc
                JSON геолокации: $fullJson
                ---
                
                $text
            """.trimIndent()

            // Записываем файл в конечную папку
            val file = File(dir, "$fileName.md")
            file.writeText(content)

            buffer.setLength(0)
            Log.d("STT", "Сохранено: ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e("STT", "Ошибка записи: ${e.message}")
        }
    }

    private fun serializeLocation(loc: Location): JSONObject {
        return JSONObject().apply {
            put("latitude", loc.latitude)
            put("longitude", loc.longitude)
            put("accuracy", loc.accuracy.toDouble())
            if (Build.VERSION.SDK_INT >= 34 && loc.hasMslAltitude()) {
                put("mslAltitudeMeters", loc.mslAltitudeMeters)
            }
        }
    }
}