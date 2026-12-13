package com.alad.app.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.util.Log

class AudioCaptureManager {
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var isRecording = false

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        const val CHUNK_SIZE = 640 // 20ms of 16kHz 16-bit mono PCM
        private const val SILENCE_RMS_THRESHOLD = 110f
        private const val HANGOVER_MS = 620L
    }

    @SuppressLint("MissingPermission")
    fun startCapture(mediaProjection: MediaProjection, appUid: Int, onAudioData: (ByteArray) -> Unit) {
        if (isRecording) return

        try {
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

            if (appUid > 0) {
                configBuilder.excludeUid(appUid)
            }

            val config = configBuilder.build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build()

            val bufferSize = maxOf(MIN_BUFFER_SIZE, CHUNK_SIZE * 4)

            audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize! State: ${audioRecord?.state}")
                return
            }

            attachAudioEffects(audioRecord?.audioSessionId ?: 0)
            audioRecord?.startRecording()
            isRecording = true
            Log.d(TAG, "AudioPlaybackCapture started (20ms chunks). State: ${audioRecord?.recordingState}")

            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(CHUNK_SIZE)
                var lastActiveVoiceMs = System.currentTimeMillis()
                var adaptiveNoiseFloor = SILENCE_RMS_THRESHOLD
                while (isRecording) {
                    val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                    if (read > 0) {
                        val chunk = buffer.copyOf(read)
                        val rms = AudioUtils.calculateRms(chunk)
                        val now = System.currentTimeMillis()
                        if (rms < adaptiveNoiseFloor * 1.6f) {
                            adaptiveNoiseFloor = (adaptiveNoiseFloor * 0.96f + rms * 0.04f).coerceIn(95f, 380f)
                        }
                        val activeThreshold = maxOf(SILENCE_RMS_THRESHOLD, adaptiveNoiseFloor * 1.35f)
                        if (rms >= activeThreshold) {
                            lastActiveVoiceMs = now
                            onAudioData(chunk)
                        } else if (now - lastActiveVoiceMs <= HANGOVER_MS) {
                            onAudioData(chunk)
                        }
                    }
                }
            }, "AudioCaptureThread").start()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting capture", e)
        }
    }

    private fun attachAudioEffects(sessionId: Int) {
        if (sessionId <= 0) return
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio effects unavailable: ${e.message}")
        }
    }

    fun stopCapture() {
        isRecording = false
        try {
            noiseSuppressor?.release()
            noiseSuppressor = null
            echoCanceler?.release()
            echoCanceler = null
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioRecord", e)
        }
        audioRecord = null
    }
}
