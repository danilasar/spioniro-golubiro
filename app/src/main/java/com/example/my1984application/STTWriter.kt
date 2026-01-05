package com.example.my1984application

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

class STTWriter(private val context: Context) {
    private val baseFolderPath = "/sdcard/Recordings/1984/"
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)


    fun saveAudioToFile(audioData: ByteArray) {
        if (audioData.isEmpty()) return

        val now = Date()
        val timestamp = System.currentTimeMillis()

        val folderMonth = SimpleDateFormat("yy.MM", Locale.getDefault()).format(now)
        val folderDay = SimpleDateFormat("dd", Locale.getDefault()).format(now)
        val fileName = SimpleDateFormat("HH.mm.ss", Locale.getDefault()).format(now)

        val targetDirPath = "$baseFolderPath$folderMonth/$folderDay/"

        val dir = File(targetDirPath)
        if (!dir.exists()) {
            val created = dir.mkdirs()
            Log.d("STTWriter", "Создание папок $targetDirPath: $created")
        }

        // 1. Подготавливаем файл для Opus (используем расширение .webm для совместимости)
        val audioFile = File(dir, "$fileName.webm")

        CoroutineScope(Dispatchers.Main).launch {
            val success = withContext(Dispatchers.IO) {
                encodeAndMuxOpusAsync(audioData, audioFile)
            }

            if (success) {
                Log.d("STTWriter", "Успешно записано в $fileName.webm")
            } else {
                // Фоллбэк на WAV
                saveAsWav(File(dir, "$fileName.wav"), audioData)
            }

            var loc: Location? = null
            if (ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                try {
                    // Ждем получения локации, не блокируя поток
                    loc = fusedLocationClient.lastLocation.await()
                } catch (e: Exception) {
                    Log.e("STTWriter", "Не удалось получить локацию: ${e.message}")
                }
            }

            // 3. Пишем JSON (теперь локация гарантированно будет внутри, если она доступна)
            try {
                val jsonFile = File(dir, "$fileName.json")
                val jsonContent = createMetadataJson(timestamp, loc, audioData.size)
                jsonFile.writeText(jsonContent.toString(2))
                Log.d("STTWriter", "Запись завершена: $fileName")
            } catch (e: Exception) {
                Log.e("STTWriter", "Ошибка записи метаданных", e)
            }
        }

    }

    suspend fun encodeAndMuxOpusAsync(pcmData: ByteArray, targetFile: File): Boolean = withContext(Dispatchers.IO) {
        val FRAME_SIZE = 1280 // 40мс для 16kHz Mono
        var isMuxerStarted = false
        var trackIndex = -1

        // Используем suspendCancellableCoroutine для ожидания завершения асинхронного процесса
        suspendCancellableCoroutine { continuation ->
            try {
                val muxer = MediaMuxer(targetFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)

                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16000, 1)
                format.setInteger(MediaFormat.KEY_BIT_RATE, 16000)

                var inputOffset = 0

                codec.setCallback(object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                        val inputBuffer = codec.getInputBuffer(index) ?: return
                        inputBuffer.clear()

                        val remaining = pcmData.size - inputOffset
                        if (remaining > 0) {
                            val sizeToCopy = minOf(FRAME_SIZE, remaining)
                            inputBuffer.put(pcmData, inputOffset, sizeToCopy)

                            val pts = (inputOffset * 1_000_000L) / (16000 * 2)
                            codec.queueInputBuffer(index, 0, sizeToCopy, pts, 0)
                            inputOffset += sizeToCopy
                        } else {
                            // Сигнализируем о конце потока
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }

                    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                        val outputBuffer = codec.getOutputBuffer(index)
                        if (outputBuffer != null && info.size > 0 && isMuxerStarted) {
                            muxer.writeSampleData(trackIndex, outputBuffer, info)
                        }
                        codec.releaseOutputBuffer(index, false)

                        // Если получили флаг конца — завершаем
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            cleanup()
                            if (continuation.isActive) continuation.resume(true)
                        }
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        trackIndex = muxer.addTrack(format)
                        muxer.start()
                        isMuxerStarted = true
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        Log.e("STTWriter", "Ошибка кодека: ${e.message}")
                        cleanup()
                        if (continuation.isActive) continuation.resume(false)
                    }

                    private fun cleanup() {
                        try {
                            codec.stop()
                            codec.release()
                            if (isMuxerStarted) muxer.stop()
                            muxer.release()
                        } catch (e: Exception) { /* Игнорируем ошибки закрытия */ }
                    }
                })

                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()

            } catch (e: Exception) {
                Log.e("STTWriter", "Ошибка инициализации: ${e.message}")
                if (continuation.isActive) continuation.resume(false)
            }
        }
    }

    private fun saveAsWav(file: File, pcmData: ByteArray) {
        val dataSize = pcmData.size.toLong()
        val chunkSize = 36 + dataSize

        file.outputStream().use { fos ->
            java.io.DataOutputStream(fos).use { dos ->
                // RIFF header
                dos.writeBytes("RIFF")
                dos.write(intToByteArray(chunkSize.toInt()), 0, 4)
                dos.writeBytes("WAVE")

                // fmt chunk
                dos.writeBytes("fmt ")
                dos.write(intToByteArray(16), 0, 4)
                dos.write(shortToByteArray(1), 0, 2)  // PCM
                dos.write(shortToByteArray(1), 0, 2)  // Mono
                dos.write(intToByteArray(16000), 0, 4)
                dos.write(intToByteArray(32000), 0, 4)  // ByteRate
                dos.write(shortToByteArray(2), 0, 2)  // BlockAlign
                dos.write(shortToByteArray(16), 0, 2)  // BitsPerSample

                // data chunk
                dos.writeBytes("data")
                dos.write(intToByteArray(dataSize.toInt()), 0, 4)
                dos.write(pcmData)

                dos.flush()
            }
        }
    }

    private fun createMetadataJson(timestamp: Long, loc: Location?, pcmSize: Int): JSONObject {
        val json = JSONObject()
        json.put("timestamp", timestamp)
        json.put("timestampISO", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.getDefault()).format(Date(timestamp)))

        if (loc != null) {
            json.put("location", serializeLocationFull(loc))
        } else {
            json.put("location", JSONObject.NULL)
        }

        return json
    }

    private fun serializeLocationFull(loc: Location): JSONObject {
        return JSONObject().apply {
            put("provider", loc.provider ?: "unknown")
            put("latitude", loc.latitude)
            put("longitude", loc.longitude)
            if (loc.hasAccuracy()) put("accuracy", loc.accuracy.toDouble())
            if (loc.hasAltitude()) put("altitude", loc.altitude)
            if (loc.hasSpeed()) put("speed", loc.speed.toDouble())
            if (loc.hasBearing()) put("bearing", loc.bearing.toDouble())

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && loc.hasMslAltitude()) {
                put("mslAltitudeMeters", loc.mslAltitudeMeters)
            }
        }
    }

    private fun intToByteArray(value: Int): ByteArray {
        return byteArrayOf(
            (value and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 24) and 0xFF).toByte()
        )
    }

    private fun shortToByteArray(value: Short): ByteArray {
        return byteArrayOf(
            (value.toInt() and 0xFF).toByte(),
            ((value.toInt() shr 8) and 0xFF).toByte()
        )
    }
}
