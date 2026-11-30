package com.example.findx

import android.app.*
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.location.Location
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.*
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class FindXService : Service() {
    private lateinit var client: FusedLocationProviderClient
    private lateinit var deviceId: String
    private val handler = Handler(Looper.getMainLooper())
    private var ringPlayer: MediaPlayer? = null
    private var torchOn = false

    override fun onCreate() {
        super.onCreate()
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        deviceId = p.getString("device_id", null) ?: run {
            val id = Build.MODEL + "-" + System.currentTimeMillis()
            p.edit().putString("device_id", id).apply()
            id
        }
        client = LocationServices.getFusedLocationProviderClient(this)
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
        startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    }

    // ---------- Send location + battery every 15s ----------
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

    // ---------- Check server every 10s for ring/flashlight/commands ----------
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
                        handleCommand(pending.getInt("id"), pending.getString("type"))
                    }
                }
                c.disconnect()
            } catch (e: Exception) {}
        }.start()
    }

    // ---------- Ring (loud, even in silent mode) ----------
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

    // ---------- Commands (photo/audio/locate) ----------
    private fun handleCommand(commandId: Int, type: String) {
        when (type) {
            "locate_now" -> {
                sendUpdate()
                sendCommandResult(commandId, "location_sent")
            }
            "photo_front", "photo_back", "audio_record" -> {
                // Lightweight placeholder: full camera/audio capture requires
                // CameraX / AudioRecord integration (see note below).
                sendCommandResult(commandId, "not_implemented")
            }
        }
    }

    private fun sendCommandResult(commandId: Int, result: String) {
        Thread {
            try {
                val json = JSONObject()
                    .put("command_id", commandId)
                    .put("result_data", result)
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

    override fun onBind(intent: android.content.Intent?) = null
    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopRinging()
        setTorch(false)
        super.onDestroy()
    }
}
