package com.uiauto.damai

import org.json.JSONArray
import org.json.JSONObject

object ProfileLoader {

    private val PRICE_GROUPS = listOf(
        "replacement_prices", "expanded_prices", "prices", "moving_prices"
    )

    fun parse(profileName: String, jsonText: String): TicketConfig {
        val root = JSONObject(jsonText)
        val selectionMode = root.optInt("selection_mode", 1)
        val targetPrice = root.optDouble("target_price", 880.0)
        val sessionIndex = root.optInt("session_index", 1)
        val screen = requireArray(root, "screen_size", 2, "screen_size")
        val saleWait = requireObject(root, "sale_wait", "sale_wait")
        val selector = requireObject(saleWait, "selector", "sale_wait.selector")
        val calibrated = requireObject(root, "calibrated_points", "calibrated_points")
        val purchase = requireArray(calibrated, "purchase", 2, "calibrated_points.purchase")

        val timeoutMs = (root.optDouble("timeout", 8.0) * 1000).toLong()
        val queueTimeoutMs = (root.optDouble("queue_timeout", 60.0) * 1000).toLong()
        val saleWaitTimeoutMs = (saleWait.optDouble("timeout", 1800.0) * 1000).toLong()
        val refreshStart = optionalPoint(saleWait, "refresh_start", 720, 500)
        val refreshEnd = optionalPoint(saleWait, "refresh_end", 720, 1800)
        val refreshDurationMs = saleWait.optInt("refresh_duration_ms", 180)
        val refreshSettleMs = (saleWait.optDouble("refresh_settle", 0.25) * 1000).toLong()

        val countdownResourceId =
            selector.optString("resource_id", "cn.damai:id/id_project_count_down_layout")
        val confirmCount = selector.optInt("confirm_count", 2).coerceIn(1, 5)
        val pollIntervalMs =
            (selector.optDouble("poll_interval_s", 0.06).coerceAtLeast(0.01) * 1000).toLong()
        val refreshIntervalMs =
            (selector.optDouble("refresh_interval_s", 10.0).coerceAtLeast(0.1) * 1000).toLong()
        val refreshStopAtMs =
            (selector.optDouble("refresh_stop_at_s", 2.0).coerceAtLeast(0.0) * 1000).toLong()
        val fallbackDelayMs = selector.optLong("t_fallback_ms", 300).coerceAtLeast(0)

        val delays = HashMap<String, Double>()
        calibrated.optJSONObject("delays")?.let { delaysObj ->
            val keys = delaysObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                delays[key] = delaysObj.getDouble(key)
            }
        }

        val priceGroups = HashMap<String, Map<String, IntArray>>()
        for (group in PRICE_GROUPS) {
            val obj = calibrated.optJSONObject(group) ?: continue
            val map = HashMap<String, IntArray>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val priceKey = keys.next()
                val point = obj.optJSONArray(priceKey)
                if (point != null && point.length() == 2) {
                    map[priceKey] = intArrayOf(point.getInt(0), point.getInt(1))
                }
            }
            priceGroups[group] = map
        }

        val submitTexts = root.optJSONArray("submit_texts")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
        } ?: listOf("立即提交", "提交订单", "提交")

        val submitPoint = optionalPoint(calibrated, "submit", 0, 0)?.takeIf { it[0] > 0 }
        val enableWaitlist = root.optBoolean("enable_waitlist", false)
        val restockWatchMs =
            (root.optDouble("restock_watch_seconds", 0.0).coerceAtLeast(0.0) * 1000).toLong()

        return TicketConfig(
            profileName = profileName,
            selectionMode = selectionMode,
            targetPrice = targetPrice,
            sessionIndex = sessionIndex,
            screenWidth = screen.getInt(0),
            screenHeight = screen.getInt(1),
            timeoutMs = timeoutMs,
            queueTimeoutMs = queueTimeoutMs,
            saleWaitTimeoutMs = saleWaitTimeoutMs,
            refreshStartX = refreshStart[0],
            refreshStartY = refreshStart[1],
            refreshEndX = refreshEnd[0],
            refreshEndY = refreshEnd[1],
            refreshDurationMs = refreshDurationMs,
            refreshSettleMs = refreshSettleMs,
            countdownResourceId = countdownResourceId,
            confirmCount = confirmCount,
            pollIntervalMs = pollIntervalMs,
            refreshIntervalMs = refreshIntervalMs,
            refreshStopAtMs = refreshStopAtMs,
            fallbackDelayMs = fallbackDelayMs,
            purchaseX = purchase.getInt(0),
            purchaseY = purchase.getInt(1),
            confirmPoint = optionalPoint(calibrated, "confirm", 0, 0)?.takeIf { it[0] > 0 },
            sessionPoint = optionalPoint(calibrated, "session", 0, 0)?.takeIf { it[0] > 0 },
            delays = delays,
            priceGroups = priceGroups,
            saleTimeEpochMs = 0L,
            submitTexts = submitTexts,
            submitPoint = submitPoint,
            enableWaitlist = enableWaitlist,
            restockWatchMs = restockWatchMs,
            drillMode = true
        )
    }

    private fun requireObject(parent: JSONObject, key: String, label: String): JSONObject =
        parent.optJSONObject(key) ?: throw IllegalArgumentException("profile 缺少 $label")

    private fun requireArray(parent: JSONObject, key: String, length: Int, label: String): JSONArray {
        val value = parent.optJSONArray(key) ?: throw IllegalArgumentException("profile 缺少 $label")
        if (value.length() != length) throw IllegalArgumentException("profile 的 $label 需要 $length 个元素")
        return value
    }

    private fun optionalPoint(parent: JSONObject, key: String, defaultX: Int, defaultY: Int): IntArray {
        val value = parent.optJSONArray(key) ?: return intArrayOf(defaultX, defaultY)
        if (value.length() != 2) throw IllegalArgumentException("profile 的 $key 需要 2 个元素")
        return intArrayOf(value.getInt(0), value.getInt(1))
    }
}
