package com.example.findx

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {
    val BG = Color.parseColor("#0A0A0F")
    val CARD = Color.parseColor("#17121F")
    val TXT = Color.parseColor("#F2F0F7")
    val DIM = Color.parseColor("#9690A8")
    val ACCENT = Color.parseColor("#A855F7")
    val GREEN = Color.parseColor("#34D399")
    val PERM_REQ = 55

    lateinit var p: android.content.SharedPreferences

    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    fun box(c: Int, r: Int = 16) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    fun tv(t: String, s: Float = 14f, c: Int = TXT, b: Boolean = false) = TextView(this).apply {
        text = t; textSize = s; setTextColor(c); if (b) setTypeface(null, Typeface.BOLD)
    }
    fun btn(t: String, bg: Int, fg: Int, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; background = box(bg, 12); setTextColor(fg)
        setOnClickListener { f() }
    }
    fun col() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(48), dp(24), dp(24))
        setBackgroundColor(BG)
    }
    fun add(parent: LinearLayout, v: View, top: Int = 12) {
        parent.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    val requiredPerms = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    fun allGranted(): Boolean = requiredPerms.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    fun deviceId(): String {
        val existing = p.getString("device_id", null)
        if (existing != null) return existing
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: (Build.MODEL + "-" + System.currentTimeMillis())
        p.edit().putString("device_id", id).apply()
        return id
    }

    fun isRegistered(): Boolean = p.getBoolean("registered", false)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        p = getSharedPreferences("cfg", MODE_PRIVATE)
        if (!allGranted()) {
            showPermissionScreen()
        } else if (!isRegistered()) {
            showRegistrationScreen()
        } else {
            showHome()
        }
    }

    fun logoRow(): LinearLayout {
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        val logo = ImageView(this).apply { setImageResource(R.drawable.ic_logo) }
        row.addView(logo, LinearLayout.LayoutParams(dp(48), dp(48)))
        row.addView(tv("  FIND X", 26f, ACCENT, true))
        return row
    }

    // ---------- Screen 1: permissions ----------
    fun showPermissionScreen() {
        val l = col()
        l.gravity = Gravity.CENTER_VERTICAL
        add(l, logoRow())
        add(l, tv("FIND X needs Location, Camera and Microphone access so you can locate and verify this phone remotely.",
            14f, DIM), 30)
        add(l, btn("Grant Permissions", ACCENT, Color.WHITE) {
            ActivityCompat.requestPermissions(this, requiredPerms, PERM_REQ)
        }, 24)
        setContentView(l)
        ActivityCompat.requestPermissions(this, requiredPerms, PERM_REQ)
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        if (allGranted()) {
            if (!isRegistered()) showRegistrationScreen() else showHome()
        } else {
            Toast.makeText(this, "All permissions are required for FIND X to work.", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- Screen 2: registration (name this device) ----------
    fun showRegistrationScreen() {
        val l = col()
        l.gravity = Gravity.CENTER_VERTICAL
        add(l, logoRow())
        add(l, tv("Set up this device", 13f, DIM), 4)
        add(l, tv("Give this phone a name so you can recognize it in the owner panel.\n(e.g. \"My Phone\", \"Dad's Phone\")",
            14f, TXT), 30)
        val nameInput = EditText(this).apply {
            hint = "e.g. My Phone"
            background = box(CARD, 12)
            setTextColor(TXT)
            setHintTextColor(DIM)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        add(l, nameInput, 14)
        val status = tv("", 13f, DIM)
        val submit = btn("Continue", ACCENT, Color.WHITE) {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                status.text = "Please enter a name for this device."
                return@btn
            }
            status.text = "Registering..."
            val payload = JSONObject().put("device_id", deviceId()).put("name", name).toString()
            api("POST", "/device/register", payload) { code, j ->
                if (code == 200) {
                    p.edit().putBoolean("registered", true).putString("device_name", name).apply()
                    showHome()
                } else {
                    status.text = j.optString("error", "Something went wrong. Please try again.")
                }
            }
        }
        add(l, submit, 20)
        add(l, status, 12)
        setContentView(l)
    }

    // ---------- Screen 3: home ----------
    fun showHome() {
        startService(Intent(this, FindXService::class.java))
        val root = col()
        val sv = ScrollView(this).apply { setBackgroundColor(BG); addView(root) }

        add(root, logoRow(), 0)
        add(root, tv("Remote device protection", 13f, DIM), 2)

        val name = p.getString("device_name", "This device") ?: "This device"
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = box(CARD); setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        statusCard.addView(tv("DEVICE NAME", 11f, DIM))
        statusCard.addView(tv(name, 16f, TXT, true))
        statusCard.addView(tv("ACTIVE - syncing in background", 13f, GREEN, true).apply {
            setPadding(0, dp(8), 0, 0)
        })
        add(root, statusCard, 24)

        val ownerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = box(CARD); setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        ownerCard.addView(tv("OWNER ACCESS", 11f, DIM))
        ownerCard.addView(tv("Enter the owner password to view and control all your devices.", 13f, DIM).apply {
            setPadding(0, dp(4), 0, dp(10))
        })
        val pwInput = EditText(this).apply {
            hint = "Owner password"
            inputType = 129
            background = box(BG, 10)
            setTextColor(TXT)
            setHintTextColor(DIM)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        ownerCard.addView(pwInput)
        val loginBtn = btn("Login as Owner", ACCENT, Color.WHITE) {
            if (pwInput.text.toString() == Config.OWNER_PASSWORD) showOwnerPanel()
            else Toast.makeText(this, "Incorrect owner password.", Toast.LENGTH_SHORT).show()
        }
        ownerCard.addView(loginBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        add(root, ownerCard, 14)

        setContentView(sv)
    }

    // ---------- Screen 4: owner panel ----------
    fun showOwnerPanel() {
        val root = col()
        val sv = ScrollView(this).apply { setBackgroundColor(BG); addView(root) }
        add(root, logoRow(), 0)
        add(root, tv("Owner Panel", 13f, DIM), 2)
        add(root, btn("<- Back", CARD, TXT) { showHome() }, 16)
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(root, listLayout, 14)
        setContentView(sv)
        loadDevices(listLayout)
    }

    fun api(method: String, path: String, body: String? = null, cb: (Int, JSONObject) -> Unit) {
        Thread {
            var code = 0
            var js: JSONObject
            try {
                val c = URL(Config.SERVER_URL + path).openConnection() as HttpURLConnection
                c.requestMethod = method
                c.connectTimeout = 20000
                c.readTimeout = 20000
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("X-API-Key", Config.API_KEY)
                if (body != null) {
                    c.doOutput = true
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                code = c.responseCode
                val s = (if (code < 400) c.inputStream else c.errorStream).bufferedReader().readText()
                js = JSONObject(s)
            } catch (e: Exception) {
                js = JSONObject().put("error", e.message ?: "Network error")
            }
            runOnUiThread { cb(code, js) }
        }.start()
    }

    fun loadDevices(container: LinearLayout) {
        api("GET", "/api/devices") { code, j ->
            container.removeAllViews()
            if (code != 200) {
                container.addView(tv(j.optString("error", "Could not load devices"), 13f, Color.RED))
                return@api
            }
            val arr = j.getJSONArray("devices")
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = box(CARD)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                card.addView(tv(d.optString("name", "Unknown"), 16f, TXT, true))
                card.addView(tv("Battery: " + (if (d.isNull("battery")) "-" else d.getInt("battery").toString() + "%"), 12f, DIM))
                val row = LinearLayout(this)
                row.addView(btn(if (d.optBoolean("ring_active")) "Stop Ring" else "Ring", ACCENT, Color.WHITE) {
                    val action = if (d.optBoolean("ring_active")) "off" else "on"
                    api("POST", "/api/ring/${d.getString("device_id")}/$action") { _, _ -> loadDevices(container) }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0, 0, dp(6), 0) })
                row.addView(btn(if (d.optBoolean("flashlight_active")) "Torch Off" else "Torch On", CARD, TXT) {
                    val action = if (d.optBoolean("flashlight_active")) "off" else "on"
                    api("POST", "/api/flashlight/${d.getString("device_id")}/$action") { _, _ -> loadDevices(container) }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                add(container, card, 10)
            }
            if (arr.length() == 0) container.addView(tv("No devices registered yet.", 13f, DIM))
        }
    }
}
