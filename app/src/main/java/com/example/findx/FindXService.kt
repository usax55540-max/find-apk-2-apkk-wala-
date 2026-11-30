package com.example.findx

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.location.Location
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.BatteryManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.location.LocationServices
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class FindXService : LifecycleService() {
    private lateinit var client: com.google.android.gms.location.FusedLocationProviderClient
    private lateinit var deviceId: String
    private val handler = Handler(Looper.getMainLooper())
    private var ringPlayer: MediaPlayer? = null
    private var torchOn = false
    private lateinit var cameraExecutor: ExecutorService
    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var isBusy = false
    private val processingCommands = mutableSetOf<Int>()

    override fun onCreate() {
        super.onCreate()
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        deviceId = p.getString("device_id", null) ?: run {
            val id = Build.MODEL + "-" + System.currentTimeMillis()
            p.edit().putString("device_id", id).apply()
            id
        }
        client = LocationServices.getFusedLocationProviderClient(this)
        cameraExecutor = Executors.newSingleThreadExecutor()
        startForegroundNotif()
        startUpdateLoop()
        startStateCheckLoop()
    }

    private fun startForegroundNotif() {
        val channel = NotificationChannel("findx", "FIND X", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        val notif = NotificationCompat.Builder(this, "findx")
            .setContentTitle("FIND X is active")
            .setContentText("Syncing location and status")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .build()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(1, notif, type)
    }

    // ---------- Location + battery every 15s ----------
    private fun startUpdateLoop() {
        val r = object : Runnable {
            override fun run() {
                sendUpdate()
                handler.postDelayed(this, 15_000)
            }
        }
        handler.post(r)
    }

    private fun sendUpdate() {
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        client.lastLocation.addOnSuccessListener { loc: Location? ->
            Thread {
                try {
                    val json = JSONObject()
                        .put("device_id", deviceId)
                        .put("lat", loc?.latitude)
                        .put("lng", loc?.longitude)
                        .put("battery", battery)
                        .put("charging", charging)
                        .toString()
                    post("/device/update", json)
                } catch (e: Exception) {}
            }.start()
        }
    }

    // ---------- Check server every 10s ----------
    private fun startStateCheckLoop() {
        val r = object : Runnable {
            override fun run() {
                checkState()
                handler.postDelayed(this, 10_000)
            }
        }
        handler.post(r)
    }

    private fun checkState() {
        Thread {
            try {
                val url = URL(Config.SERVER_URL + "/device/state?device_id=" + deviceId)
                val c = url.openConnection() as HttpURLConnection
                c.requestMethod = "GET"
                c.connectTimeout = 10000
                c.readTimeout = 10000
                c.setRequestProperty("X-API-Key", Config.API_KEY)
                val code = c.responseCode
                if (code == 200) {
                    val body = c.inputStream.bufferedReader().readText()
                    val j = JSONObject(body)
                    val shouldRing = j.optBoolean("ring", false)
                    val shouldFlash = j.optBoolean("flashlight", false)
                    handler.post {
                        if (shouldRing) startRinging() else stopRinging()
                        setTorch(shouldFlash)
                    }
                    val pending = j.optJSONObject("pending_command")
                    if (pending != null) {
                        val cid = pending.getInt("id")
                        if (!processingCommands.contains(cid)) {
                            processingCommands.add(cid)
                            handler.post { handleCommand(cid, pending.getString("type")) }
                        }
                    }
                }
                c.disconnect()
            } catch (e: Exception) {}
        }.start()
    }

    // ---------- Ring ----------
    private fun startRinging() {
        if (ringPlayer != null) return
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ringPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@FindXService, uri)
                isLooping = true
                prepare()
                start()
            }
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_ALARM,
                am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {}
    }

    private fun stopRinging() {
        ringPlayer?.let {
            try { it.stop(); it.release() } catch (e: Exception) {}
        }
        ringPlayer = null
    }

    // ---------- Flashlight ----------
    private fun setTorch(on: Boolean) {
        if (on == torchOn) return
        try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (camId != null) {
                cm.setTorchMode(camId, on)
                torchOn = on
            }
        } catch (e: Exception) {}
    }

    // ---------- Commands ----------
    private fun handleCommand(commandId: Int, type: String) {
        when (type) {
            "locate_now" -> {
                sendUpdate()
                sendCommandResult(commandId, "location_sent")
            }
            "photo_front" -> capturePhoto(commandId, true)
            "photo_back" -> capturePhoto(commandId, false)
            "audio_record" -> recordAudio(commandId)
        }
    }

    private fun capturePhoto(commandId: Int, front: Boolean) {
        if (isBusy) { sendCommandResult(commandId, "device busy, try again"); return }
        isBusy = true
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val imageCapture = ImageCapture.Builder().build()
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, imageCapture)

                imageCapture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            sendCommandResult(commandId, b64, "image/jpeg")
                        } catch (e: Exception) {
                            sendCommandResult(commandId, "error: " + e.message)
                        } finally {
                            image.close()
                            handler.post { provider.unbindAll() }
                            isBusy = false
                        }
                    }
                    override fun onError(exception: ImageCaptureException) {
                        sendCommandResult(commandId, "error: " + exception.message)
                        handler.post { provider.unbindAll() }
                        isBusy = false
                    }
                })
            } catch (e: Exception) {
                sendCommandResult(commandId, "error: " + e.message)
                isBusy = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun recordAudio(commandId: Int) {
        if (isBusy) { sendCommandResult(commandId, "device busy, try again"); return }
        isBusy = true
        try {
            audioFile = File(cacheDir, "findx_audio_${System.currentTimeMillis()}.m4a")
            mediaRecorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(audioFile!!.absolutePath)
                prepare()
                start()
            }
            handler.postDelayed({ stopAndUploadAudio(commandId) }, 10_000)
        } catch (e: Exception) {
            sendCommandResult(commandId, "error: " + e.message)
            isBusy = false
        }
    }

    private fun stopAndUploadAudio(commandId: Int) {
        try {
            mediaRecorder?.apply { stop(); release() }
            mediaRecorder = null
            val bytes = audioFile?.readBytes()
            if (bytes != null) {
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                sendCommandResult(commandId, b64, "audio/mp4")
            } else {
                sendCommandResult(commandId, "error: no audio data")
            }
            audioFile?.delete()
        } catch (e: Exception) {
            sendCommandResult(commandId, "error: " + e.message)
        } finally {
            isBusy = false
        }
    }

    private fun sendCommandResult(commandId: Int, data: String, mediaType: String = "text") {
        processingCommands.remove(commandId)
        Thread {
            try {
                val json = JSONObject()
                    .put("command_id", commandId)
                    .put("result_data", data)
                    .put("media_type", mediaType)
                    .toString()
                post("/device/command_result", json)
            } catch (e: Exception) {}
        }.start()
    }

    private fun post(path: String, json: String) {
        val c = URL(Config.SERVER_URL + path).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-API-Key", Config.API_KEY)
        c.outputStream.use { it.write(json.toByteArray()) }
        c.responseCode
        c.disconnect()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopRinging()
        setTorch(false)
        super.onDestroy()
    }
}
