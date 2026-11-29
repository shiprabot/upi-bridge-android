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
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.ContextThemeWrapper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BridgeService : Service() {

    private data class Pending(val orderId: String, val mid: String, val amount: Double)

    companion object {
        private const val CHANNEL_ID = "upi_bridge"
        private const val NOTIF_ID = 1
        private const val POLL_MS = 3000L
        private const val PAYTM_URL = "https://securegw.paytm.in/merchant-status/getTxnStatus"
        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"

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
    private var blockedUntil = 0L
    private val lastLogged = HashMap<String, Pair<String, Long>>()

    // Background WebView used only to re-ask Paytm with a real Chromium engine (see checkOrder()).
    // Created lazily on the main thread the first time it is needed; never attached to a window.
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var webView: WebView? = null
    @Volatile private var webViewFailed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        val want = getSharedPreferences("bridge", Context.MODE_PRIVATE).getBoolean("want", false)
        if (!want) {
            stopSelf()
            return START_NOT_STICKY
        }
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
        ui.post { webView?.destroy(); webView = null }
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
            .setContentText("Checking for payments every 3 seconds")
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
        Bus.log("Bridge started. Asking your Worker for pending orders every 3 seconds.")
        var lastErr = ""
        var idleLogged = false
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
                    for (o in orders) {
                        if (!alive) break
                        checkOrder(base, secret, o)
                    }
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

    /** Lazily creates one off-screen WebView, reused for every check. Must only be touched via ui.post{}. */
    private fun ensureWebView(): WebView? {
        if (webView != null || webViewFailed) return webView
        val latch = CountDownLatch(1)
        ui.post {
            try {
                CookieManager.getInstance().setAcceptCookie(true)
                val themed = ContextThemeWrapper(applicationContext, android.R.style.Theme_DeviceDefault)
                val wv = WebView(themed)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                webView = wv
            } catch (e: Exception) {
                webViewFailed = true
                Bus.log("Could not create the background WebView (${e.message}). Falling back is not possible; restart the app.")
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        return webView
    }

    /**
     * Navigates the background WebView straight to Paytm's status endpoint (a real Chromium
     * engine, same as Chrome) and reads back whatever text the page renders. This has no relation
     * to any Paytm Business login: business.paytm.com and securegw.paytm.in are different domains,
     * so login cookies are never sent here. The only thing a real browser engine can do that a raw
     * HTTP client cannot is execute Akamai's JavaScript bot-check and carry the cookie it sets; this
     * is not guaranteed to get a different answer than the direct HTTP call did.
     */
    private fun fetchViaWebView(url: String): Pair<Int, String>? {
        val wv = ensureWebView() ?: return null
        val resultHolder = arrayOfNulls<String>(1)
        val latch = CountDownLatch(1)
        ui.post {
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    view?.evaluateJavascript("(function(){return document.body ? document.body.innerText : '';})();") { value ->
                        resultHolder[0] = value
                        if (latch.count > 0) latch.countDown()
                    }
                }

                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    if (latch.count > 0) latch.countDown()
                }
            }
            wv.loadUrl(url)
        }
        if (!latch.await(15, TimeUnit.SECONDS)) return null
        val raw = resultHolder[0] ?: return null
        // evaluateJavascript's callback value is a JSON-quoted string (e.g. "{\"a\":1}"); unwrap it.
        val text = try {
            (JSONTokener(raw).nextValue() as? String) ?: raw
        } catch (e: Exception) {
            raw
        }
        return Pair(200, text)
    }

    private fun checkOrder(base: String, secret: String, o: Pending) {
        if (System.currentTimeMillis() < blockedUntil) return
        val shortId = o.orderId.takeLast(8)
        val json = JSONObject().put("MID", o.mid).put("ORDERID", o.orderId).toString()
        val url = PAYTM_URL + "?JsonData=" + URLEncoder.encode(json, "UTF-8")

        val (code, text) = fetchViaWebView(url) ?: run {
            note(o, "net", "The background Chrome engine could not load Paytm's page in time.")
            return
        }
        val blockedPage = Regex("access\\s*denied", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
            Regex("edgesuite", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (blockedPage) {
            blockedUntil = System.currentTimeMillis() + 60000
            Bus.log("Paytm BLOCKED this phone's request even via the embedded Chrome engine (Access Denied). Pausing Paytm checks for 60 seconds.")
            return
        }
        val j = try {
            JSONObject(text)
        } catch (e: Exception) {
            note(o, "nonjson$code", "#$shortId: Paytm replied with something that is not JSON")
            return
        }

        val status = j.optString("STATUS")
        val respCode = j.optString("RESPCODE")
        val respMsg = j.optString("RESPMSG")
        if (status != "TXN_SUCCESS") {
            note(o, "$status/$respCode", "#$shortId Rs ${money(o.amount)} -> ${status.ifBlank { "?" }} ($respCode $respMsg)")
            return
        }

        val gotOrder = j.optString("ORDERID")
        val paid = j.optString("TXNAMOUNT").toDoubleOrNull()
        val utr = j.optString("BANKTXNID").ifBlank { j.optString("TXNID") }
        if (gotOrder != o.orderId) {
            note(o, "otherorder", "Ignored: Paytm answered for a different order ($gotOrder).")
            return
        }
        if (paid == null || Math.round(paid * 100) != Math.round(o.amount * 100)) {
            note(o, "amount", "#$shortId amount mismatch: expected ${money(o.amount)}, Paytm says ${j.optString("TXNAMOUNT")}. Not confirming.")
            return
        }
        if (utr.isBlank()) {
            note(o, "noutr", "#$shortId is paid but Paytm gave no bank reference (UTR). Not confirming.")
            return
        }

        val raw = JSONObject()
            .put("STATUS", status)
            .put("ORDERID", gotOrder)
            .put("TXNAMOUNT", j.optString("TXNAMOUNT"))
            .put("RESPCODE", respCode)
        val body = JSONObject()
            .put("orderId", o.orderId)
            .put("utr", utr)
            .put("amount", paid)
            .put("raw", raw)
            .toString()
        val (c2, t2) = try {
            http(
                "POST", "$base/api/bridge/confirm",
                mapOf(
                    "x-proxy-secret" to secret,
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to "UpiBridgeAndroid/1.0"
                ),
                body, 10000
            )
        } catch (e: Exception) {
            note(o, "confirmnet", "Could not reach the Worker to confirm #$shortId (${e.message}). Will retry.")
            return
        }
        if (c2 in 200..299) {
            Bus.log("PAID  #$shortId  Rs ${money(paid)}  UTR $utr  -> confirmed on your Worker")
        } else {
            val msg = try {
                JSONObject(t2).optJSONObject("error")?.optString("message") ?: "HTTP $c2"
            } catch (e: Exception) {
                "HTTP $c2"
            }
            note(o, "confirm$c2", "Worker refused to confirm #$shortId: $msg")
        }
    }

    /* ------------------------------ helpers ------------------------------ */

    private fun chromeHeaders() = mapOf(
        "User-Agent" to CHROME_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "en-IN,en;q=0.9,hi;q=0.8",
        "Cache-Control" to "no-cache"
    )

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
