package com.sentinelcam.cctv

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val PERM_REQ = 101
    private val http = OkHttpClient()
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var tvStatus: TextView
    private lateinit var tvCamLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvCamLabel = findViewById(R.id.tvCamLabel)
        val btnAdminConfig = findViewById<Button>(R.id.btnAdminConfig)

        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("sb_url", "").isNullOrBlank()) {
            prefs.edit()
                .putString("sb_url", CctvForegroundService.DEFAULT_SB_URL)
                .putString("sb_key", CctvForegroundService.DEFAULT_SB_KEY)
                .putString("cam_name", "Front Gate")
                .apply()
        }
        tvCamLabel.text = "Camera: ${prefs.getString("cam_name", "Front Gate")}"

        if (hasPermissions()) {
            startCctvService()
        } else {
            requestNeededPermissions()
        }

        btnAdminConfig.setOnClickListener {
            showAdminLoginDialog()
        }
    }

    private fun startCctvService() {
        val svcIntent = Intent(this, CctvForegroundService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        tvStatus.text = "Active • Listening for remote commands"
    }

    private fun hasPermissions(): Boolean {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val aud = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val loc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return cam && aud && loc
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), PERM_REQ)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val aud = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (requestCode == PERM_REQ && cam && aud) {
            startCctvService()
        } else {
            tvStatus.text = "Camera & Audio permissions required"
        }
    }

    private fun showAdminLoginDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etUser = EditText(this).apply { hint = "Username" }
        val etPass = EditText(this).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(etUser)
        layout.addView(etPass)

        AlertDialog.Builder(this)
            .setTitle("Admin Login Required")
            .setView(layout)
            .setPositiveButton("Sign In") { _, _ ->
                verifyFirebaseLogin(etUser.text.toString().trim(), etPass.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun verifyFirebaseLogin(username: String, password: String) {
        executor.execute {
            try {
                val req = Request.Builder()
                    .url(CctvForegroundService.DEFAULT_FB_USERS)
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("Network error")
                    val root = JSONObject(resp.body?.string() ?: "{}")
                    var matched = false
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val u = root.optJSONObject(k) ?: continue
                        val un = u.optString("username", k).trim()
                        val pw = u.optString("password", "")
                        if (un.equals(username, ignoreCase = true) && pw == password) {
                            matched = true
                            break
                        }
                    }
                    runOnUiThread {
                        if (matched) {
                            showConfigEditorDialog()
                        } else {
                            Toast.makeText(this, "Invalid username or password", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Login failed: check internet", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showConfigEditorDialog() {
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etUrl = EditText(this).apply {
            hint = "Project URL"
            setText(prefs.getString("sb_url", CctvForegroundService.DEFAULT_SB_URL))
        }
        val etKey = EditText(this).apply {
            hint = "Publishable Key"
            setText(prefs.getString("sb_key", CctvForegroundService.DEFAULT_SB_KEY))
        }
        val etCam = EditText(this).apply {
            hint = "Camera Name"
            setText(prefs.getString("cam_name", "Front Gate"))
        }
        layout.addView(etUrl)
        layout.addView(etKey)
        layout.addView(etCam)

        AlertDialog.Builder(this)
            .setTitle("Admin Configuration")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val url = etUrl.text.toString().trim().ifEmpty { CctvForegroundService.DEFAULT_SB_URL }
                val key = etKey.text.toString().trim().ifEmpty { CctvForegroundService.DEFAULT_SB_KEY }
                val cam = etCam.text.toString().trim().ifEmpty { "Front Gate" }
                prefs.edit()
                    .putString("sb_url", url)
                    .putString("sb_key", key)
                    .putString("cam_name", cam)
                    .apply()
                tvCamLabel.text = "Camera: $cam"
                Toast.makeText(this, "Configuration updated", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
