package com.sentinelcam.cctv

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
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
        const val DEFAULT_SB_URL = "https://lbypuhycjshnqknytyik.supabase.co"
        const val DEFAULT_SB_KEY = "sb_publishable_v3ex5JiAhjJC14TgYC-b6g_j7Qo65fV"
        const val DEFAULT_FB_USERS = "https://fabstech-security-lab-default-rtdb.firebaseio.com/users.json"
    }

    private val CHANNEL_ID = "sentinelcam_cctv_channel"
    private val NOTIF_ID = 1001

    private val mainHandler = Handler(Looper.getMainLooper())
    private val chunkStopHandler = Handler(Looper.getMainLooper())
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
    private var intercomManager: WebRtcIntercomManager? = null

    @Volatile private var isServiceRunning = false
    private var isCameraReady = false
    private var isSwitchingLens = false

    private var remoteRecording = true
    private var currentLens = "back"
    private var currentFlash = false
    private var currentZoom = 1.0f

    private var prevLuma: ByteArray? = null
    @Volatile private var motionDetectedInChunk = false

    private val chunkStopRunnable = Runnable {
        if (isServiceRunning && activeRecording != null) {
            try { activeRecording?.stop() } catch (_: Exception) {}
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("FabsTech • Connecting..."))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FabsTechCam::WakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L)

        isServiceRunning = true
        initCameraProvider()
        startRemoteCommandPoller()

        val (sbUrl, sbKey) = getSbConfig()
        intercomManager = WebRtcIntercomManager(this, sbUrl, sbKey) { statusText ->
            Log.i("FabsTechCam", statusText)
        }
        intercomManager?.start()
    }

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onDestroy() {
        isServiceRunning = false
        intercomManager?.stop()
        intercomManager = null
        releaseCamera()
        mainHandler.removeCallbacksAndMessages(null)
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
            try {
                cameraProvider = future.get()
                if (remoteRecording) {
                    bindCamera()
                } else {
                    releaseCamera()
                    updateNotification("Standby • Camera off (Paused remotely)")
                }
            } catch (e: Exception) {
                Log.e("FabsTechCam", "Camera provider failed", e)
                updateNotification("Camera init failed")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun releaseCamera() {
        try {
            chunkStopHandler.removeCallbacks(chunkStopRunnable)
            activeRecording?.stop()
            activeRecording = null
            cameraProvider?.unbindAll()
            boundCamera = null
            videoCapture = null
            isCameraReady = false
        } catch (e: Exception) {
            Log.e("FabsTechCam", "Release camera error: ${e.message}")
        }
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        if (!remoteRecording) {
            releaseCamera()
            updateNotification("Standby • Camera off (Paused remotely)")
            return
        }

        isCameraReady = false

        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.SD))
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(analysisExecutor) { frame -> analyzeMotion(frame) } }

        val selector = if (currentLens.equals("front", ignoreCase = true)) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        try {
            provider.unbindAll()
            boundCamera = provider.bindToLifecycle(this, selector, videoCapture, imageAnalyzer)
            isCameraReady = true
            isSwitchingLens = false
            applyCameraControls()
            startRecordingIfNeeded()
        } catch (e: Exception) {
            isSwitchingLens = false
            Log.e("FabsTechCam", "Camera bind failed", e)
            updateNotification("Camera error: ${e.message}")
        }
    }

    private fun applyCameraControls() {
        val cam = boundCamera ?: return
        try {
            val useTorch = currentLens.equals("back", ignoreCase = true) && currentFlash
            if (cam.cameraInfo.hasFlashUnit()) {
                cam.cameraControl.enableTorch(useTorch)
            }
            val zoomState = cam.cameraInfo.zoomState.value
            val maxZ = zoomState?.maxZoomRatio ?: 5.0f
            cam.cameraControl.setZoomRatio(currentZoom.coerceIn(1.0f, maxZ))
        } catch (e: Exception) {
            Log.e("FabsTechCam", "Control error: ${e.message}")
        }
    }

    private fun startRemoteCommandPoller() {
        commandExecutor.execute {
            var pollCount = 0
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
                                val wantLens = obj.optString("camera_lens", "back").lowercase(Locale.ROOT)
                                val wantFlash = obj.optBoolean("flashlight", false)
                                val wantZoom = obj.optDouble("zoom_ratio", 1.0).toFloat()

                                mainHandler.post {
                                    handleRemoteState(wantRec, wantLens, wantFlash, wantZoom)
                                }
                            }
                        }
                    }

                    if (pollCount % 4 == 0) {
                        pushLocationToSupabase()
                    }
                    pollCount++
                } catch (e: Exception) {
                    Log.w("FabsTechCam", "Poll error (retrying): ${e.message}")
                }
                try { Thread.sleep(3000L) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun pushLocationToSupabase() {
        try {
            val hasFine = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasFine && !hasCoarse) return

            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc = (if (hasFine) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: return

            val (sbUrl, sbKey) = getSbConfig()
            val isoTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())

            val payload = JSONObject().apply {
                put("latitude", loc.latitude)
                put("longitude", loc.longitude)
                put("location_updated_at", isoTime)
            }

            val req = Request.Builder()
                .url("$sbUrl/rest/v1/device_commands?id=eq.front_gate")
                .addHeader("Authorization", "Bearer $sbKey")
                .addHeader("apikey", sbKey)
                .addHeader("Content-Type", "application/json")
                .addHeader("Prefer", "return=minimal")
                .patch(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).execute().close()
        } catch (e: Exception) {
            Log.w("FabsTechCam", "Location push skipped: ${e.message}")
        }
    }

    private fun handleRemoteState(wantRec: Boolean, wantLens: String, wantFlash: Boolean, wantZoom: Float) {
        if (!isServiceRunning || isSwitchingLens) return

        val lensChanged = wantLens != currentLens
        val flashChanged = wantFlash != currentFlash
        val zoomChanged = abs(wantZoom - currentZoom) > 0.05f
        val recChanged = wantRec != remoteRecording

        remoteRecording = wantRec
        currentFlash = wantFlash
        currentZoom = wantZoom

        if (recChanged) {
            if (remoteRecording) {
                currentLens = wantLens
                if (!isCameraReady) bindCamera() else startRecordingIfNeeded()
            } else {
                releaseCamera()
                updateNotification("Standby • Camera off (Paused remotely)")
            }
            return
        }

        if (!remoteRecording) return

        if (lensChanged) {
            isSwitchingLens = true
            currentLens = wantLens
            chunkStopHandler.removeCallbacks(chunkStopRunnable)
            updateNotification("Switching to ${currentLens.uppercase()} lens...")
            try { activeRecording?.stop() } catch (_: Exception) {}
            activeRecording = null
            mainHandler.postDelayed({
                if (isServiceRunning && remoteRecording) bindCamera()
            }, 500L)
            return
        }

        if (flashChanged || zoomChanged) {
            applyCameraControls()
        }
    }

    private fun startRecordingIfNeeded() {
        if (!isServiceRunning || !remoteRecording || !isCameraReady || isSwitchingLens) return
        if (activeRecording != null) return
        recordNextChunk()
    }

    private fun recordNextChunk() {
        if (!isServiceRunning || !remoteRecording || !isCameraReady || isSwitchingLens) return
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

        try {
            activeRecording = capture.output
                .prepareRecording(this, outputOptions)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        activeRecording = null
                        chunkStopHandler.removeCallbacks(chunkStopRunnable)

                        val hadMotion = motionDetectedInChunk
                        if (!event.hasError() && outputFile.length() > 10_000L) {
                            if (motionOnly && !hadMotion) {
                                outputFile.delete()
                            } else {
                                uploadExecutor.execute {
                                    uploadToSupabase(outputFile, fileName, safeCam, camName, 60, hadMotion)
                                }
                            }
                        } else {
                            outputFile.delete()
                        }

                        if (isServiceRunning && remoteRecording && !isSwitchingLens) {
                            mainHandler.postDelayed({ startRecordingIfNeeded() }, 300L)
                        }
                    }
                }

            chunkStopHandler.removeCallbacks(chunkStopRunnable)
            chunkStopHandler.postDelayed(chunkStopRunnable, 60_000L)
        } catch (e: Exception) {
            activeRecording = null
            Log.e("FabsTechCam", "Start recording error: ${e.message}")
        }
    }

    private fun analyzeMotion(image: ImageProxy) {
        try {
            val buffer = image.planes[0].buffer
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            val previous = prevLuma
            if (previous != null && previous.size == data.size) {
                var diffSum = 0L
                var samples = 0
                var i = 0
                while (i < data.size) {
                    diffSum += abs((data[i].toInt() and 0xFF) - (previous[i].toInt() and 0xFF))
                    samples++
                    i += 64
                }
                if (samples > 0 && (diffSum / samples) > 18) motionDetectedInChunk = true
            }
            prevLuma = data
        } finally {
            image.close()
        }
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
            val uploadReq = Request.Builder()
                .url("$sbUrl/storage/v1/object/cctv-clips/$filePath")
                .addHeader("Authorization", "Bearer $sbKey")
                .addHeader("apikey", sbKey)
                .addHeader("Content-Type", "video/mp4")
                .post(file.asRequestBody("video/mp4".toMediaType()))
                .build()

            httpClient.newCall(uploadReq).execute().use { resp ->
                if (!resp.isSuccessful) return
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

            httpClient.newCall(dbReq).execute().close()
        } catch (e: Exception) {
            Log.e("FabsTechCam", "Upload error", e)
        } finally {
            file.delete()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "FABSTECH CAM Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FABSTECH CAM")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
