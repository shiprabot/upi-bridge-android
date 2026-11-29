package com.upibridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class BridgeService : Service() {

    private data class Pending(val orderId: String, val mid: String, val amount: Double)

    companion object {
        private const val CHANNEL_ID = "upi_bridge"
        private const val NOTIF_ID = 1
        private const val POLL_MS = 5000L

        fun start(ctx: Context) {
            val i = Intent(ctx, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BridgeService::class.java))
        }
    }

    @Volatile private var alive = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val lastLogged = HashMap<String, Pair<String, Long>>()


    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        val want = getSharedPreferences("bridge", Context.MODE_PRIVATE).getBoolean("want", false)
        if (!want) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {   // revive the notification listener if Android detached it
            android.service.notification.NotificationListenerService.requestRebind(
                android.content.ComponentName(this, PaytmNotificationListener::class.java))
        } catch (e: Exception) { }
        if (!alive) {
            alive = true
            Bus.running = true
            acquireWakeLock()
            worker = Thread { loop() }.apply {
                isDaemon = true
                start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        Bus.running = false
        worker?.interrupt()
        wakeLock?.let { if (it.isHeld) it.release() }
        Bus.log("Bridge stopped.")
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "UPI Bridge", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        val notification = builder
            .setContentTitle("UPI Bridge Running")
            .setContentText("Listening for Paytm payment notifications")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UpiBridge:poll").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    /* ------------------------------ main loop ------------------------------ */

    private fun loop() {
        Bus.log("Bridge started. Listening for Paytm payment notifications.")
        var lastErr = ""
        var idleLogged = false
        var lastCount = -1
        while (alive) {
            val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
            val base = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
            val secret = (prefs.getString("secret", "") ?: "").trim()
            try {
                if (base.isEmpty() || secret.isEmpty()) throw Exception("Worker URL or secret is empty")
                val orders = fetchPending(base, secret)
                Bus.lastOkAt = System.currentTimeMillis()
                Bus.lastError = ""
                if (lastErr.isNotEmpty()) {
                    Bus.log("Connected to your Worker again.")
                    lastErr = ""
                }
                lastLogged.keys.retainAll(orders.map { it.orderId }.toSet())
                if (orders.isEmpty()) {
                    if (!idleLogged) {
                        Bus.log("Connected. No pending orders right now.")
                        idleLogged = true
                    }
                } else {
                    idleLogged = false
                    val n = orders.size
                    if (n != lastCount) Bus.log("$n order(s) waiting for payment. Listening for the Paytm payment notification.")
                    lastCount = n
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                val m = e.message ?: e.javaClass.simpleName
                Bus.lastError = m
                if (m != lastErr) {
                    Bus.log("Worker problem: $m")
                    lastErr = m
                }
            }
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun fetchPending(base: String, secret: String): List<Pending> {
        val (code, text) = http(
            "GET", "$base/api/bridge/pending",
            mapOf("x-proxy-secret" to secret, "Accept" to "application/json", "User-Agent" to "UpiBridgeAndroid/1.0"),
            null, 10000
        )
        val j = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw Exception("Worker answered HTTP $code (not JSON). Check the Worker URL.")
        }
        if (code == 401) throw Exception("Wrong secret (HTTP 401). Copy it again from Admin.")
        if (code == 503) throw Exception("The Worker has no bridge secret yet. Generate one in Admin > Merchants.")
        if (code !in 200..299 || !j.optBoolean("success", false)) {
            val msg = j.optJSONObject("error")?.optString("message") ?: "HTTP $code"
            throw Exception(msg)
        }
        val arr = j.optJSONArray("orders") ?: JSONArray()
        val out = ArrayList<Pending>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(Pending(o.optString("orderId"), o.optString("mid"), o.optDouble("amount")))
        }
        return out
    }

    /* ------------------------------ helpers ------------------------------ */

    private fun money(v: Double) = String.format(Locale.US, "%.2f", v)

    /** Logs a line for an order only when its state changes (or every 30 seconds), so the log stays readable. */
    private fun note(o: Pending, key: String, msg: String) {
        val now = System.currentTimeMillis()
        val prev = lastLogged[o.orderId]
        if (prev == null || prev.first != key || now - prev.second > 30000) {
            lastLogged[o.orderId] = Pair(key, now)
            Bus.log(msg)
        }
    }

    private fun http(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Pair(code, text)
        } finally {
            c.disconnect()
        }
    }
}
