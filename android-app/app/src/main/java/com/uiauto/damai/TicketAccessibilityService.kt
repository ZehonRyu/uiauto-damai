package com.uiauto.damai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.util.Log
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * On-device port of scripts/damai_checkout.py mode-1 fast path:
 * wait_for_sale_fast() -> select_mode_1() -> submit_order() -> wait_for_alipay_mode_1().
 *
 * Safety red lines (AGENTS.md):
 * - Never clicks any Alipay button; stops as soon as Alipay takes foreground.
 * - Never navigates back/searches; the user parks on the target detail page.
 * - Drill mode stops on the order page without clicking Immediate Submit.
 * - Calibrated coordinates are bound to the profile's screen_size.
 */
class TicketAccessibilityService : AccessibilityService() {

    companion object {
        const val DAMAI_PACKAGE = "cn.damai"
        const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
        const val PURCHASE_RESOURCE =
            "cn.damai:id/trade_project_detail_purchase_status_bar_container_fl"
        const val CONFIRM_RESOURCE = "cn.damai:id/btn_buy_view"
        const val ORDER_TITLE_RESOURCE = "cn.damai:id/order_activity_title"
        const val RETRY_RESOURCE = "cn.damai:id/damai_theme_dialog_confirm_btn"
        const val SALE_TIME_RESOURCE = "cn.damai:id/id_project_count_sell_time"
        const val SKU_RESOURCE = "cn.damai:id/sku_contanier"
        const val SESSION_ITEM_RESOURCE = "cn.damai:id/ll_perform_item"
        const val PRICE_LAYOUT_RESOURCE = "cn.damai:id/project_detail_perform_price_flowlayout"
        // 9.0.35：下单页防快速点击全屏遮罩；候补区（右=付款候补，左=缺货登记）
        const val FAST_CLICK_BLOCKER_RESOURCE = "cn.damai:id/a_fast_click_blocker"
        const val WAITLIST_CONTAINER_RESOURCE = "cn.damai:id/btn_buy_waiting"
        const val WAITLIST_PAY_RESOURCE = "cn.damai:id/btnbolck_waiting_right"
        const val PURCHASE_RETRY_INTERVAL_MS = 100L

        @Volatile
        var instance: TicketAccessibilityService? = null
            private set

        private const val TAG = "TicketA11y"
    }

    private class SessionException(message: String) : Exception(message)

    private class CancelledException : Exception()

    /** Port of CountdownSignalGate in damai_checkout.py. */
    private class SignalGate(val confirmCount: Int) {
        var armed = true
            private set
        var rearmCount = 0
            private set
        private var falseStreak = 0
        private var missingStartedAt = -1L

        fun disarm() {
            armed = false
            falseStreak = 0
            missingStartedAt = -1L
        }

        fun observe(present: Boolean, nowMs: Long, signalAllowed: Boolean): Boolean {
            if (present) {
                if (!armed) {
                    armed = true
                    rearmCount++
                }
                falseStreak = 0
                missingStartedAt = -1L
                return false
            }
            if (!armed || !signalAllowed) return false
            if (falseStreak == 0) missingStartedAt = nowMs
            falseStreak++
            return falseStreak >= confirmCount
        }
    }

    @Volatile private var cancelRequested = false
    @Volatile private var sessionThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepScreenOnView: View? = null
    private val eventTimes = HashMap<String, Long>()

    /** Cached sale time captured while Damai was foreground, so the main UI's
     *  "read from page" button still works after the user switches back to this app. */
    @Volatile private var cachedSaleTimeMs: Long? = null

    private fun mark(name: String) {
        eventTimes[name] = SystemClock.elapsedRealtime()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected, pid=${android.os.Process.myPid()}")
        SessionBus.log("无障碍服务已连接")
    }

