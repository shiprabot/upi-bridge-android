package com.upibridge.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * Shows the real Paytm Business website in an embedded WebView so the merchant logs in exactly
 * as they normally would (mobile number + password/OTP). Login cookies are kept by the system
 * CookieManager and persist across app restarts.
 *
 * IMPORTANT: business.paytm.com and securegw.paytm.in are different domains, so this login does
 * NOT give the background bridge any special access to the payment-status endpoint - cookies are
 * never shared across different domains. This screen exists only to read your UPI ID (and let you
 * paste your MID once) so they can be synced to the Worker automatically instead of typed by hand
 * in Admin. See BridgeService for how payments are actually checked.
 */
class PaytmLoginActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var vpaView: TextView
    private lateinit var midInput: EditText
    private lateinit var syncButton: Button
    private lateinit var statusView: TextView

    private var detectedVpa: String? = null
    private var detectedName: String? = null
    private var detectedMid: String? = null
    private var autoSynced = false
    private val handler = Handler(Looper.getMainLooper())
    private val scanner = object : Runnable {
        override fun run() {
            if (isFinishing) return
            webView.evaluateJavascript(DETECT_JS, null)   // SPA pages render late: keep re-scanning
            scanQr()
            handler.postDelayed(this, 2500)
        }
    }

    /** The UPI ID under the Paytm QR is part of the QR image, not page text, so decode the QR itself. */
    private fun scanQr() {
        if (detectedVpa != null && detectedMid != null) return
        try {
            val w = webView.width; val h = webView.height
            if (w <= 0 || h <= 0) return
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            webView.draw(Canvas(bmp))
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val res = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, px))))
            val q = android.net.Uri.parse(res.text)
            if (q.scheme.equals("upi", true)) {
                q.getQueryParameter("pa")?.let { onFound(it, q.getQueryParameter("pn") ?: "", q.getQueryParameter("mid")) }
            }
        } catch (e: Exception) { /* no QR on screen yet */ }
    }

    private fun onFound(vpa: String, name: String, mid: String?) {
        runOnUiThread {
            if (vpa.isNotBlank() && vpa != detectedVpa) {
                detectedVpa = vpa; detectedName = name
                vpaView.text = "Detected UPI ID: $vpa"
                Bus.log("Auto-detected UPI ID: $vpa")
            }
            if (!mid.isNullOrBlank() && midInput.text.isNullOrBlank()) { detectedMid = mid; midInput.setText(mid) }
            maybeEnableSync()
            if (!autoSynced && detectedVpa != null) { autoSynced = true; doSync() }
        }
    }

    private val prefs by lazy { getSharedPreferences("bridge", Context.MODE_PRIVATE) }

    inner class JsBridge {
        @JavascriptInterface
        fun onMerchantDetected(json: String) {
            runOnUiThread {
                try {
                    val j = JSONObject(json)
                    val vpa = j.optString("vpa").trim()
                    val name = j.optString("name").trim()
                    if (vpa.isNotEmpty()) onFound(vpa, name, j.optString("mid").ifBlank { null })
                } catch (e: Exception) {
                    // ignore malformed detection payloads
                }
            }
        }

        @JavascriptInterface
        fun onDetectError(msg: String) {
            // Non-fatal: the detector script threw on this page. Common on login/OTP pages.
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(this).apply {
            text = "Log in to Paytm Business below. Once logged in, open Settings / Profile so the UPI ID shown on screen can be detected."
            setPadding(24, 24, 24, 12)
        }
        root.addView(title)

        webView = WebView(this)
        webView.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(JsBridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                CookieManager.getInstance().flush()
                view?.evaluateJavascript(DETECT_JS, null)
            }
        }
        root.addView(webView)

        val bottom = ScrollView(this)
        val bottomInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 24)
        }

        vpaView = TextView(this).apply { text = "UPI ID not detected yet - open your Profile / QR page in the browser above." }
        bottomInner.addView(vpaView)

        midInput = EditText(this).apply {
            hint = "Merchant ID (optional - auto-filled if found)"
        }
        bottomInner.addView(midInput)

        syncButton = Button(this).apply {
            text = "Sync to Worker"
            isEnabled = false
            setOnClickListener { doSync() }
        }
        bottomInner.addView(syncButton)

        statusView = TextView(this)
        bottomInner.addView(statusView)

        bottom.addView(bottomInner)
        root.addView(bottom)

        setContentView(root)
        webView.loadUrl("https://business.paytm.com/")
        handler.postDelayed(scanner, 3000)

        midInput.setText(prefs.getString("paytm_mid", ""))
        midInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = maybeEnableSync()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
    }

    private fun maybeEnableSync() {
        syncButton.isEnabled = detectedVpa != null
    }

    private fun doSync() {
        val base = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
        val secret = (prefs.getString("secret", "") ?: "").trim()
        val mid = midInput.text.toString().trim()
        val vpa = detectedVpa ?: return
        if (base.isEmpty() || secret.isEmpty()) {
            Toast.makeText(this, "Set the Worker URL and Bridge Secret Key on the main screen first.", Toast.LENGTH_LONG).show()
            return
        }
        syncButton.isEnabled = false
        statusView.text = "Syncing..."
        Thread {
            val body = JSONObject()
                .put("mid", mid)
                .put("vpa", vpa)
                .put("name", detectedName ?: "")
                .toString()
            val result = try {
                Net.postJson(base, "/api/bridge/sync-merchant", secret, body)
            } catch (e: Exception) {
                Net.Result(0, e.message ?: "network error")
            }
            runOnUiThread {
                if (result.code in 200..299) {
                    prefs.edit().putString("paytm_mid", mid).putString("paytm_vpa", vpa).apply()
                    statusView.text = "Synced. MID and UPI ID saved on the Worker."
                    Bus.log("Synced merchant to Worker: MID ${mask(mid)}, UPI $vpa")
                    Toast.makeText(this, "Synced to Worker", Toast.LENGTH_SHORT).show()
                } else {
                    val msg = Net.errorMessage(result.body, "HTTP ${result.code}")
                    statusView.text = "Could not sync: $msg"
                    Bus.log("Sync failed: $msg")
                }
                syncButton.isEnabled = true
            }
        }.start()
    }

    private fun mask(mid: String) = if (mid.length > 6) mid.take(3) + "***" + mid.takeLast(3) else "***"

    override fun onDestroy() {
        handler.removeCallbacks(scanner)
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        // Best-effort: scans the page's own visible text for a VPA-shaped string. This is a guess
        // at where Paytm shows it (Settings / QR / Profile pages usually display it in plain text);
        // it cannot reliably find the MID, which is why that field stays a one-time manual entry.
        private const val DETECT_JS = """
(function() {
  try {
    var t = document.body ? document.body.innerText : '';
    var vpa = null;

    // Preferred: Paytm shows it right after a "UPI ID:" label, whatever the handle (@paytm,
    // @pty, @ybl, a bank name, etc.) - this does not need to guess the list of possible handles.
    var labeled = t.match(/UPI\s*ID\s*[:\-]?\s*([A-Za-z0-9._-]{3,64}@[A-Za-z][A-Za-z0-9]{1,20})/i);
    if (labeled) {
      vpa = labeled[1];
    } else {
      // Fallback: scan for anything VPA-shaped, but skip matches that look like an email
      // address (name@domain.tld) by checking what follows the match.
      var re = /[A-Za-z0-9._-]{3,64}@[A-Za-z][A-Za-z0-9]{1,20}/g;
      var m;
      while ((m = re.exec(t)) !== null) {
        var after = t.slice(re.lastIndex, re.lastIndex + 5);
        if (/^\.[a-zA-Z]{2,4}\b/.test(after)) continue;
        vpa = m[0];
        break;
      }
    }

    if (vpa && window.AndroidBridge) {
      var name = (document.title || '').split(/[|-]/)[0].trim();
      var mm = t.match(/(?:Merchant\s*ID|MID)\s*[:\-]?\s*([A-Za-z0-9]{10,40})/i);
      window.AndroidBridge.onMerchantDetected(JSON.stringify({ vpa: vpa, name: name, mid: mm ? mm[1] : '' }));
    }
  } catch (e) {
    if (window.AndroidBridge) window.AndroidBridge.onDetectError(String(e));
  }
})();
"""
    }
}
