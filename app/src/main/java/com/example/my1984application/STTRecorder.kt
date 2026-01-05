package com.example.my1984application

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresPermission
import com.konovalov.vad.webrtc.Vad
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

class STTRecorder(
    private val context: Context,
    private val onResult: (ByteArray) -> Unit,
    private val onSilenceFallback: () -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val coroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // VAD
    private val vad = Vad.builder()
        .setSampleRate(SampleRate.SAMPLE_RATE_16K)
        .setFrameSize(FrameSize.FRAME_SIZE_480)
        .setMode(Mode.VERY_AGGRESSIVE)
        .build()

    // AudioRecord
    private val sampleRate = 16000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    private val frameSize = 480 // 30ms при 16kHz (480 samples = 960 bytes)
    private val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

    private var audioRecord: AudioRecord? = null
    private var isRecording = false
    private var recordingJob: Job? = null

    // Счётчики для логики fallback
    private var chunksRecorded = 0 // Сколько чанков записано после init/wakeup
    private var consecutiveNegativeVAD = 0 // Сколько подряд негативных VAD вердиктов

    // Circular buffer для хранения аудио
    private val maxBufferDuration = 30_000 // 30 секунд макс
    private val maxBufferSize = (sampleRate * 2 * maxBufferDuration / 1000) // 16-bit = 2 bytes
    private var audioBuffer = CircularByteBuffer(maxBufferSize)

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun init() {
        if (audioRecord != null) return

        val bufferSize = maxOf(minBufferSize, frameSize * 2 * 10) // минимум 10 фреймов

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            audioFormat,
            bufferSize
        )

        chunksRecorded = 0
        consecutiveNegativeVAD = 0
    }

    fun stopCurrent() {
        isRecording = false
        recordingJob?.cancel()
        audioRecord?.stop()
    }

    fun startListening() {
        if (isMicrophoneBusy()) {
            Log.d("STTRecorder", "Микрофон занят. Жду 10 сек...")
            handler.postDelayed({ startListening() }, 10000)
            return
        }

        if (isRecording) {
            Log.d("STTRecorder", "Уже идёт запись")
            return
        }

        isRecording = true
        audioBuffer.clear()

        Log.d("STTRecorder", "Запись")
        audioRecord?.startRecording()

        recordingJob = coroutineScope.launch {
            recordAndProcess()
        }
    }

    private suspend fun recordAndProcess() {
        val readBuffer = ByteArray(frameSize * 2)  // 480 samples * 2 bytes = 960 bytes

        while (isRecording && audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            val bytesRead = audioRecord?.read(readBuffer, 0, readBuffer.size) ?: 0

            if (bytesRead > 0) {
                audioBuffer.write(readBuffer, 0, bytesRead)

                val chunkDuration = getChunkDuration()

                // Проверяем, накопили ли нужное количество данных
                if (audioBuffer.available() >= chunkDuration * sampleRate * 2 / 1000) {
                    processChunk(chunkDuration)
                }
            }
        }
    }

    private fun getChunkDuration(): Int {
        return when {
            chunksRecorded < 2 -> 5_000 // Первые 2 чанка - 5 секунд
            else -> 30_000 // Потом - минутные
        }
    }

    private suspend fun processChunk(chunkDuration: Int) {
        val chunkSize = chunkDuration * sampleRate * 2 / 1000
        val chunk = ByteArray(chunkSize)
        audioBuffer.peek(chunk, 0, chunkSize)

        val vadResult = withContext(Dispatchers.Default) {
            analyzeChunkWithVAD(chunk)
        }

        if (vadResult) {
            Log.d("STTRecorder", "VAD: Речь! Сохраняем чанк #${chunksRecorded}")
            consecutiveNegativeVAD = 0
            chunksRecorded++

            coroutineScope.launch(Dispatchers.IO) {
                onResult(chunk)
            }

            audioBuffer.skip(chunkSize)
        } else {
            Log.d("STTRecorder", "VAD: Тишина (streak: ${consecutiveNegativeVAD + 1})")
            consecutiveNegativeVAD++

            // Сдвигаем буфер для следующего чанка
            audioBuffer.skip(chunkSize)

            when (consecutiveNegativeVAD) {
                1 -> {
                    // Первый негативный - сразу записываем следующий чанк
                    Log.d("STTRecorder", "Повторная проверка...")
                }
                2 -> {
                    // Второй негативный - ждём минуту перед следующей проверкой
                    Log.d("STTRecorder", "Пауза 60 сек перед следующей проверкой")
                    delay(60_000)
                }
                else -> {
                    // Третий негативный - переходим в акустический затвор
                    Log.d("STTRecorder", "Переход в акустический затвор")
                    chunksRecorded = 0
                    withContext(Dispatchers.Main) {
                        stopCurrent()
                        onSilenceFallback()
                    }
                    return
                }
            }
        }
    }

    private fun analyzeChunkWithVAD(audioData: ByteArray): Boolean {
        // Конвертируем ByteArray в ShortArray для VAD
        val shortBuffer = ByteBuffer.wrap(audioData)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()

        val shortArray = ShortArray(shortBuffer.remaining())
        shortBuffer.get(shortArray)

        // Разбиваем на фреймы и анализируем
        var speechFrames = 0
        var totalFrames = 0

        var offset = 0
        while (offset + frameSize <= shortArray.size) {
            val frame = shortArray.copyOfRange(offset, offset + frameSize)

            if (vad.isSpeech(frame)) {
                speechFrames++
            }
            totalFrames++
            offset += frameSize
        }

        // Считаем речью, если > 30% фреймов содержат речь
        val speechRatio = if (totalFrames > 0) speechFrames.toFloat() / totalFrames else 0f

        Log.d("STT_VAD", "Фреймов с речью: $speechFrames/$totalFrames (${(speechRatio * 100).toInt()}%)")

        return speechRatio > 0.3f
    }

    private fun isMicrophoneBusy(): Boolean {
        if (audioManager.mode in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioManager.activeRecordingConfigurations.isNotEmpty()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager.activePlaybackConfigurations.isNotEmpty()) return true
        if (audioManager.isMusicActive) return true
        return false
    }

    fun destroy() {
        stopCurrent()
        coroutineScope.cancel()
        audioRecord?.release()
        audioRecord = null
        vad.close()
    }
}

/**
 * Энергоэффективный circular buffer в RAM
 */
class CircularByteBuffer(private val capacity: Int) {
    private val buffer = ByteArray(capacity)
    private var head = 0  // Позиция записи
    private var tail = 0  // Позиция чтения
    private var size = 0  // Текущий размер

    fun write(data: ByteArray, offset: Int, length: Int) {
        val writeLength = min(length, capacity - size)

        for (i in 0 until writeLength) {
            buffer[head] = data[offset + i]
            head = (head + 1) % capacity
        }

        size = min(size + writeLength, capacity)
    }

    fun peek(dest: ByteArray, offset: Int, length: Int): Int {
        val readLength = min(length, size)
        var tempTail = tail

        for (i in 0 until readLength) {
            dest[offset + i] = buffer[tempTail]
            tempTail = (tempTail + 1) % capacity
        }

        return readLength
    }

    fun skip(length: Int) {
        val skipLength = min(length, size)
        tail = (tail + skipLength) % capacity
        size -= skipLength
    }

    fun available(): Int = size

    fun clear() {
        head = 0
        tail = 0
        size = 0
    }
}
