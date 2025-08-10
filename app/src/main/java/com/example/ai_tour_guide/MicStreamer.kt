package com.example.ai_tour_guide

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.AudioTrack
import android.util.Base64
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.LinkedList
import java.util.Queue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MicStreamer(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onServerText: (String) -> Unit
) {
    companion object {
        private const val TAG = "MicStreamer"
        private const val DEFAULT_SAMPLE_RATE = 16000 // Try 16k first; fallback to 44100
    }

    private val client = OkHttpClient()
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private val audioQueue: Queue<ByteArray> = LinkedList()
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var isSpeaking = false;
    private var loopThread: Thread? = null
    private val running = AtomicBoolean(false)

    // Buffer for incoming audio chunks (binary messages) to be flushed on "audio.done"
    private val playbackBuffer = mutableListOf<ByteArray>()
    private val playbackLock = Any()
    private val AUDIO_SAMPLE_RATE = 24000
    private val AUDIO_CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private val AUDIO_BUFFER_SIZE = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_CONFIG, AUDIO_ENCODING)

    fun start(url: String) {
        if (running.get()) return
        onStatus("Connecting…")

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            @RequiresPermission(Manifest.permission.RECORD_AUDIO)
            override fun onOpen(ws: WebSocket, response: Response) {
                onStatus("Connected. Starting mic…")
                startMicAndLoop(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleWebSocketMessage(text)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onStatus("Socket closed: $code $reason")
                clearBufferedAudio()
                stop()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failure", t)
                onStatus("WebSocket error: ${t.message}")
                clearBufferedAudio()
                stop()
            }
        })
    }

    /**
     * Handles WebSocket messages and events received from the server.
     * Processes events like session creation, session updates, speech started, and audio playback.
     *
     * @param text The message content received from the WebSocket.
     */
    private fun handleWebSocketMessage(text: String) {
        val eventJson = JSONObject(text)

        when (eventJson.optString("type")) {
            "session.created" -> {
                Log.d(TAG, "Session created. Sending session update.")
//                sendSessionUpdate()
//                sendFCSessionUpdate()
            }

            "input_audio_buffer.speech_started" -> {
                stopAudioPlayback()
                clearAudioQueue()
                isSpeaking = true  // Mark that speaking has started
//                handler.post(waveUpdateRunnable)  // Start the wave animation
            }

            "input_audio_buffer.speech_stopped" -> {
                isSpeaking = false  // Mark that speaking has stopped
            }

            "response.audio.delta" -> {
                Log.i(TAG, "audio delta")
                val audioData = Base64.decode(eventJson.optString("delta"), Base64.DEFAULT)
                synchronized(audioQueue) {
                    audioQueue.add(audioData)
                }
                processAudioQueue()
            }

            "response.audio.done" -> {
                Log.d(TAG, "Model audio done")
            }

            else -> {
                Log.d(TAG, "Unhandled server event type: ${eventJson.optString("type")}")
            }
        }
    }

    /**
     * Stops audio playback by stopping and releasing the AudioTrack object.
     */
    private fun stopAudioPlayback() {
        if (audioTrack != null && isPlayingAudio) {
            audioTrack?.stop()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null
            isPlayingAudio = false
            Log.d(TAG, "Audio playback stopped")
        }
    }

    /**
     * Clears the audio queue that holds incoming audio data.
     */
    private fun clearAudioQueue() {
        synchronized(audioQueue) {
            audioQueue.clear()
        }
        Log.d(TAG, "Audio queue cleared")
    }

    private var isPlayingAudio = false

    private fun processAudioQueue() {
        if (!isPlayingAudio) {
            Executors.newSingleThreadExecutor().execute {
                while (audioQueue.isNotEmpty()) {
                    isPlayingAudio = true
                    val audioData = synchronized(audioQueue) {
                        audioQueue.poll()
                    }
                    if (audioData != null) {
                        playAudio(audioData)
                    }
                }
                isPlayingAudio = false
            }
        }
    }

    private fun playAudio(byteArray: ByteArray) {
        if(audioTrack == null) {
            audioTrack = android.media.AudioTrack(
                android.media.AudioManager.STREAM_MUSIC,
                AUDIO_SAMPLE_RATE,
                android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
                AUDIO_BUFFER_SIZE,
                android.media.AudioTrack.MODE_STREAM
            )
        }

        audioTrack?.write(byteArray, 0, byteArray.size)
        audioTrack?.play()
        GlobalScope.launch(Dispatchers.IO) {
            while (audioTrack?.playState == android.media.AudioTrack.PLAYSTATE_PLAYING){
                delay(10);
            }
            audioTrack?.stop()
            // audioTrack?.release()
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startMicAndLoop(ws: WebSocket) {
        val (sampleRate, bufferSize) = selectAudioConfig()
        if (bufferSize <= 0) {
            onStatus("Unsupported audio config")
            ws.close(1003, "No audio config")
            return
        }

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            onStatus("Failed to init AudioRecord")
            ws.close(1003, "Audio init failed")
            return
        }

        // Init playback path (same format as capture)
        val minOut = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val outBuf = if (minOut > 0) maxOf(minOut, bufferSize) else bufferSize
        audioTrack = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            outBuf,
            AudioTrack.MODE_STREAM
        )
        audioTrack?.play()

        // Enable built-in echo cancellation when available
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(audioRecord!!.audioSessionId)
                aec?.enabled = true
            }
        } catch (_: Throwable) {}

        running.set(true)
        audioRecord?.startRecording()

        loopThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buf = ByteArray(bufferSize)
            onStatus("Streaming @ ${sampleRate} Hz… (loopback)")
            while (running.get()) {
                val read = audioRecord?.read(buf, 0, buf.size) ?: break
                if (read > 0) {
                    val ok = ws.send(buf.toByteString(0, read))
                    if (!ok) {
                        onStatus("Send failed; closing")
                        break
                    }
                }
            }
            try { ws.close(1000, "done") } catch (_: Exception) {}
        }, "MicLoop").also { it.start() }
    }

    private fun flushBufferedAudio() {
        val chunks: List<ByteArray>
        synchronized(playbackLock) {
            if (playbackBuffer.isEmpty()) return
            chunks = ArrayList(playbackBuffer)
            playbackBuffer.clear()
        }
        val at = audioTrack
        if (at != null) {
            for (chunk in chunks) {
                try {
                    at.write(chunk, 0, chunk.size, AudioTrack.WRITE_NON_BLOCKING)
                } catch (_: Throwable) {
                    // Ignore write errors to keep app stable
                }
            }
        }
    }

    private fun clearBufferedAudio() {
        synchronized(playbackLock) {
            playbackBuffer.clear()
        }
    }

    private fun selectAudioConfig(): Pair<Int, Int> {
        val candidates = intArrayOf(DEFAULT_SAMPLE_RATE, 44100)
        for (rate in candidates) {
            val min = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (min > 0) {
                val size = min * 2
                return rate to size
            }
        }
        return -1 to -1
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { aec?.enabled = false } catch (_: Exception) {}
        try { aec?.release() } catch (_: Exception) {}
        aec = null
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { webSocket?.close(1000, "stop") } catch (_: Exception) {}
        webSocket = null
        try { loopThread?.join(500) } catch (_: Exception) {}
        loopThread = null
        clearBufferedAudio()
        onStatus("Stopped")
    }
}