    override fun onDestroy() {
        Log.w(TAG, "accessibility service onDestroy")
        if (instance === this) instance = null
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() == ALIPAY_PACKAGE) {
            SessionBus.alipayEventSeen = true
        }
        // While Damai is in the foreground, opportunistically cache the sale time so
        // the main UI can read it back after the user switches to this app.
        if (event?.packageName?.toString() == DAMAI_PACKAGE) {
            try {
                val live = parseSaleTimeFromNode()
                if (live != null) cachedSaleTimeMs = live
            } catch (_: Exception) {}
        }
    }

    fun isBusy(): Boolean = sessionThread?.isAlive == true

    /** Read-only probe for the main UI: is Damai's concert detail page on screen? */
    fun isDamaiDetailVisible(): Boolean = try {
        val visible = damaiForeground() && firstNode(PURCHASE_RESOURCE, null) != null
        if (visible) {
            // Opportunistically cache the sale time while Damai is on screen, so the
            // "read from page" button works after the user switches back to this app.
            val t = parseSaleTimeFromNode()
            if (t != null) cachedSaleTimeMs = t
        }
        visible
    } catch (_: Exception) {
        false
    }

    /** Read the on-page sale time ("M月D日 HH:MM 开抢") and return its epoch ms.
     *  Tries the live node first; if Damai is no longer the foreground app, falls
     *  back to the value cached while Damai was last visible.
     *  Returns null if neither is available or the text can't be parsed.
     *  Year is inferred: if the parsed date is in the past, next year is used. */
    fun readPageSaleTimeMs(): Long? = parseSaleTimeFromNode() ?: cachedSaleTimeMs

    /** Parse the sale-time text from the live accessibility node (if present). */
    private fun parseSaleTimeFromNode(): Long? {
        val node = firstNode(SALE_TIME_RESOURCE, null) ?: return null
        val text = node.text?.toString()?.trim() ?: return null
        val pattern = Regex("^\\s*(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})\\s*开抢\\s*$")
        val match = pattern.matchEntire(text) ?: return null
        val month = match.groupValues[1].toInt()
        val day = match.groupValues[2].toInt()
        val hour = match.groupValues[3].toInt()
        val minute = match.groupValues[4].toInt()
        if (month !in 1..12 || hour !in 0..23 || minute !in 0..59) return null
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        if (day !in 1..daysInMonth(year, month)) return null
        cal.set(Calendar.MONTH, month - 1)
        cal.set(Calendar.DAY_OF_MONTH, day)
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis < System.currentTimeMillis()) {
            cal.set(Calendar.YEAR, year + 1)
        }
        return cal.timeInMillis
    }

    fun startSession(config: TicketConfig): Boolean {
        if (isBusy()) return false
        cancelRequested = false
        SessionBus.reset()
        Log.i(TAG, "startSession: profile=${config.profileName} drill=${config.drillMode} " +
            "sale=${config.saleTimeEpochMs} pid=${android.os.Process.myPid()}")
        val thread = Thread { runSession(config) }
        thread.name = "damai-ticket-runner"
        sessionThread = thread
        thread.start()
        return true
    }

    fun cancelSession() {
        cancelRequested = true
        SessionBus.log("收到停止请求，正在取消会话…")
    }

    private fun phase(name: String, detail: String) {
        Log.i(TAG, "phase=$name $detail")
        SessionBus.setPhase(name, detail)
        notifyPhase(detail)
    }

    private fun ensureNotCancelled() {
        if (cancelRequested) throw CancelledException()
    }

    private fun runSession(config: TicketConfig) {
        acquireWakeLock(config)
        showKeepScreenOnOverlay()
        eventTimes.clear()
        try {
            preflight(config)
            waitForSaleFast(config)
            when (config.selectionMode) {
                2 -> selectMode2(config)
                3 -> selectMode3(config)
                else -> selectMode1(config)
            }
            enterOrderPage(config)
            if (config.drillMode) {
                phase("drill_stopped", "演练完成：已停在确认购买页，未点立即提交")
                SessionBus.log("safety: immediate_submit_not_clicked; alipay_not_opened")
                return
            }
            submitOrder(config)
            waitForAlipayMode1(config)
        } catch (e: CancelledException) {
            phase("cancelled", "已取消")
        } catch (e: SessionException) {
            Log.w(TAG, "session failed: ${e.message}")
            SessionBus.log("失败：${e.message}")
            phase("error", e.message ?: "未知错误")
        } catch (e: Exception) {
            Log.e(TAG, "session exception", e)
            SessionBus.log("异常：$e")
            phase("error", e.toString())
        } finally {
            releaseWakeLock()
            removeKeepScreenOnOverlay()
            cancelNotification()
        }
    }

    private fun preflight(config: TicketConfig) {
        phase("preflight", "预检中")
        if (config.selectionMode !in 1..3) {
            throw SessionException("票档模式只能是 1、2 或 3")
        }
        if (config.selectionMode == 2) {
            val hasReplacement = listOf("replacement_prices", "expanded_prices", "prices").any {
                config.priceGroups[it]?.containsKey(config.priceKey) == true
            }
            if (!hasReplacement) {
                throw SessionException(
                    "模式 2 需要 profile 内含 ${config.priceKey} 元替代票价校准坐标" +
                        "（replacement_prices/expanded_prices/prices）"
                )
            }
        }
        if (config.selectionMode == 3) {
            if (config.sessionPoint == null) {
                throw SessionException("模式 3 需要 profile 内含场次校准坐标 calibrated_points.session")
            }
            if (config.priceGroups["moving_prices"]?.containsKey(config.priceKey) != true) {
                throw SessionException("模式 3 需要 profile 内含 ${config.priceKey} 元票价校准坐标 moving_prices")
            }
        }
        val size = realScreenSize()
        if (size.first != config.screenWidth || size.second != config.screenHeight) {
            throw SessionException(
                "手机分辨率为 ${size.first}×${size.second}，但坐标按 ${config.screenWidth}×${config.screenHeight} 校准"
            )
        }
        SessionBus.log("分辨率校验通过：${size.first}×${size.second}")

        phase("wait_detail", "请切到大麦目标演唱会详情页（最长等待 30 秒）")
        if (waitNodeInfo(PURCHASE_RESOURCE, null, 30_000) == null) {
            val visible = visiblePackages()
            throw SessionException(
                "未检测到大麦详情页，请先停在目标演唱会详情页后再启动" +
                    if (visible.isNotEmpty()) "（当前屏幕包名：$visible）" else ""
            )
        }
        SessionBus.log("已检测到演唱会详情页")

        val pageTimeNode = waitNodeInfo(SALE_TIME_RESOURCE, null, min(1000L, config.timeoutMs))
            ?: throw SessionException("未检测到页面开售时间，请确认停在预约倒计时详情页")
        validatePageSaleTime(pageTimeNode.text?.toString()?.trim().orEmpty(), config)

        val offset = queryNtpOffsetMs()
        SessionBus.ntpOffsetMs = offset
        when {
            offset == null -> SessionBus.log("提示：无法访问 NTP 服务器，跳过时钟校验。")
            abs(offset) <= 100 -> SessionBus.log("手机时钟校验通过（偏差 ${round1(offset)} ms）")
            abs(offset) <= 300 ->
                SessionBus.log("警告：手机时钟偏差 ${round1(offset)} ms，建议开启自动时间同步。")
            else ->
                SessionBus.log("严重警告：手机时钟偏差 ${round1(offset)} ms！定时触发会明显偏移。")
        }
    }

    /** Port of wait_for_sale_fast(): baseline -> gate/timer -> purchase tap -> ready loop. */
    private fun waitForSaleFast(config: TicketConfig) {
        var baselineHits = 0
        var established = false
        val baselineDeadline = SystemClock.elapsedRealtime() + min(3000L, config.timeoutMs)
        while (SystemClock.elapsedRealtime() < baselineDeadline) {
            ensureNotCancelled()
            if (firstNode(config.countdownResourceId, null) != null) {
                SessionBus.countdownLastSeenToSaleMs = secondsToSaleMs(config)
                baselineHits++
                if (baselineHits >= 3) {
                    established = true
                    break
                }
            } else {
                baselineHits = 0
            }
            Thread.sleep(config.pollIntervalMs)
        }
        if (!established) throw SessionException("未检测到倒计时区域（可能已开售或不在倒计时页）")
        SessionBus.log("倒计时基线确认（3 次连续命中）")

        val fallbackAt = SystemClock.elapsedRealtime() +
            max(0L, secondsToSaleMs(config).toLong() + config.fallbackDelayMs)
        val gate = SignalGate(config.confirmCount)
        val saleTimeText =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(config.saleTimeEpochMs))
        phase(
            "waiting",
            "等待开售（兜底定时 $saleTimeText +${config.fallbackDelayMs}ms）"
        )

        var trigger: String? = null
        var lastRefresh = SystemClock.elapsedRealtime()
        var refreshCooldownUntil = 0L
        var lastForegroundWarn = 0L
        val waitDeadline = SystemClock.elapsedRealtime() + config.saleWaitTimeoutMs

        while (true) {
            ensureNotCancelled()
            val now = SystemClock.elapsedRealtime()
            if (now >= waitDeadline) {
                throw SessionException("等待开售超时：已刷新 ${SessionBus.refreshCount} 次")
            }
            val secToSale = secondsToSaleMs(config) / 1000.0
            // The timer is intentionally authoritative.
            if (now >= fallbackAt) {
                trigger = "timer"
                break
            }

            val signalAllowed = secToSale <= 0.0
            val shouldProbe = now >= refreshCooldownUntil && (!gate.armed || signalAllowed)
            if (shouldProbe) {
                val present = firstNode(config.countdownResourceId, null) != null
                // A probe may straddle the timer deadline; the timer still wins.
                if (SystemClock.elapsedRealtime() >= fallbackAt) {
                    trigger = "timer"
                    break
                }
                if (present) SessionBus.countdownLastSeenToSaleMs = secondsToSaleMs(config)
                if (gate.observe(present, SystemClock.elapsedRealtime(), signalAllowed)) {
                    trigger = "signal"
                    break
                }
            }

            val shouldRefresh =
                (now - lastRefresh >= config.refreshIntervalMs) &&
                    (secToSale > config.refreshStopAtMs / 1000.0)
            if (shouldRefresh && now >= refreshCooldownUntil) {
                swipe(
                    config.refreshStartX, config.refreshStartY,
                    config.refreshEndX, config.refreshEndY,
                    config.refreshDurationMs
                )
                SessionBus.refreshCount++
                gate.disarm()
                refreshCooldownUntil = SystemClock.elapsedRealtime() + config.refreshSettleMs
                lastRefresh = SystemClock.elapsedRealtime()
            }

            // Foolproof: warn (throttled) if the user wandered away from Damai.
            if (now - lastForegroundWarn >= 15_000) {
                lastForegroundWarn = now
                if (!damaiForeground()) {
                    SessionBus.log("警告：当前未停留在大麦 App，请尽快切回大麦目标演唱会详情页")
                    notifyPhase("⚠ 未在大麦页面，请切回大麦详情页")
                }
            }

            Thread.sleep(config.pollIntervalMs)
        }

        SessionBus.trigger = trigger
        phase("triggered", "开售触发（$trigger），点击购票入口")
        tapPoint(config.purchaseX, config.purchaseY)
        mark("detail_clicked")

        var readyDeadline = SystemClock.elapsedRealtime() + config.timeoutMs
        var queueSeen = false
        var nextPurchaseRetry = SystemClock.elapsedRealtime() + PURCHASE_RETRY_INTERVAL_MS
        while (true) {
            ensureNotCancelled()
            val now = SystemClock.elapsedRealtime()
            if (now >= readyDeadline) {
                throw SessionException("开售触发后票档页未就绪（trigger=$trigger）")
            }
            if (readyNodeExists(config)) return
            // Hot events: a queue page may appear after the purchase tap.
            // Wait patiently and NEVER tap on it — touching the queue page can
            // drop you from the queue; allow up to queueTimeoutMs once queued.
            if (noteQueuePage()) {
                if (!queueSeen) {
                    queueSeen = true
                    SessionBus.log("已进入排队队列，队列等待上限 ${config.queueTimeoutMs / 1000}s")
                    readyDeadline = max(readyDeadline, now + config.queueTimeoutMs)
                }
                Thread.sleep(20)
                continue
            }
            if (now >= nextPurchaseRetry && firstNode(PURCHASE_RESOURCE, null) != null) {
                tapPoint(config.purchaseX, config.purchaseY)
                mark("detail_clicked")
                nextPurchaseRetry = now + PURCHASE_RETRY_INTERVAL_MS
            }
            Thread.sleep(3)
        }
    }

    /** Mode-aware ticket-panel readiness signal, same as sale_ready_selector() on PC. */
    private fun readyNodeExists(config: TicketConfig): Boolean = when (config.selectionMode) {
        2 -> firstNode(PRICE_LAYOUT_RESOURCE, null) != null
        3 -> firstNode(SKU_RESOURCE, null) != null ||
            firstNode(ORDER_TITLE_RESOURCE, null) != null
        else -> firstNode(CONFIRM_RESOURCE, true) != null
    }

    private fun sleepUntil(elapsedTarget: Long) {
        val remaining = elapsedTarget - SystemClock.elapsedRealtime()
        if (remaining > 0) Thread.sleep(remaining)
    }

    private fun delayMs(config: TicketConfig, key: String, defaultSeconds: Double): Long =
        ((config.delays[key] ?: defaultSeconds) * 1000).toLong().coerceAtLeast(0)

    private fun pricePoint(config: TicketConfig, group: String): IntArray? =
        config.priceGroups[group]?.get(config.priceKey)

    /** Tap the ticket-panel confirm button: prefer the live node, fall back to calibration. */
    private fun tapConfirm(config: TicketConfig) {
        val node = firstNode(CONFIRM_RESOURCE, true)
        when {
            node != null -> tapNodeCenter(node)
            config.confirmPoint != null -> tapPoint(config.confirmPoint[0], config.confirmPoint[1])
            else -> throw SessionException("未找到可点击的票档确认按钮")
        }
    }

    /** Port of select_mode_2(): reservation exists but saved price sold out. */
    private fun selectMode2(config: TicketConfig) {
        phase("ticket_panel", "票档页就绪（模式2：改选替代票价）")
        val detailClickedAt = eventTimes["detail_clicked"] ?: SystemClock.elapsedRealtime()
        sleepUntil(detailClickedAt + delayMs(config, "price_layout_settle", 0.0))
        val point = listOf("replacement_prices", "expanded_prices", "prices")
            .firstNotNullOfOrNull { pricePoint(config, it) }
            ?: throw SessionException("模式 2 缺少 ${config.priceKey} 元替代票价坐标")
        tapPoint(point[0], point[1])
        SessionBus.log("已点击替代票价 ${config.priceKey} 元")
        Thread.sleep(delayMs(config, "replacement_price_to_confirm", 0.1))
        tapConfirm(config)
        SessionBus.log("已点击票档确认按钮")
    }

    /** Port of select_mode_3(): no reservation; pick session then moving price. */
    private fun selectMode3(config: TicketConfig) {
        phase("ticket_panel", "票档页就绪（模式3：选场次+票价）")
        val index = config.sessionIndex
        val waitDeadline = SystemClock.elapsedRealtime() + 2000
        var nodes: List<AccessibilityNodeInfo> = emptyList()
        while (SystemClock.elapsedRealtime() < waitDeadline) {
            ensureNotCancelled()
            nodes = findNodes(SESSION_ITEM_RESOURCE)
            if (nodes.size > index) break
            Thread.sleep(5)
        }
        if (nodes.size <= index) {
            throw SessionException("页面只有 ${nodes.size} 个场次，无法选择第 ${index + 1} 场")
        }
        Thread.sleep(delayMs(config, "session_control_settle", 0.02))
        val sessionPoint = config.sessionPoint
            ?: throw SessionException("模式 3 缺少场次坐标 calibrated_points.session")
        tapPoint(sessionPoint[0], sessionPoint[1])
        val sessionDone = SystemClock.elapsedRealtime()
        SessionBus.log("已点击第 ${index + 1} 场")
        sleepUntil(sessionDone + delayMs(config, "session_to_moving_price", 0.15))
        val movingPoint = pricePoint(config, "moving_prices")
            ?: throw SessionException("模式 3 缺少 ${config.priceKey} 元票价坐标 moving_prices")
        tapPoint(movingPoint[0], movingPoint[1])
        Thread.sleep(delayMs(config, "price_to_confirm", 0.1))
        tapConfirm(config)
        SessionBus.log("已点击 ${config.priceKey} 元票价与确认按钮")
    }

    /** Port of select_mode_1(): tap the clickable confirm button. */
    private fun selectMode1(config: TicketConfig) {
        phase("ticket_panel", "票档页就绪，点击确认")
        val confirm = waitNodeInfo(CONFIRM_RESOURCE, true, config.timeoutMs)
            ?: throw SessionException("等待可点击的票档确认按钮超时")
        tapNodeCenter(confirm)
        SessionBus.log("已点击票档确认按钮")
    }

    private fun enterOrderPage(config: TicketConfig) {
        phase("order_page", "等待确认购买页")
        var deadline = SystemClock.elapsedRealtime() + config.timeoutMs
        var queueSeen = false
        while (true) {
            ensureNotCancelled()
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) throw SessionException("等待确认购买页超时")
            if (firstNode(ORDER_TITLE_RESOURCE, null) != null) {
                SessionBus.log("已进入确认购买页")
                return
            }
            // A queue page can sit between the ticket panel and the order page.
            if (noteQueuePage()) {
                if (!queueSeen) {
                    queueSeen = true
                    deadline = max(deadline, now + config.queueTimeoutMs)
                }
                Thread.sleep(20)
                continue
            }
            Thread.sleep(5)
        }
    }

    private fun submitOrder(config: TicketConfig) {
        val submit = waitNodeInfoText("立即提交", true, config.timeoutMs)
            ?: throw SessionException("等待可点击的立即提交按钮超时")
        phase("submitting", "点击立即提交")
        tapNodeCenter(submit)
        SessionBus.submitAttempts++
        SessionBus.log("已点击立即提交（第 ${SessionBus.submitAttempts} 次）")
    }

    /** Port of wait_for_alipay_mode_1(): Continue -> Immediate Submit until Alipay foreground. */
    private fun waitForAlipayMode1(config: TicketConfig) {
        phase("alipay_loop", "等待支付宝收银台（重试循环）")
        val deadline = SystemClock.elapsedRealtime() + config.queueTimeoutMs
        var state = "await_result"
        while (true) {
            ensureNotCancelled()
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw SessionException(
                    "模式 1 重试后未在限定时间内到达支付宝收银台：" +
                        "提交 ${SessionBus.submitAttempts} 次，继续尝试 ${SessionBus.retryAttempts} 次"
                )
            }
            if (alipayForeground()) {
                phase("done", "已到达支付宝收银台，流程结束（绝不点击付款）")
                SessionBus.log("safety: alipay_pay_button_not_clicked")
                return
            }

            // Queue page after submit: wait, never tap anything here.
            if (noteQueuePage()) {
                Thread.sleep(20)
                continue
            }

            val retry = firstNode(RETRY_RESOURCE, true)
            if (retry != null) {
                if (state == "await_result") {
                    tapNodeCenter(retry)
                    SessionBus.retryAttempts++
                    state = "wait_retry_close"
                    SessionBus.log("点击『继续』重试（第 ${SessionBus.retryAttempts} 次）")
                }
                Thread.sleep(3)
                continue
            }

            if (state == "wait_retry_close") state = "ready_to_submit"

            if (state == "ready_to_submit") {
                val submit = firstNodeText("立即提交", true)
                if (submit != null) {
                    tapNodeCenter(submit)
                    SessionBus.submitAttempts++
                    state = "await_result"
                    SessionBus.log("点击立即提交（第 ${SessionBus.submitAttempts} 次）")
                    continue
                }
            }

            val pending = firstNodeText("去支付", null)
            if (pending != null) tapNodeCenter(pending)
            Thread.sleep(3)
        }
    }

    // --- node probing helpers ---

    /**
     * Roots of every on-screen window. rootInActiveWindow only covers the
     * active window; Damai mounts parts of the page (and popups) in separate
     * windows, so probes must search across all windows, like u2 does.
     */
    private fun allRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            for (window in windows) {
                val root = window.root ?: continue
                if (root.packageName != null) roots.add(root)
            }
        } catch (e: Exception) {
            // windows API may throw during window transitions; fall through
        }
        rootInActiveWindow?.let { roots.add(it) }
        return roots
    }

    private fun findNodes(resourceId: String): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        for (root in allRoots()) {
            val nodes = root.findAccessibilityNodeInfosByViewId(resourceId) ?: continue
            result.addAll(nodes)
        }
        return result
    }

    private fun firstNode(resourceId: String, clickable: Boolean?): AccessibilityNodeInfo? {
        for (root in allRoots()) {
            val nodes = root.findAccessibilityNodeInfosByViewId(resourceId) ?: continue
            for (node in nodes) {
                if (clickable == null || node.isClickable == clickable) return node
            }
        }
        return null
    }

    private fun firstNodeText(text: String, clickable: Boolean?): AccessibilityNodeInfo? {
        for (root in allRoots()) {
            val nodes = root.findAccessibilityNodeInfosByText(text) ?: continue
            for (node in nodes) {
                if (node.text?.toString() != text) continue
                if (clickable == null || node.isClickable == clickable) return node
            }
        }
        return null
    }

    private fun visiblePackages(): String = try {
        windows.mapNotNull { it.root?.packageName?.toString() }.distinct().joinToString(",")
    } catch (e: Exception) {
        ""
    }

    private fun waitNodeInfo(resourceId: String, clickable: Boolean?, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            ensureNotCancelled()
            val node = firstNode(resourceId, clickable)
            if (node != null) return node
            if (SystemClock.elapsedRealtime() >= deadline) return null
            Thread.sleep(5)
        }
    }

    private fun waitNodeInfoText(text: String, clickable: Boolean?, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            ensureNotCancelled()
            val node = firstNodeText(text, clickable)
            if (node != null) return node
            if (SystemClock.elapsedRealtime() >= deadline) return null
            Thread.sleep(3)
        }
    }

    private fun alipayForeground(): Boolean {
        if (rootInActiveWindow?.packageName?.toString() == ALIPAY_PACKAGE) return true
        return try {
            windows.any { it.root?.packageName?.toString() == ALIPAY_PACKAGE }
        } catch (e: Exception) {
            false
        }
    }

    // --- hot-event queue ("排队中/拥挤") page handling ---
    // On these pages we must ONLY wait: tapping anything can drop you from the queue.

    // 只用排队页专属文案："火爆"这种泛词会出现在详情页推荐条里造成误判，
    // 故只保留"太火爆"这类排队页整句。
    private val queueKeys = arrayOf(
        "排队中", "正在排队", "前方拥挤", "拥堵", "太火爆",
        "系统繁忙", "稍后再试", "人太多"
    )

    private fun anyTextContains(vararg keys: String): Boolean {
        for (root in allRoots()) {
            // 只认大麦窗口，避免别的 App（或我们自己的浮层）含同词时误判。
            val pkg = try {
                root.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (pkg != DAMAI_PACKAGE) continue
            for (key in keys) {
                val nodes = try {
                    root.findAccessibilityNodeInfosByText(key)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (nodes.any { node ->
                        val t = (node.text?.toString()
                            ?: node.contentDescription?.toString()).orEmpty()
                        t.contains(key)
                    }
                ) return true
            }
        }
        return false
    }

    private fun queuePageVisible(): Boolean = anyTextContains(*queueKeys)

    private fun damaiForeground(): Boolean = try {
        rootInActiveWindow?.packageName?.toString() == DAMAI_PACKAGE ||
            windows.any { it.root?.packageName?.toString() == DAMAI_PACKAGE }
    } catch (_: Exception) {
        false
    }

    private var queueAnnouncedAt = 0L
    private var queueLastProbeAt = 0L
    private var queueLastResult = false

    /** Returns true when a Damai queue/busy page is on screen. The text search is
     *  throttled (400ms) because the ready loops run at 3-5ms intervals. */
    private fun noteQueuePage(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - queueLastProbeAt >= 400) {
            queueLastProbeAt = now
            queueLastResult = queuePageVisible()
        }
        if (!queueLastResult) return false
        if (now - queueAnnouncedAt > 10_000) {
            queueAnnouncedAt = now
            SessionBus.log(
                "检测到排队/拥挤页：保持等待，请勿手动操作、退出或锁屏" +
                    "（排队时点屏幕可能丢失队列位置）"
            )
            phase("queuing", "排队中，保持等待（请勿操作手机）")
        }
        return true
    }

    private fun secondsToSaleMs(config: TicketConfig): Double =
        (config.saleTimeEpochMs - System.currentTimeMillis()).toDouble()

    // --- page sale time validation (port of validate_page_sale_time) ---

    private fun validatePageSaleTime(text: String, config: TicketConfig) {
        val pattern = Regex("^\\s*(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})\\s*开抢\\s*$")
        val match = pattern.matchEntire(text)
            ?: throw SessionException("无法识别页面开售时间：$text")
        val month = match.groupValues[1].toInt()
        val day = match.groupValues[2].toInt()
        val hour = match.groupValues[3].toInt()
        val minute = match.groupValues[4].toInt()
        if (month !in 1..12 || hour !in 0..23 || minute !in 0..59 || day !in 1..daysInMonth(2000, month)) {
            throw SessionException("页面开售时间无效：$text")
        }
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = config.saleTimeEpochMs
        val expected = listOf(
            calendar.get(Calendar.MONTH) + 1,
            calendar.get(Calendar.DAY_OF_MONTH),
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.MINUTE)
        )
        val actual = listOf(month, day, hour, minute)
        if (actual != expected) {
            fun pad(v: Int) = v.toString().padStart(2, '0')
            throw SessionException(
                "页面开售时间为 ${pad(actual[0])}-${pad(actual[1])} ${pad(actual[2])}:${pad(actual[3])}，" +
                    "与设置的开售时间 ${pad(expected[0])}-${pad(expected[1])} ${pad(expected[2])}:${pad(expected[3])} 不一致"
            )
        }
        SessionBus.log("页面开售时间校验通过：$text")
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        else -> if (year % 4 == 0) 29 else 28
    }

    // --- gestures (on-device equivalent of the persistent adb shell taps) ---

    private fun tapPoint(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchStroke(path, 10L)
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return tapPoint((rect.left + rect.right) / 2, (rect.top + rect.bottom) / 2)
    }

    private fun swipe(sx: Int, sy: Int, ex: Int, ey: Int, durationMs: Int): Boolean {
        val path = Path().apply {
            moveTo(sx.toFloat(), sy.toFloat())
            lineTo(ex.toFloat(), ey.toFloat())
        }
        return dispatchStroke(path, durationMs.toLong())
    }

    private fun dispatchStroke(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!accepted) return false
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return completed
    }

    // --- device/env helpers ---

    private fun realScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        val point = android.graphics.Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        return Pair(point.x, point.y)
    }

    /** Port of query_ntp_offset_ms(); returns (server_time - local_time) in ms or null. */
    private fun queryNtpOffsetMs(server: String = "ntp.aliyun.com", timeoutMs: Int = 2000): Double? {
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val address = InetAddress.getByName(server)
                val request = ByteArray(48)
                request[0] = 0x1b
                socket.send(DatagramPacket(request, request.size, address, 123))
                val buffer = ByteArray(48)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val seconds = readUInt32(buffer, 40) - 2208988800L
                val fraction = readUInt32(buffer, 44) / 4294967296.0
                val serverTimeMs = seconds * 1000.0 + fraction * 1000.0
                val offsetMs = serverTimeMs - System.currentTimeMillis()
                (offsetMs * 10).toLong() / 10.0
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun readUInt32(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)

    private fun round1(value: Double): String =
        ((value * 10).toLong() / 10.0).toString()

    private fun acquireWakeLock(config: TicketConfig) {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "uiauto.damai:ticket").apply {
                setReferenceCounted(false)
                acquire(config.saleWaitTimeoutMs + config.queueTimeoutMs + 120_000L)
            }
        } catch (e: Exception) {
            SessionBus.log("唤醒锁获取失败：${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
        }
        wakeLock = null
    }

    /**
     * A 1px transparent overlay with FLAG_KEEP_SCREEN_ON. While Damai is in the
     * foreground our own activity's keep-screen-on flag no longer applies; this
     * window keeps the display awake for the whole waiting window.
     */
    private fun showKeepScreenOnOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            SessionBus.log("提示：未授予悬浮窗权限，等待期间请手动保持屏幕常亮")
            return
        }
        try {
            runOnMain {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val view = View(this)
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                }
                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                params.gravity = Gravity.TOP or Gravity.START
                params.x = 0
                params.y = 0
                wm.addView(view, params)
                keepScreenOnView = view
            }
            SessionBus.log("屏幕常亮悬浮层已开启")
        } catch (e: Exception) {
            SessionBus.log("悬浮层开启失败：${e.message}")
        }
    }

    private fun removeKeepScreenOnOverlay() {
        val view = keepScreenOnView ?: return
        try {
            runOnMain {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                wm.removeView(view)
            }
        } catch (e: Exception) {
        }
        keepScreenOnView = null
    }

    /** WindowManager/View calls must run on the main thread (session runs on a worker). */
    private fun runOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        Handler(android.os.Looper.getMainLooper()).post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await()
    }

    // --- on-phone profile calibration overlay ---

    class CalibResult(
        val purchase: IntArray,
        val session: IntArray?,
        val price: IntArray?
    )

    private var calibCallback: ((CalibResult?) -> Unit)? = null
    private var calibMode = 1
    private var calibPriceKey = "780"
    private var calibSteps: List<String> = emptyList()
    private var calibStepIndex = 0
    private val calibPoints = HashMap<String, IntArray>()
    private var calibPending: IntArray? = null

    private var calibCaptureView: FrameLayout? = null
    private var calibPassButton: Button? = null
    private var calibDoneButton: Button? = null
    private var calibHint: TextView? = null
    private var calibConfirmBtn: Button? = null
    private var calibMarker: View? = null
    private var calibMarkerX = 0
    private var calibMarkerY = 0
    private var calibPurchaseConfirmed = false
    private var calibHintNormalText: String = ""

    // Auto calibration (primary path): the service locates nodes itself via
    // accessibility, so the user only performs natural taps (e.g. opening the
    // SKU panel) and never blind-taps coordinates. The manual capture overlay
    // is kept purely as a fallback.
    private var calibStatusView: LinearLayout? = null
    private var calibStatusText: TextView? = null
    private var calibStatusBtnRow: LinearLayout? = null
    private var calibThread: Thread? = null
    private var calibSessionIndex = 0
    @Volatile
    private var calibAutoCancelled = false
    private val autoStepTimeoutMs = 15_000L

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Start the calibration flow. Returns false if preconditions are not met. */
    fun startCalibration(mode: Int, priceKey: String, callback: (CalibResult?) -> Unit): Boolean {
        if (isBusy() || calibCaptureView != null || calibPassButton != null || calibDoneButton != null ||
            calibStatusView != null || calibThread?.isAlive == true
        ) return false
        if (!Settings.canDrawOverlays(this)) {
            SessionBus.log("校准启动失败：缺少悬浮窗权限")
            return false
        }
        calibMode = mode
        calibPriceKey = priceKey
        calibCallback = callback
        calibPoints.clear()
        calibPending = null
        calibPurchaseConfirmed = false
        calibSteps = when (mode) {
            2 -> listOf("purchase", "price")
            3 -> listOf("purchase", "session", "price")
            else -> listOf("purchase")
        }
        calibStepIndex = 0
        runOnMain {
            try {
                showCalibCapture(calibHintFor("purchase"))
            } catch (e: Exception) {
                SessionBus.log("校准浮层启动失败：${e.message}")
                android.widget.Toast.makeText(
                    this, "校准浮层启动失败：${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                finishCalibration(null)
            }
        }
        return true
    }

    private fun calibHintFor(step: String): String = when (step) {
        "purchase" ->
            "第 1 步：请在大麦【目标演唱会详情页】，点按屏幕底部「购票/预约」按钮所在的位置。\n" +
                "（只是记录坐标，不会真的点进去）"
        "session" ->
            "第 2 步：点按你要选择的【场次】那一行的位置。"
        "price" ->
            if (calibMode == 3) "第 3 步：点按你要抢的【¥$calibPriceKey 票价】所在的位置。"
            else "第 2 步：点按你要抢的【¥$calibPriceKey 票价】所在的位置。"
        else -> ""
    }

    private fun calibOverlayParams(touchable: Boolean): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            if (!touchable) this.flags = this.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
    }

    private fun calibBarBg(): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor("#E620242A"))
        cornerRadius = dp(12).toFloat()
    }

    private fun calibButton(label: String, bgColor: Int, textColor: Int): Button =
        Button(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 14f
            setBackgroundColor(bgColor)
            val pad = dp(12)
            setPadding(pad, dp(6), pad, dp(6))
            isAllCaps = false
        }

    /** Full-screen touch-capturing overlay; taps are recorded, Damai never receives them. */
    private fun showCalibCapture(hint: String) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        calibPending = null
        val root = FrameLayout(this)

        // dim layer (non-touchable children area still belongs to root)
        root.setBackgroundColor(Color.parseColor("#33000000"))

        val hintBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = calibBarBg()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val hintView = TextView(this).apply {
            text = hint
            setTextColor(Color.WHITE)
            textSize = 15f
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        hintBar.addView(hintView)
        root.addView(
            hintBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.TOP }
        )

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = calibBarBg()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            gravity = Gravity.CENTER
        }
        val cancelBtn = calibButton("取消校准", Color.TRANSPARENT, Color.parseColor("#FFB0B0B0"))
        val retryBtn = calibButton("重选", Color.TRANSPARENT, Color.parseColor("#FFFFC53D"))
        val confirmBtn = calibButton("确认位置", Color.parseColor("#FF6A33"), Color.WHITE).apply {
            isEnabled = false
            alpha = 0.4f
        }
        bottomBar.addView(cancelBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottomBar.addView(retryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bottomBar.addView(confirmBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f))
        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM }
        )

        root.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) {
                calibPending = intArrayOf(ev.rawX.toInt(), ev.rawY.toInt())
                calibMarkerX = ev.rawX.toInt()
                calibMarkerY = ev.rawY.toInt()
                calibPurchaseConfirmed = false
                hintView.text = calibHintNormalText
                hintView.setTextColor(Color.WHITE)
                placeCalibMarker(root)
                confirmBtn.isEnabled = true
                confirmBtn.alpha = 1f
            }
            true
        }
        cancelBtn.setOnClickListener { finishCalibration(null) }
        retryBtn.setOnClickListener {
            calibPending = null
            calibPurchaseConfirmed = false
            hintView.text = calibHintNormalText
            hintView.setTextColor(Color.WHITE)
            calibMarker?.let { m -> root.removeView(m) }
            calibMarker = null
            confirmBtn.isEnabled = false
            confirmBtn.alpha = 0.4f
        }
        confirmBtn.setOnClickListener { confirmCalibPoint() }

        calibCaptureView = root
        calibHint = hintView
        calibConfirmBtn = confirmBtn
        calibHintNormalText = hint
        wm.addView(root, calibOverlayParams(touchable = true))
    }

    private fun placeCalibMarker(root: FrameLayout) {
        calibMarker?.let { root.removeView(it) }
        val size = dp(36)
        val marker = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#66FF6A33"))
                setStroke(dp(3), Color.parseColor("#FFFF3D0A"))
            }
        }
        root.addView(marker, FrameLayout.LayoutParams(size, size).apply {
            leftMargin = (calibMarkerX - size / 2).coerceAtLeast(0)
            topMargin = (calibMarkerY - size / 2).coerceAtLeast(0)
        })
        calibMarker = marker
    }

    /** Small floating button; touches pass through everywhere else so the user can open panels. */
    private fun showCalibPassthrough() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        removeCalibViews(wm)
        val btn = calibButton("去大麦点「购票」打开票档面板，再点我继续 ▶", Color.parseColor("#FF6A33"), Color.WHITE)
        btn.setOnClickListener {
            calibStepIndex++
            runOnMain {
                val wm2 = getSystemService(WINDOW_SERVICE) as WindowManager
                try {
                    wm2.removeView(btn)
                } catch (_: Exception) {
                }
                calibPassButton = null
                showCalibCapture(calibHintFor(calibSteps[calibStepIndex]))
            }
        }
        calibPassButton = btn
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(120)
        }
        wm.addView(btn, params)
    }

    private fun confirmCalibPoint() {
        val point = calibPending ?: return
        val step = calibSteps[calibStepIndex]
        // Foolproof: the purchase entry is always the bottom bar on the detail page.
        // A point outside that region is almost certainly a mis-tap; ask once before accepting.
        if (step == "purchase" && !calibPurchaseConfirmed) {
            val (sw, sh) = realScreenSize()
            val plausible = point[0] in (sw * 0.08).toInt()..(sw * 0.95).toInt() &&
                point[1] in (sh * 0.55).toInt()..(sh * 0.98).toInt()
            if (!plausible) {
                calibPurchaseConfirmed = true
                calibHint?.text =
                    "⚠ 你点的位置不像屏幕底部的「购票/预约」按钮（它通常在页面最下方）。\n" +
                        "请点「重选」重新点按；如果这个位置确实正确，请再点一次「确认位置」。"
                calibHint?.setTextColor(Color.parseColor("#FFFF7A7A"))
                SessionBus.log("校准：购票点不在屏幕底部区域，提示二次确认")
                return
            }
        }
        calibPoints[step] = point
        SessionBus.log("校准点[$step]=(${point[0]},${point[1]})")
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (calibStepIndex >= calibSteps.lastIndex) {
            // all steps captured
            val result = CalibResult(
                purchase = calibPoints["purchase"] ?: return,
                session = calibPoints["session"],
                price = calibPoints["price"]
            )
            finishCalibration(result)
            return
        }
        // Next step needs the Damai ticket panel open (only true after purchase for mode 2/3).
        val next = calibSteps[calibStepIndex + 1]
        if (step == "purchase" && (next == "session" || next == "price")) {
            runOnMain {
                removeCalibViews(wm)
                showCalibPassthrough()
            }
        } else {
            calibStepIndex++
            calibPending = null
            calibMarker = null
            runOnMain {
                removeCalibViews(wm)
                showCalibCapture(calibHintFor(calibSteps[calibStepIndex]))
            }
        }
    }

    private fun removeCalibViews(wm: WindowManager) {
        removeCalibStatusViewOnly()
        calibCaptureView?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        calibCaptureView = null
        calibMarker = null
        calibHint = null
        calibConfirmBtn = null
        calibPassButton?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        calibPassButton = null
        calibDoneButton?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        calibDoneButton = null
    }

    private fun removeCalibStatusViewOnly() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        calibStatusView?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        calibStatusView = null
        calibStatusText = null
        calibStatusBtnRow = null
    }

    // --- fully automatic calibration (primary path) ---

    /**
     * Auto calibration: the service locates every point by reading node bounds,
     * so the user never blind-taps coordinates. The user's only actions are
     * natural ones: park on the detail page and (mode 2/3) open the ticket
     * panel like a normal purchase. Never auto-clicks anything — reads only.
     */
    fun startAutoCalibration(
        mode: Int,
        priceKey: String,
        sessionIndex: Int,
        callback: (CalibResult?) -> Unit
    ): Boolean {
        if (isBusy() || calibCaptureView != null || calibPassButton != null ||
            calibDoneButton != null || calibStatusView != null || calibThread?.isAlive == true
        ) return false
        if (!Settings.canDrawOverlays(this)) {
            SessionBus.log("自动校准启动失败：缺少悬浮窗权限")
            return false
        }
        calibMode = mode
        calibPriceKey = priceKey
        calibSessionIndex = (sessionIndex - 1).coerceAtLeast(0)
        calibCallback = callback
        calibPoints.clear()
        calibAutoCancelled = false
        runOnMain {
            showCalibStatus("⏳ 正在自动定位购票按钮…\n请切到大麦【目标演唱会详情页】")
        }
        calibThread = Thread { autoCalibrationLoop() }.apply {
            name = "auto-calib"
            start()
        }
        return true
    }

    private fun autoCalibrationLoop() {
        try {
            // 1) purchase entry on the detail page
            val purchase = waitForAutoPoint(
                "⏳ 正在自动定位购票按钮…\n请切到大麦【目标演唱会详情页】"
            ) {
                firstNode(PURCHASE_RESOURCE, null)?.let { nodeCenter(it) }
                    ?.takeIf { p -> p[0] > 0 && p[1] > 0 }
            }
            if (calibAutoCancelled) return
            if (purchase == null) {
                return offerAutoFallback("没有找到购票按钮，请确认已停在大麦演唱会详情页")
            }
            calibPoints["purchase"] = purchase
            SessionBus.log("自动校准 purchase=(${purchase[0]},${purchase[1]})")

            if (calibMode == 1) {
                finishCalibration(CalibResult(purchase, null, null))
                return
            }

            // 2) the user opens the SKU panel with a normal tap (nothing blocks Damai)
            val skuOpen = waitForAutoPoint(
                "✅ 购票按钮已定位\n👉 请像平时买票一样点开「购票」，打开选票面板"
            ) {
                if (firstNode(SKU_RESOURCE, null) != null) intArrayOf(1, 1) else null
            }
            if (calibAutoCancelled) return
            if (skuOpen == null) {
                return offerAutoFallback("没有检测到选票面板，请点开「购票」后再试")
            }

            // 3) session row (mode 3 only)
            var sessionPoint: IntArray? = null
            if (calibMode == 3) {
                sessionPoint = waitForAutoPoint(
                    "⏳ 正在自动定位第 ${calibSessionIndex + 1} 场…\n如果场次列表需要展开，请先点开场次列表"
                ) {
                    val nodes = findNodes(SESSION_ITEM_RESOURCE)
                    if (nodes.size > calibSessionIndex) {
                        val (sw, sh) = realScreenSize()
                        nodeCenter(nodes[calibSessionIndex])
                            ?.takeIf { c -> c[0] in 0..sw && c[1] in 0..sh }
                    } else {
                        null
                    }
                }
                if (calibAutoCancelled) return
                if (sessionPoint == null) {
                    return offerAutoFallback(
                        "没有定位到第 ${calibSessionIndex + 1} 场，请确认场次列表已打开且该场次可见"
                    )
                }
                calibPoints["session"] = sessionPoint
                SessionBus.log("自动校准 session=(${sessionPoint[0]},${sessionPoint[1]})")
            }

            // 4) target price node
            val pricePoint = waitForAutoPoint("⏳ 正在自动定位 ¥$calibPriceKey 票价…") {
                val node = deepestTextMatch("¥$calibPriceKey") ?: deepestTextMatch(calibPriceKey)
                node?.let { nodeCenter(it) }
            }
            if (calibAutoCancelled) return
            if (pricePoint == null) {
                return offerAutoFallback("没有找到 ¥$calibPriceKey 票价，请确认选票面板里有这个价位")
            }
            SessionBus.log("自动校准 price=(${pricePoint[0]},${pricePoint[1]})")

            finishCalibration(CalibResult(purchase, sessionPoint, pricePoint))
        } catch (e: Exception) {
            if (!calibAutoCancelled) offerAutoFallback("自动定位出错：${e.message}")
        }
    }

    /** Poll for a point until found / timeout / cancelled. Updates the status bar. */
    private fun waitForAutoPoint(statusText: String, finder: () -> IntArray?): IntArray? {
        var waited = 0L
        while (waited < autoStepTimeoutMs && !calibAutoCancelled) {
            finder()?.let { return it }
            updateCalibStatus(statusText)
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                return null
            }
            waited += 150
        }
        return null
    }

    private fun nodeCenter(node: AccessibilityNodeInfo): IntArray? = try {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) {
            null
        } else {
            intArrayOf(rect.centerX(), rect.centerY())
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Deepest node whose text contains [needle]. Prefers the SKU price layout
     * subtree so stray matches elsewhere on the page lose.
     */
    private fun deepestTextMatch(needle: String): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestDepth = -1
        fun dfs(node: AccessibilityNodeInfo, depth: Int) {
            val text = node.text?.toString() ?: ""
            if (text.contains(needle) && depth > bestDepth) {
                best = node
                bestDepth = depth
            }
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                dfs(child, depth + 1)
            }
        }
        for (root in allRoots()) {
            val containers = try {
                root.findAccessibilityNodeInfosByViewId(PRICE_LAYOUT_RESOURCE)
            } catch (_: Exception) {
                null
            } ?: continue
            for (c in containers) dfs(c, 0)
            best?.let { return it }
        }
        for (root in allRoots()) {
            dfs(root, 0)
            best?.let { return it }
        }
        return best
    }

    private fun updateCalibStatus(text: String) {
        runOnMain { calibStatusText?.text = text }
    }

    /** Auto step failed: let the user retry, switch to manual tapping, or cancel. */
    private fun offerAutoFallback(reason: String) {
        SessionBus.log("自动校准失败：$reason")
        runOnMain {
            calibStatusText?.text = "⚠ $reason\n可以重试自动定位，或改用手动点选（旧方式）"
            calibStatusBtnRow?.visibility = android.view.View.VISIBLE
        }
    }

    /** Non-blocking status bar floating over Damai; outside touches pass through. */
    private fun showCalibStatus(initialText: String) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (calibStatusView != null) return
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = calibBarBg()
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setLineSpacing(dp(2).toFloat(), 1f)
            text = initialText
        }
        bar.addView(text)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = android.view.View.GONE
        }
        val retryBtn = calibButton("重试自动定位", Color.parseColor("#FF6A33"), Color.WHITE)
        val manualBtn = calibButton("手动点选", Color.parseColor("#FF3A4048"), Color.WHITE)
        val cancelBtn = calibButton("取消", Color.TRANSPARENT, Color.parseColor("#FFB0B0B0"))
        btnRow.addView(retryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f))
        btnRow.addView(manualBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f))
        bar.addView(btnRow)
        retryBtn.setOnClickListener {
            btnRow.visibility = android.view.View.GONE
            calibAutoCancelled = false
            updateCalibStatus("⏳ 重新自动定位…请切到大麦详情页")
            calibThread = Thread { autoCalibrationLoop() }.apply {
                name = "auto-calib"
                start()
            }
        }
        manualBtn.setOnClickListener { switchToManualCalibration() }
        cancelBtn.setOnClickListener {
            calibAutoCancelled = true
            finishCalibration(null)
        }
        calibStatusView = bar
        calibStatusText = text
        calibStatusBtnRow = btnRow
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(110)
        }
        wm.addView(bar, params)
    }

    /** Manual fallback: keep points already located, capture the first missing one by tap. */
    private fun switchToManualCalibration() {
        calibAutoCancelled = true
        runOnMain {
            removeCalibStatusViewOnly()
            calibSteps = when (calibMode) {
                2 -> listOf("purchase", "price")
                3 -> listOf("purchase", "session", "price")
                else -> listOf("purchase")
            }
            val firstMissing = calibSteps.indexOfFirst { calibPoints[it] == null }
            calibStepIndex = if (firstMissing >= 0) firstMissing else calibSteps.lastIndex
            showCalibCapture(calibHintFor(calibSteps[calibStepIndex]))
        }
    }

    private fun finishCalibration(result: CalibResult?) {
        runOnMain {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            removeCalibViews(wm)
            val cb = calibCallback
            calibCallback = null
            cb?.let { Handler(mainLooper).post { it(result) } }
            if (result != null) showCalibDoneBar(wm)
        }
    }

    /** Completion bar: tapping it (a user gesture) brings the app forward, since
     *  background-activity launches are blocked by Android. */
    private fun showCalibDoneBar(wm: WindowManager) {
        val btn = calibButton(
            "✅ 校准完成，配置已生成。点此返回抢票助手",
            Color.parseColor("#1F9D55"), Color.WHITE
        )
        btn.setOnClickListener {
            try {
                startActivity(
                    android.content.Intent(this, MainActivity::class.java)
                        .addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                )
            } catch (_: Exception) {
            }
            runOnMain { removeCalibViews(wm) }
        }
        calibDoneButton = btn
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(180)
        }
        wm.addView(btn, params)
    }

    private fun notifyPhase(text: String) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel("ticket", "抢票进度", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val notification = Notification.Builder(this, "ticket")
                .setSmallIcon(android.R.drawable.ic_menu_myplaces)
                .setContentTitle("抢票助手")
                .setContentText(text)
                .setOngoing(true)
                .build()
            nm.notify(1001, notification)
        } catch (e: Exception) {
        }
    }

    private fun cancelNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(1001)
        } catch (e: Exception) {
        }
    }
}
