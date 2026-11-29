package com.upibridge.app

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** In-memory state shared by the service (writer) and the screen (reader). */
object Bus {
    private val lines = ArrayDeque<String>()

    @Volatile var version = 0
    @Volatile var running = false
    @Volatile var lastOkAt = 0L
    @Volatile var lastError = ""

    fun log(msg: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(lines) {
            lines.addLast("$stamp  $msg")
            while (lines.size > 300) lines.pollFirst()
            version++
        }
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }
}
