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
import androidx.camera.core.Camera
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class CctvForegroundService : LifecycleService() {

    companion object {
        // Built-in FabsTech defaults (can be overridden via Admin Settings in app)
        const val DEFAULT_SB_URL = "https://lbypuhycjshnqknytyik.supabase.co"
        const val DEFAULT_SB_KEY = "sb_publishable_v3ex5JiAhjJC14TgYC-b6g_j7Qo65fV"
    }

    private val CHANNEL_ID = "sentinelcam_cctv_channel"
    private val NOTIF_ID = 1001

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uploadExecutor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val commandExecutor = Executors.newSingleThreadExecutor()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isServiceRunning = false

    // Remote state
    private var remoteRecording = true
    private var currentLens = "back"
    private var currentFlash = false
    private var currentZoom = 1.0f

    // Motion Detection State
    private var prevLuma: ByteArray? = null
    @Volatile private var motionDetectedInChunk = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("FabsTech • Initializing camera..."))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SentinelCam::RecordingWakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L)

        isServiceRunning = true
        initCameraProvider()
        startRemoteCommandPoller()
    }

    override fun onDestroy() {
        isServiceRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        activeRecording?.stop()
        activeRecording = null
        wakeLock?.let { if (it.isHeld) it.release() }
        uploadExecutor.shutdown()
        analysisExecutor.shutdown()
        commandExecutor.shutdown()
        super.onDestroy()
    }

    private fun getSbConfig(): Pair<String, String> {
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val url = prefs.getString("sb_url", DEFAULT_SB_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_SB_URL
        val key = prefs.getString("sb_key", DEFAULT_SB_KEY)?.takeIf { it.isNotBlank() } ?: DEFAULT_SB_KEY
        return Pair(url.removeSuffix("/"), key)
    }

    private fun initCameraProvider() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCameraAndRecord()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraAndRecord() {
        val provider = cameraProvider ?: return
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.SD))
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(analysisExecutor) { frame -> analyzeMotion(frame) } }

        val selector = if (currentLens == "front") {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        try {
            provider.unbindAll()
            boundCamera = provider.bindToLifecycle(this, selector, videoCapture, imageAnalyzer)
            applyCameraControls()
            if (remoteRecording) {
                recordNextChunk()
            } else {
                updateNotification("FabsTech • Standby (Paused remotely)")
            }
        } catch (e: Exception) {
            Log.e("SentinelCam", "Camera bind failed", e)
            updateNotification("Camera error: ${e.message}")
        }
    }

    private fun applyCameraControls() {
        val cam = boundCamera ?: return
        try {
            cam.cameraControl.enableTorch(currentLens == "back" && currentFlash)
            val zoomState = cam.cameraInfo.zoomState.value
            val maxZ = zoomState?.maxZoomRatio ?: 5.0f
            val clamped = currentZoom.coerceIn(1.0f, maxZ)
            cam.cameraControl.setZoomRatio(clamped)
        } catch (e: Exception) {
            Log.e("SentinelCam", "Control error", e)
        }
    }

    private fun startRemoteCommandPoller() {
        commandExecutor.execute {
            while (isServiceRunning) {
                try {
                    val (sbUrl, sbKey) = getSbConfig()
                    val req = Request.Builder()
                        .url("$sbUrl/rest/v1/device_commands?id=eq.front_gate&select=*")
                        .addHeader("Authorization", "Bearer $sbKey")
                        .addHeader("apikey", sbKey)
                        .get()
                        .build()

                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string() ?: "[]"
                            val arr = JSONArray(body)
                            if (arr.length() > 0) {
                                val obj = arr.getJSONObject(0)
                                val wantRec = obj.optBoolean("is_recording", true)
                                val wantLens = obj.optString("camera_lens", "back")
                                val wantFlash = obj.optBoolean("flashlight", false)
                                val wantZoom = obj.optDouble("zoom_ratio", 1.0).toFloat()

                                mainHandler.post {
                                    handleRemoteState(wantRec, wantLens, wantFlash, wantZoom)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("SentinelCam", "Command poll failed: ${e.message}")
                }
                Thread.sleep(3000L)
            }
        }
    }

    private fun handleRemoteState(wantRec: Boolean, wantLens: String, wantFlash: Boolean, wantZoom: Float) {
        val lensChanged = wantLens != currentLens
        val flashChanged = wantFlash != currentFlash
        val zoomChanged = abs(wantZoom - currentZoom) > 0.05f
        val recChanged = wantRec != remoteRecording

        remoteRecording = wantRec
        currentLens = wantLens
        currentFlash = wantFlash
        currentZoom = wantZoom

        if (lensChanged) {
            activeRecording?.stop()
            activeRecording = null
            bindCameraAndRecord()
            return
        }

        if (flashChanged || zoomChanged) {
            applyCameraControls()
        }

        if (recChanged) {
            if (remoteRecording) {
                recordNextChunk()
            } else {
                activeRecording?.stop()
                activeRecording = null
                updateNotification("FabsTech • Standby (Paused remotely)")
            }
        }
    }

    private fun analyzeMotion(image: ImageProxy) {
        val buffer = image.planes[0].buffer
        val data = ByteArray(buffer.remaining())
        buffer.get(data)

        val previous = prevLuma
        if (previous != null && previous.size == data.size) {
            var diffSum = 0L
            val step = 64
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
        if (!isServiceRunning || !remoteRecording) return
        val capture = videoCapture ?: return
        val prefs = getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
        val camName = prefs.getString("cam_name", "Front Gate") ?: "Front Gate"
        val motionOnly = prefs.getBoolean("motion_only", false)

        val safeCam = camName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "_")
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss", Locale.US).format(Date())
        val fileName = "${safeCam}_${stamp}.mp4"
        val outputFile = File(cacheDir, fileName)

        motionDetectedInChunk = false
        val outputOptions = FileOutputOptions.Builder(outputFile).build()

        updateNotification("REC • ${currentLens.uppercase()} • $camName")

        activeRecording = capture.output
            .prepareRecording(this, outputOptions)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    val hadMotion = motionDetectedInChunk
                    if (!event.hasError() && outputFile.length() > 10_000L) {
                        if (motionOnly && !hadMotion) {
                            outputFile.delete()
                            updateNotification("Skipped quiet chunk • Recording next...")
                        } else {
                            uploadExecutor.execute {
                                uploadToSupabase(outputFile, fileName, safeCam, camName, 60, hadMotion)
                            }
                        }
                    } else {
                        outputFile.delete()
                    }
                    if (isServiceRunning && remoteRecording) {
                        recordNextChunk()
                    }
                }
            }

        // Stop current chunk after 60 seconds so clips stay under Supabase's 50 MB limit
        mainHandler.postDelayed({
            if (isServiceRunning && activeRecording != null) {
                activeRecording?.stop()
            }
        }, 60_000L)
    }

    private fun uploadToSupabase(
        file: File,
        fileName: String,
        safeCam: String,
        camName: String,
        durationSec: Int,
        motionTriggered: Boolean
    ) {
        val (sbUrl, sbKey) = getSbConfig()
        val filePath = "$safeCam/$fileName"
        try {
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

            val publicUrl = "$sbUrl/storage/v1/object/public/cctv-clips/$filePath"
            val json = JSONObject().apply {
                put("file_name", fileName)
                put("file_path", filePath)
                put("public_url", publicUrl)
                put("duration_sec", durationSec)
                put("duration_seconds", durationSec)
                put("size_bytes", file.length())
                put("file_size_bytes", file.length())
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
            file.delete()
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
            .setContentTitle("FabsTech SentinelCam")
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
