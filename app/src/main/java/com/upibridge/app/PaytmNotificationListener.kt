package com.upibridge.app

import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

/**
 * Reads "money received" notifications posted by the Paytm apps on THIS phone and reports the amount
 * to your Worker. No request is made to Paytm, so there is nothing for Paytm to block.
 * The Worker only marks an order paid when exactly one pending order has exactly this amount.
 */
class PaytmNotificationListener : NotificationListenerService() {

    private val seen = LinkedHashMap<String, Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!sbn.packageName.contains("paytm", ignoreCase = true)) return
        val ex = sbn.notification.extras
        val text = listOfNotNull(
            ex.getCharSequence("android.title"),
            ex.getCharSequence("android.text"),
            ex.getCharSequence("android.bigText")
        ).joinToString(" | ")
        if (text.isBlank()) return

        if (!RECEIVED.containsMatchIn(text) || OUTGOING.containsMatchIn(text)) return
        val amount = AMOUNT.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return
        val utr = UTR.find(text)?.groupValues?.get(1) ?: ""

        val key = "${sbn.key}|$text"
        val now = System.currentTimeMillis()
        synchronized(seen) {
            if (seen[key]?.let { now - it < 60000 } == true) return
            seen[key] = now
            if (seen.size > 200) seen.remove(seen.keys.first())
        }

        val prefs = getSharedPreferences("bridge", Context.MODE_PRIVATE)
        val base = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
        val secret = (prefs.getString("secret", "") ?: "").trim()
        if (base.isEmpty() || secret.isEmpty()) {
            Bus.log("Payment notification seen (Rs $amount) but Worker URL/secret is not set.")
            return
        }
        Bus.log("Paytm notification: Rs $amount received. Matching to an order...")
        Thread {
            val body = JSONObject().put("amount", amount).put("utr", utr).put("text", text).put("postedAt", sbn.postTime).toString()
            var attempt = 0
            while (attempt < 4) {
                try {
                    val r = Net.postJson(base, "/api/bridge/notify-payment", secret, body)
                    if (r.code in 200..299) {
                        val j = JSONObject(r.body)
                        if (j.optBoolean("matched")) Bus.log("PAID  Rs $amount  -> order confirmed on your Worker")
                        else Bus.log("Rs $amount not matched: ${j.optString("reason")}")
                        return@Thread
                    }
                    Bus.log("Worker refused (${r.code}): ${Net.errorMessage(r.body, "error")}")
                    return@Thread
                } catch (e: Exception) {
                    attempt++
                    Thread.sleep(2000L * attempt)
                }
            }
            Bus.log("Could not reach the Worker to report Rs $amount.")
        }.start()
    }

    companion object {
        val PAYTM_PACKAGES = setOf("net.one97.paytm", "com.paytm.business", "net.one97.paytm.business")
        private val RECEIVED = Regex("received|credited|paid you|sent you|payment of", RegexOption.IGNORE_CASE)
        private val OUTGOING = Regex("you paid|paid to|debited|sent to|failed|refund", RegexOption.IGNORE_CASE)
        private val AMOUNT = Regex("(?:\u20b9|Rs\\.?|INR)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)", RegexOption.IGNORE_CASE)
        private val UTR = Regex("(?:UTR|Ref(?:erence)?(?:\\s*No)?|Txn\\s*ID)\\D{0,4}([0-9]{12})", RegexOption.IGNORE_CASE)
    }
}
