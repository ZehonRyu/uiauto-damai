package com.uiauto.damai

import kotlin.concurrent.Volatile

data class TicketConfig(
    val profileName: String,
    val selectionMode: Int,
    val targetPrice: Double,
    val sessionIndex: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val timeoutMs: Long,
    val queueTimeoutMs: Long,
    val saleWaitTimeoutMs: Long,
    val refreshStartX: Int,
    val refreshStartY: Int,
    val refreshEndX: Int,
    val refreshEndY: Int,
    val refreshDurationMs: Int,
    val refreshSettleMs: Long,
    val countdownResourceId: String,
    val confirmCount: Int,
    val pollIntervalMs: Long,
    val refreshIntervalMs: Long,
    val refreshStopAtMs: Long,
    val fallbackDelayMs: Long,
    val purchaseX: Int,
    val purchaseY: Int,
    /** Calibrated confirm button point; null = click the btn_buy_view node directly. */
    val confirmPoint: IntArray?,
    /** Calibrated session row point (mode 3). */
    val sessionPoint: IntArray?,
    /** Coordinate delays in seconds keyed like the PC profile (price_layout_settle...). */
    val delays: Map<String, Double>,
    /**
     * Calibrated price points. Keys are profile group names
     * (replacement_prices / expanded_prices / prices / moving_prices);
     * inner keys are price strings e.g. "780".
     */
    val priceGroups: Map<String, Map<String, IntArray>>,
    val saleTimeEpochMs: Long,
    /** 9.0.35 DinamicX 提交按钮候选文案，按精确度排序。 */
    val submitTexts: List<String>,
    /** 提交按钮校准坐标兜底（父链点击失败时使用）。 */
    val submitPoint: IntArray?,
    /** 显式授权售罄时自动点官方「付款候补」。 */
    val enableWaitlist: Boolean,
    /** 常规重试超时后继续留在原页面监控回流票的时长，0=不监控。 */
    val restockWatchMs: Long,
    val drillMode: Boolean
) {
    /** Price key matching the PC profile format (f"{price:g}"). */
    val priceKey: String
        get() = if (targetPrice == targetPrice.toLong().toDouble()) {
            targetPrice.toLong().toString()
        } else {
            targetPrice.toString()
        }
}

object TicketConfigHolder {
    @Volatile
    var pending: TicketConfig? = null
}
