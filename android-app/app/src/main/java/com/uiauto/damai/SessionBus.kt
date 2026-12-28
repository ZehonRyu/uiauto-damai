package com.uiauto.damai

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.Volatile

object SessionBus {
    @Volatile
    var phase: String = "idle"

    @Volatile
    var detail: String = ""

    @Volatile
    var trigger: String? = null

    @Volatile
    var refreshCount: Int = 0

    @Volatile
    var submitAttempts: Int = 0

    @Volatile
    var retryAttempts: Int = 0

    @Volatile
    var ntpOffsetMs: Double? = null

    @Volatile
    var countdownLastSeenToSaleMs: Double? = null

    @Volatile
    var alipayEventSeen: Boolean = false

    private val logLines = ArrayDeque<String>()

    @Synchronized
    fun setPhase(phase: String, detail: String) {
        this.phase = phase
        this.detail = detail
        log("阶段：$detail")
    }

    fun log(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(logLines) {
            logLines.addLast("[$stamp] $line")
            while (logLines.size > 80) logLines.removeFirst()
        }
    }

    fun snapshotLogs(): List<String> = synchronized(logLines) { logLines.toList() }

    @Synchronized
    fun reset() {
        phase = "idle"
        detail = ""
        trigger = null
        refreshCount = 0
        submitAttempts = 0
        retryAttempts = 0
        ntpOffsetMs = null
        countdownLastSeenToSaleMs = null
        alipayEventSeen = false
        synchronized(logLines) { logLines.clear() }
    }
}
