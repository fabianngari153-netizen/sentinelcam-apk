package com.sentinelcam.cctv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class CctvForegroundService : LifecycleService() {

    private val CHANNEL_ID = "sentinelcam_cctv_channel"
    private val NOTIF_ID = 1001

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uploadExecutor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isServiceRunning = false

    // Motion Detection State
    private var prevLuma: ByteArray? = null
    @Volatile private var motionDetectedInChunk = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Initializing camera..."))

        // Keep CPU awake when screen is locked/off
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SentinelCam::RecordingWakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L) // 12h safety window, renewed automatically

        isServiceRunning = true
        startCameraAndLoop()
    }

    override fun onDestroy() {
        isServiceRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        wakeLock?.let { if (it.isHeld) it.release() }
        uploadExecutor.shutdown()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    private fun startCameraAndLoop() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.SD)) // 480p: ~15-25MB per 3-5 min clip
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            // Lightweight on-device motion analyzer using Y (luminance) plane
            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(analysisExecutor) { frame -> analyzeMotion(frame) } }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    videoCapture,
                    imageAnalyzer
                )
                recordNextChunk()
            } catch (e: Exception) {
                Log.e("SentinelCam", "Camera bind failed", e)
                updateNotification("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeMotion(image: ImageProxy) {
        val buffer = image.planes[0].buffer
        val data = ByteArray(buffer.remaining())
        buffer.get(data)

        val previous = prevLuma
        if (previous != null && previous.size == data.size) {
            var diffSum = 0L
            val step = 64 // Sample every 64th byte to keep CPU/heat very low
            var samples = 0
            var i = 0
            while (i < data.size) {
                val cur = data[i].toInt() and 0xFF
                val prv = previous[i].toInt() and 0xFF
                diffSum += abs(cur - prv)
                samples++
                i += step
            }
            if (samples > 0 && (diffSum / samples) > 18) {
                motionDetectedInChunk = true
            }
        }
        prevLuma = data
        image.close()
    }

    private fun recordNextChunk() {
        if (!isServiceRunning) return
        val capture = videoCapture ?: return
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val chunkMin = prefs.getInt("chunk_min", 3).coerceIn(1, 5)
        val chunkSec = chunkMin * 60
        val camName = prefs.getString("cam_name", "Front Gate") ?: "Front Gate"
        val motionOnly = prefs.getBoolean("motion_only", false)

        val safeCam = camName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "_")
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss", Locale.US).format(Date())
        val fileName = "${safeCam}_${stamp}.mp4"
        val outputFile = File(cacheDir, fileName)

        motionDetectedInChunk = false
        val outputOptions = FileOutputOptions.Builder(outputFile).build()

        updateNotification("REC • ${chunkMin}m chunk • $camName")

        activeRecording = capture.output
            .prepareRecording(this, outputOptions)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    val hadMotion = motionDetectedInChunk
                    if (!event.hasError()) {
                        if (motionOnly && !hadMotion) {
                            outputFile.delete()
                            updateNotification("Skipped quiet chunk • Recording next...")
                        } else {
                            uploadExecutor.execute {
                                uploadToSupabase(outputFile, fileName, safeCam, camName, chunkSec, hadMotion)
                            }
                        }
                    } else {
                        outputFile.delete()
                    }
                    if (isServiceRunning) {
                        recordNextChunk()
                    }
                }
            }

        // Stop current chunk after chunkSec and automatically loop to the next one
        mainHandler.postDelayed({
            if (isServiceRunning) {
                activeRecording?.stop()
            }
        }, chunkSec * 1000L)
    }

    private fun uploadToSupabase(
        file: File,
        fileName: String,
        safeCam: String,
        camName: String,
        durationSec: Int,
        motionTriggered: Boolean
    ) {
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val sbUrl = prefs.getString("sb_url", "")?.removeSuffix("/") ?: ""
        val sbKey = prefs.getString("sb_key", "") ?: ""
        if (sbUrl.isEmpty() || sbKey.isEmpty()) {
            file.delete()
            return
        }

        val filePath = "$safeCam/$fileName"
        try {
            // 1. Upload MP4 to Supabase Storage bucket `cctv-clips`
            val uploadUrl = "$sbUrl/storage/v1/object/cctv-clips/$filePath"
            val uploadReq = Request.Builder()
                .url(uploadUrl)
                .addHeader("Authorization", "Bearer $sbKey")
                .addHeader("apikey", sbKey)
                .addHeader("Content-Type", "video/mp4")
                .post(file.asRequestBody("video/mp4".toMediaType()))
                .build()

            httpClient.newCall(uploadReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.e("SentinelCam", "Storage upload failed: ${resp.code}")
                    return
                }
            }

            // 2. Insert clip metadata into `recordings` table
            val publicUrl = "$sbUrl/storage/v1/object/public/cctv-clips/$filePath"
            val json = JSONObject().apply {
                put("file_name", fileName)
                put("file_path", filePath)
                put("public_url", publicUrl)
                put("duration_sec", durationSec)
                put("size_bytes", file.length())
                put("camera_name", camName)
                put("motion_triggered", motionTriggered)
            }

            val dbReq = Request.Builder()
                .url("$sbUrl/rest/v1/recordings")
                .addHeader("Authorization", "Bearer $sbKey")
                .addHeader("apikey", sbKey)
                .addHeader("Content-Type", "application/json")
                .addHeader("Prefer", "return=minimal")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(dbReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    Log.i("SentinelCam", "Uploaded & indexed $fileName")
                }
            }
        } catch (e: Exception) {
            Log.e("SentinelCam", "Upload error", e)
        } finally {
            file.delete() // Free phone storage immediately after upload attempt
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SentinelCam Background CCTV",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SentinelCam Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIF_ID, buildNotification(text))
    }
}