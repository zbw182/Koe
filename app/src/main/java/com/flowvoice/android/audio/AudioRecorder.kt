package com.flowvoice.android.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

class AudioRecorder {
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val pcmStream = ByteArrayOutputStream()

    @Volatile
    var isRecording: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onAmplitude: (Float) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (isRecording) return false

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            onError("Unable to initialize microphone buffer")
            return false
        }

        val bufferSize = maxOf(minBuf * 2, 4096)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: SecurityException) {
            onError("Microphone permission not granted")
            return false
        } catch (e: Exception) {
            onError("Mic init failed: ${e.message}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("Microphone failed to initialize")
            return false
        }

        synchronized(pcmStream) {
            pcmStream.reset()
        }
        audioRecord = record
        isRecording = true

        try {
            record.startRecording()
        } catch (e: Exception) {
            isRecording = false
            record.release()
            audioRecord = null
            onError("Could not start recording: ${e.message}")
            return false
        }

        recordingJob = scope.launch(Dispatchers.IO) {
            val shortBuf = ShortArray(1024)
            val byteBuf = ByteArray(shortBuf.size * 2)
            val maxBytes = SAMPLE_RATE * 2 * MAX_SECONDS

            while (isActive && isRecording) {
                val read = record.read(shortBuf, 0, shortBuf.size)
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = shortBuf[i].toInt()
                        sumSq += s * s
                        byteBuf[i * 2] = (s and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                    }
                    val rms = sqrt(sumSq / read) / 32768.0
                    val normalized = (rms * 6.5).coerceIn(0.0, 1.0).toFloat()
                    onAmplitude(normalized)

                    synchronized(pcmStream) {
                        if (pcmStream.size() < maxBytes) {
                            pcmStream.write(byteBuf, 0, read * 2)
                        }
                    }
                }
            }
        }
        return true
    }

    suspend fun stopAndGetWav(): ByteArray? {
        if (!isRecording) return null
        isRecording = false

        val record = audioRecord
        audioRecord = null
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        recordingJob?.join()
        recordingJob = null
        try {
            record?.release()
        } catch (_: Exception) {
        }

        val pcmBytes = synchronized(pcmStream) {
            val bytes = pcmStream.toByteArray()
            pcmStream.reset()
            bytes
        }

        // Ignore ultra-short accidental taps (< 0.15s)
        if (pcmBytes.size < SAMPLE_RATE * 2 * 15 / 100) {
            return null
        }

        return wrapPcmAsWav(pcmBytes, SAMPLE_RATE, 1, 16)
    }

    fun cancel() {
        isRecording = false
        val record = audioRecord
        audioRecord = null
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        recordingJob?.cancel()
        recordingJob = null
        try {
            record?.release()
        } catch (_: Exception) {
        }
        synchronized(pcmStream) {
            pcmStream.reset()
        }
    }

    private fun wrapPcmAsWav(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk size
            putShort(1) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        return ByteArray(44 + dataSize).also { out ->
            System.arraycopy(header, 0, out, 0, 44)
            System.arraycopy(pcmData, 0, out, 44, dataSize)
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val MAX_SECONDS = 180
    }
}
