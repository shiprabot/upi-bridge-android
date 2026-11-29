package com.upibridge.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var urlInput: EditText
    private lateinit var secretInput: EditText
    private lateinit var toggleButton: Button
    private lateinit var statusText: TextView
    private lateinit var batteryButton: Button
    private lateinit var paytmButton: Button
    private lateinit var notifButton: Button
    private lateinit var paytmStatusText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logView: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var shownVersion = -1

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    private val prefs by lazy { getSharedPreferences("bridge", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        secretInput = findViewById(R.id.secretInput)
        toggleButton = findViewById(R.id.toggleButton)
        statusText = findViewById(R.id.statusText)
        batteryButton = findViewById(R.id.batteryButton)
        paytmButton = findViewById(R.id.paytmButton)
        notifButton = findViewById(R.id.notifButton)
        paytmStatusText = findViewById(R.id.paytmStatusText)
        logScroll = findViewById(R.id.logScroll)
        logView = findViewById(R.id.logView)

        urlInput.setText(prefs.getString("url", ""))
        secretInput.setText(prefs.getString("secret", ""))

        toggleButton.setOnClickListener { onToggle() }
        batteryButton.setOnClickListener { askBatteryExemption() }
        notifButton.setOnClickListener { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        paytmButton.setOnClickListener { startActivity(Intent(this, PaytmLoginActivity::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        saveInputs()
    }

    private fun saveInputs() {
        prefs.edit()
            .putString("url", urlInput.text.toString().trim())
            .putString("secret", secretInput.text.toString().trim())
            .apply()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun onToggle() {
        saveInputs()
        if (Bus.running) {
            prefs.edit().putBoolean("want", false).apply()
            BridgeService.stop(this)
            Bus.log("Stopping bridge...")
            return
        }
        val url = urlInput.text.toString().trim()
        val secret = secretInput.text.toString().trim()
        if (!url.startsWith("https://")) {
            toast("Worker URL must start with https://")
            return
        }
        if (secret.length < 8) {
            toast("Enter the Bridge Secret Key from Admin")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        prefs.edit().putBoolean("want", true).apply()
        BridgeService.start(this)
    }

    private fun askBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Already allowed. Android will not stop the bridge to save battery.")
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun refresh() {
        val running = Bus.running
        toggleButton.text = if (running) "STOP BRIDGE" else "START BRIDGE"
        toggleButton.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 16f * resources.displayMetrics.density
            setColor(if (running) Color.parseColor("#DC2626") else Color.parseColor("#059669"))
        }

        val now = System.currentTimeMillis()
        when {
            !running -> {
                statusText.text = "OFFLINE - bridge is stopped"
                statusText.setTextColor(Color.parseColor("#C62828"))
            }
            now - Bus.lastOkAt < 10000 -> {
                statusText.text = "ONLINE - connected to your Worker"
                statusText.setTextColor(Color.parseColor("#2E7D32"))
            }
            else -> {
                statusText.text = "RUNNING - cannot reach Worker" +
                    (if (Bus.lastError.isNotEmpty()) ": " + Bus.lastError else "")
                statusText.setTextColor(Color.parseColor("#EF6C00"))
            }
        }

        val mid = prefs.getString("paytm_mid", "") ?: ""
        val vpa = prefs.getString("paytm_vpa", "") ?: ""
        paytmStatusText.text = if (vpa.isNotEmpty()) {
            "Paytm synced: UPI " + vpa
        } else {
            "Not synced yet - tap \"Login Paytm Business\" below"
        }

        val listenerOn = android.provider.Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?.contains(packageName) == true
        notifButton.text = if (listenerOn) "Payment detection: ON (reading Paytm notifications)" else "Enable payment detection (notification access)"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryButton.text = if (pm.isIgnoringBatteryOptimizations(packageName)) {
            "Background running: ALLOWED"
        } else {
            "Allow background running (ignore battery optimization)"
        }

        if (shownVersion != Bus.version) {
            shownVersion = Bus.version
            logView.text = Bus.text()
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
