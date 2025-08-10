package com.example.ai_tour_guide

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle

import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    companion object {
        private const val DEFAULT_WS_URL = "wss://elegant-satyr-safe.ngrok-free.app/media-stream"
    }

    private lateinit var statusText: TextView
    private var micStreamer: MicStreamer? = null

    private val requestMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startStreamingInternal()
            else updateStatus("Microphone permission denied")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)

        findViewById<Button>(R.id.startButton).setOnClickListener {
            if (hasMicPermission()) startStreamingInternal()
            else requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        findViewById<Button>(R.id.stopButton).setOnClickListener { stopStreaming() }
    }

    override fun onStop() {
        super.onStop()
        // Ensure resources are released if user backgrounds the app
        stopStreaming()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun startStreamingInternal() {
        if (micStreamer == null) {
            micStreamer = MicStreamer(
                context = this,
                onStatus = { msg -> runOnUiThread { updateStatus(msg) } },
                onServerText = { msg -> runOnUiThread { updateStatus("Server: $msg") } }
            )
        }
        micStreamer?.start(DEFAULT_WS_URL)
    }

    private fun stopStreaming() {
        micStreamer?.stop()
        updateStatus("Stopped")
    }

    private fun updateStatus(text: String) {
        statusText.text = text
    }
}