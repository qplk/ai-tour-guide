package com.example.ai_tour_guide

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Base64
import android.util.Log

import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedList
import java.util.Locale
import java.util.Queue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var captureButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var chatLog: TextView
    private lateinit var statusIndicator: ImageView // Add status indicator
    private var currentFrameB64: String? = null
    private lateinit var webSocket: okhttp3.WebSocket
    private var isRecording = false
    private var audioRecord: AudioRecord? = null
    private var pcmData = mutableListOf<Short>()
    private var job: Job? = null
    private var recordInterval: Job? = null
    private val URL = "wss://elegant-satyr-safe.ngrok-free.app/ws"
    private val TAG = "Realtime"
    private val CAMERA_REQUEST_CODE = 100
    private val AUDIO_REQUEST_CODE = 200
    private val AUDIO_SAMPLE_RATE = 24000
    private val AUDIO_CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private val DEFAULT_SAMPLE_RATE = 16000
    private val AUDIO_BUFFER_SIZE = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_CONFIG, AUDIO_ENCODING)

    private val audioQueue: Queue<ByteArray> = LinkedList()
    private var isPlayingAudio = false
    private var isPlaying = false;
    private var audioTrack: AudioTrack? = null;

    private val MAX_IMAGE_DIMENSION = 1024  // Max width/height for transmitted images
    private val JPEG_QUALITY = 70           // Quality percentage for JPEG compression
    private var lastImageSendTime: Long = 0
    private val IMAGE_SEND_INTERVAL: Long = 5000 // 5 seconds
    private var currentPhotoPath: String? = null
    private var isConnected = false;
    private var isSpeaking = false;
    private var aec: AcousticEchoCanceler? = null
    private val running = AtomicBoolean(false)
    private var loopThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imageView = findViewById(R.id.imageView)
        captureButton = findViewById(R.id.captureButton)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        statusIndicator = findViewById(R.id.statusIndicator) // Get the status indicator
        updateStatusIndicator() // Update the status indicator

        captureButton.setOnClickListener {
            checkCameraPermission()
        }
        startButton.setOnClickListener {
            checkRecordAudioPermission()
        }

        stopButton.setOnClickListener {
            stopAudioInput()
        }
    }


    private fun checkCameraPermission() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_REQUEST_CODE
            )
        } else {
            openCamera()
        }
    }

    private fun checkRecordAudioPermission() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                AUDIO_REQUEST_CODE
            )
        } else {
            initWebSocket()
        }
    }

    private fun initWebSocket() {
        val client = okhttp3.OkHttpClient()
        val request = Request.Builder().url(URL).build()

        webSocket = client.newWebSocket(request, object : okhttp3.WebSocketListener() {
            @RequiresPermission(Manifest.permission.RECORD_AUDIO)
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WebSocket connection opened")
                startMicAndLoop(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleWebSocketMessage(text)
            }
        })
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startMicAndLoop(ws: WebSocket) {
        val (sampleRate, bufferSize) = selectAudioConfig()
        if (bufferSize <= 0) {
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
            android.os.Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buf = ByteArray(bufferSize)
            while (running.get()) {
                val read = audioRecord?.read(buf, 0, buf.size) ?: break
                if (read > 0) {
                    val ok = ws.send(buf.toByteString(0, read))
                    if (!ok) {
                        break
                    }
                }
            }
            try { ws.close(1000, "done") } catch (_: Exception) {}
        }, "MicLoop").also { it.start() }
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

    /**
     * Handles WebSocket messages and events received from the server.
     * Processes events like session creation, session updates, speech started, and audio playback.
     *
     * @param text The message content received from the WebSocket.
     */
    private fun handleWebSocketMessage(text: String) {
        Log.d(TAG, "Message received: ${text}")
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
            }

            "input_audio_buffer.speech_stopped" -> {
                isSpeaking = false  // Mark that speaking has stopped
            }

            "response.audio.delta" -> {
                Log.i(TAG, "audio delta received")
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
     * Clears the audio queue that holds incoming audio data.
     */
    private fun clearAudioQueue() {
        synchronized(audioQueue) {
            audioQueue.clear()
        }
        Log.d(TAG, "Audio queue cleared")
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
     * Processes the audio queue to play back audio data incrementally.
     * This method ensures audio data is played in the order it is received.
     */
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

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            CAMERA_REQUEST_CODE -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    openCamera()
                } else {
                    Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show()
                }
            }
            AUDIO_REQUEST_CODE -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    initWebSocket()
                } else {
                    Toast.makeText(this, "Audio permission denied", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openCamera() {
        val takePictureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        val photoFile: File? = try {
            createImageFile()
        } catch (ex: IOException) {
            Toast.makeText(this, "Error creating file", Toast.LENGTH_SHORT).show()
            null
        }

        photoFile?.also {
            val photoURI: Uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                it
            )
            takePictureIntent.putExtra(MediaStore.EXTRA_OUTPUT, photoURI)
            startActivityForResult(takePictureIntent, CAMERA_REQUEST_CODE)
        }
    }

    private fun createImageFile(): File {
        val timeStamp: String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val storageDir: File = getExternalFilesDir(Environment.DIRECTORY_PICTURES)!!
        return File.createTempFile(
            "JPEG_${timeStamp}_",
            ".jpg",
            storageDir
        ).apply {
            currentPhotoPath = absolutePath
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAMERA_REQUEST_CODE && resultCode == RESULT_OK) {
            val file = File(currentPhotoPath)

            // Step 1: Decode with reduced dimensions
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, options)

            val (originalWidth, originalHeight) = options.outWidth to options.outHeight
            val scaleFactor = calculateScaleFactor(originalWidth, originalHeight, MAX_IMAGE_DIMENSION)

            options.inJustDecodeBounds = false
            options.inSampleSize = scaleFactor

            val scaledBitmap = BitmapFactory.decodeFile(file.absolutePath, options)

            // Step 2: Compress with reduced quality
            val byteArrayOutputStream = ByteArrayOutputStream()
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, byteArrayOutputStream)

            // Step 3: Create Base64 string
            currentFrameB64 = Base64.encodeToString(byteArrayOutputStream.toByteArray(), Base64.DEFAULT or Base64.NO_WRAP)

            // Show preview (using further scaled version if needed)
            val previewBitmap = scaleBitmapForPreview(scaledBitmap)
            imageView.setImageBitmap(previewBitmap)

            // Clean up resources
            scaledBitmap.recycle()
            byteArrayOutputStream.close()

            // Optional: Send image immediately on capture
            // Uncomment the following lines if you want to send the image immediately
            // without waiting for the first audio chunk
            /*
            if (currentFrameB64 != null) {
                sendVoiceMessage(null) // Send only image
            }
            */
        }
    }

    // Add this helper function
    private fun calculateScaleFactor(width: Int, height: Int, maxDimension: Int): Int {
        val scaleFactor = when {
            width > height -> width.toFloat() / maxDimension
            else -> height.toFloat() / maxDimension
        }
        return when {
            scaleFactor <= 1 -> 1
            scaleFactor <= 2 -> 2
            scaleFactor <= 4 -> 4
            else -> 8
        }.coerceAtLeast(1)
    }

    // Update your existing preview scaling function
    private fun scaleBitmapForPreview(bitmap: Bitmap): Bitmap {
        val maxWidth = resources.displayMetrics.widthPixels
        val scaleFactor = maxWidth.toFloat() / bitmap.width
        return Bitmap.createScaledBitmap(
            bitmap,
            maxWidth,
            (bitmap.height * scaleFactor).roundToInt(),
            true
        )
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

    private fun stopAudioInput() {
        isRecording = false;
        recordInterval?.cancel()
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null;
        Log.d("Audio", "Stop Recording")
        isSpeaking = false;
        updateStatusIndicator()
        sendEndOfStreamMessage() // Send a close message to the server
    }
    private fun sendEndOfStreamMessage() {
        val payload = JSONObject()
        val realtimeInput = JSONObject()
        val mediaChunks = org.json.JSONArray()
        realtimeInput.put("media_chunks", mediaChunks)
        payload.put("realtime_input", realtimeInput)
        payload.put("end_of_stream", true)
        webSocket.send(payload.toString())
        webSocket.close(1000, "User closed connection")
    }

    private fun updateStatusIndicator() {
        runOnUiThread {
            if (!isConnected) {
                statusIndicator.setImageResource(R.drawable.baseline_error_24)
                statusIndicator.setColorFilter(android.graphics.Color.RED)
            } else if (!isSpeaking) {
                statusIndicator.setImageResource(R.drawable.baseline_equalizer_24)
                statusIndicator.setColorFilter(android.graphics.Color.GRAY)
            } else {
                statusIndicator.setImageResource(R.drawable.baseline_equalizer_24)
                statusIndicator.setColorFilter(android.graphics.Color.GREEN)
            }
        }
    }

}