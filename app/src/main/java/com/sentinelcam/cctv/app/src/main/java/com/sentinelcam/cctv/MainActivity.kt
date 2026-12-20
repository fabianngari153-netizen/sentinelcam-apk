package com.sentinelcam.cctv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val PERM_REQ = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val etSbUrl = findViewById<EditText>(R.id.etSbUrl)
        val etSbKey = findViewById<EditText>(R.id.etSbKey)
        val etCamName = findViewById<EditText>(R.id.etCamName)
        val tvStatus = findViewById<TextView>(R.id.tvStatus)
        val btnSave = findViewById<Button>(R.id.btnSave)
        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)

        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)

        // Preconfigure and display defaults if nothing is saved yet
        val savedUrl = prefs.getString("sb_url", CctvForegroundService.DEFAULT_SB_URL)
            ?.takeIf { it.isNotBlank() } ?: CctvForegroundService.DEFAULT_SB_URL
        val savedKey = prefs.getString("sb_key", CctvForegroundService.DEFAULT_SB_KEY)
            ?.takeIf { it.isNotBlank() } ?: CctvForegroundService.DEFAULT_SB_KEY
        val savedCam = prefs.getString("cam_name", "Front Gate") ?: "Front Gate"

        prefs.edit()
            .putString("sb_url", savedUrl)
            .putString("sb_key", savedKey)
            .putString("cam_name", savedCam)
            .apply()

        etSbUrl.setText(savedUrl)
        etSbKey.setText(savedKey)
        etCamName.setText(savedCam)

        btnSave.setOnClickListener {
            val url = etSbUrl.text.toString().trim().ifEmpty { CctvForegroundService.DEFAULT_SB_URL }
            val key = etSbKey.text.toString().trim().ifEmpty { CctvForegroundService.DEFAULT_SB_KEY }
            val cam = etCamName.text.toString().trim().ifEmpty { "Front Gate" }

            prefs.edit()
                .putString("sb_url", url)
                .putString("sb_key", key)
                .putString("cam_name", cam)
                .apply()

            etSbUrl.setText(url)
            etSbKey.setText(key)
            etCamName.setText(cam)
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        }

        btnStart.setOnClickListener {
            btnSave.performClick()
            if (hasPermissions()) {
                val svcIntent = Intent(this, CctvForegroundService::class.java)
                ContextCompat.startForegroundService(this, svcIntent)
                tvStatus.text = "Running • Listening for web commands"
                Toast.makeText(this, "FABSTECH CAM started", Toast.LENGTH_SHORT).show()
            } else {
                requestNeededPermissions()
            }
        }

        btnStop.setOnClickListener {
            stopService(Intent(this, CctvForegroundService::class.java))
            tvStatus.text = "Stopped • Tap Start to resume"
            Toast.makeText(this, "FABSTECH CAM stopped", Toast.LENGTH_SHORT).show()
        }

        if (!hasPermissions()) {
            requestNeededPermissions()
        }
    }

    private fun hasPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val aud = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cam && aud
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), PERM_REQ)
    }
}
