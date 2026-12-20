package com.sentinelcam.cctv

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            Toast.makeText(this, "Permissions granted! Ready to record.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Camera & Mic permissions are required.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Build clean dark UI programmatically (zero extra XML layout files needed)
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF080C14.toInt()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }
        scroll.addView(root)
        setContentView(scroll)

        fun addLabel(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(0xFF94A3B8.toInt())
            textSize = 13f
            setPadding(0, 28, 0, 8)
            root.addView(this)
        }

        fun makeInput(hint: String, value: String, password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF475569.toInt())
            setBackgroundColor(0xFF0F172A.toInt())
            setPadding(32, 28, 32, 28)
            if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            root.addView(this)
        }

        val title = TextView(this).apply {
            text = "SentinelCam CCTV"
            textSize = 24f
            setTextColor(0xFF10B981.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            root.addView(this)
        }

        val subtitle = TextView(this).apply {
            text = "Background APK uploader for Supabase (cctv-clips)"
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setPadding(0, 6, 0, 24)
            root.addView(this)
        }

        addLabel("Supabase Project URL")
        val urlInput = makeInput("https://xxxx.supabase.co", prefs.getString("sb_url", "") ?: "")

        addLabel("Supabase Anon Key")
        val keyInput = makeInput("eyJhbGci...", prefs.getString("sb_key", "") ?: "", password = true)

        addLabel("Camera Name")
        val camInput = makeInput("Front Gate", prefs.getString("cam_name", "Front Gate") ?: "Front Gate")

        addLabel("Chunk Duration (minutes: 2 to 5)")
        val chunkInput = makeInput("3", prefs.getInt("chunk_min", 3).toString())

        val motionSwitch = Switch(this).apply {
            text = "On-Device Motion Trigger (skip quiet chunks)"
            setTextColor(0xFFE2E8F0.toInt())
            isChecked = prefs.getBoolean("motion_only", false)
            setPadding(0, 36, 0, 16)
            root.addView(this)
        }

        val bootSwitch = Switch(this).apply {
            text = "Auto-Start on Phone Reboot"
            setTextColor(0xFFE2E8F0.toInt())
            isChecked = prefs.getBoolean("auto_boot", true)
            setPadding(0, 16, 0, 32)
            root.addView(this)
        }

        fun saveSettings(): Boolean {
            val url = urlInput.text.toString().trim().removeSuffix("/")
            val key = keyInput.text.toString().trim()
            val cam = camInput.text.toString().trim().ifEmpty { "Camera 1" }
            val min = chunkInput.text.toString().toIntOrNull()?.coerceIn(1, 5) ?: 3
            if (url.isEmpty() || key.isEmpty()) {
                Toast.makeText(this, "Enter Supabase URL and Anon Key first.", Toast.LENGTH_SHORT).show()
                return false
            }
            prefs.edit()
                .putString("sb_url", url)
                .putString("sb_key", key)
                .putString("cam_name", cam)
                .putInt("chunk_min", min)
                .putBoolean("motion_only", motionSwitch.isChecked)
                .putBoolean("auto_boot", bootSwitch.isChecked)
                .apply()
            return true
        }

        val startBtn = Button(this).apply {
            text = "Start Background CCTV"
            setBackgroundColor(0xFFDC2626.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 32, 0, 32)
            setOnClickListener {
                if (!hasRequiredPermissions()) {
                    requestPermissions()
                    return@setOnClickListener
                }
                if (saveSettings()) {
                    val intent = Intent(this@MainActivity, CctvForegroundService::class.java)
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                    Toast.makeText(this@MainActivity, "CCTV running in background. You can lock the screen!", Toast.LENGTH_LONG).show()
                }
            }
            root.addView(this)
        }

        val stopBtn = Button(this).apply {
            text = "Stop Recording"
            setBackgroundColor(0xFF1E293B.toInt())
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(0, 28, 0, 28)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
            layoutParams = lp
            setOnClickListener {
                stopService(Intent(this@MainActivity, CctvForegroundService::class.java))
                Toast.makeText(this@MainActivity, "CCTV stopped.", Toast.LENGTH_SHORT).show()
            }
            root.addView(this)
        }

        if (!hasRequiredPermissions()) {
            requestPermissions()
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}