package com.uiauto.damai

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_IMPORT = 1001
        private const val REQUEST_NOTIFICATIONS = 2001
        private const val SALE_TIME_FORMAT = "yyyy-MM-dd HH:mm:ss"

        @JvmStatic
        @Volatile
        var reloadRequested: String? = null
    }

    private lateinit var spinnerProfile: Spinner
    private lateinit var editSaleTime: EditText
    private lateinit var switchDrill: Switch
    private lateinit var textStatus: TextView
    private lateinit var textLog: TextView
    private lateinit var textPhasePill: TextView
    private lateinit var textProfileSummary: TextView
    private lateinit var textAccessibility: TextView
    private lateinit var textPermNotification: TextView
    private lateinit var textPermBattery: TextView
    private lateinit var textPermOverlay: TextView

    private lateinit var btnMode1: TextView
    private lateinit var btnMode2: TextView
    private lateinit var btnMode3: TextView
    private lateinit var textModeHintTitle: TextView
    private lateinit var textModeHintBody: TextView
    private lateinit var btnReadSaleTime: Button
    private lateinit var layoutPermCollapsed: LinearLayout
    private lateinit var layoutPermDetail: LinearLayout
    private lateinit var layoutReadyBanner: LinearLayout
    private lateinit var textReadyTitle: TextView
    private lateinit var textReadyProfile: TextView
    private lateinit var textReadyTime: TextView
    private lateinit var textReadyDamai: TextView
    private lateinit var textReadyDrill: TextView
    private lateinit var layoutMethodsDetail: LinearLayout
    private lateinit var btnExpandMethods: TextView
    private lateinit var textUpdateVersion: TextView
    private lateinit var textUpdateServer: TextView
    private lateinit var textUpdateStatus: TextView

    private var selectedMode: Int = 1
    private var profiles: MutableList<Pair<String, String>> = mutableListOf()
    private val ui = Handler(Looper.getMainLooper())
    private var lastDamaiProbeAt = 0L
    private var cachedDamaiVisible = false

    // Permission wizard state: walks the user through each grant automatically.
    private var wizardActive = false
    private var wizardOpenedA11y = false
    private var wizardOpenedOverlay = false
    private var wizardAskedNotif = false
    private var wizardAskedBattery = false

    private val uiTick = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        textAccessibility = findViewById(R.id.text_accessibility)
        textPermNotification = findViewById(R.id.text_perm_notification)
        textPermBattery = findViewById(R.id.text_perm_battery)
        textPermOverlay = findViewById(R.id.text_perm_overlay)
        spinnerProfile = findViewById(R.id.spinner_profile)
        editSaleTime = findViewById(R.id.edit_sale_time)
        switchDrill = findViewById(R.id.switch_drill)
        textStatus = findViewById(R.id.text_status)
        textLog = findViewById(R.id.text_log)
        textPhasePill = findViewById(R.id.text_phase_pill)
        textProfileSummary = findViewById(R.id.text_profile_summary)

        btnMode1 = findViewById(R.id.btn_mode_1)
        btnMode2 = findViewById(R.id.btn_mode_2)
        btnMode3 = findViewById(R.id.btn_mode_3)
        textModeHintTitle = findViewById(R.id.text_mode_hint_title)
        textModeHintBody = findViewById(R.id.text_mode_hint_body)
        btnReadSaleTime = findViewById(R.id.btn_read_sale_time)
        layoutPermCollapsed = findViewById(R.id.layout_perm_collapsed)
        layoutPermDetail = findViewById(R.id.layout_perm_detail)
        layoutReadyBanner = findViewById(R.id.layout_ready_banner)
        textReadyTitle = findViewById(R.id.text_ready_title)
        textReadyProfile = findViewById(R.id.text_ready_profile)
        textReadyTime = findViewById(R.id.text_ready_time)
        textReadyDamai = findViewById(R.id.text_ready_damai)
        textReadyDrill = findViewById(R.id.text_ready_drill)
        layoutMethodsDetail = findViewById(R.id.layout_methods_detail)
        btnExpandMethods = findViewById(R.id.btn_expand_methods)
        textUpdateVersion = findViewById(R.id.text_update_version)
        textUpdateServer = findViewById(R.id.text_update_server)
        textUpdateStatus = findViewById(R.id.text_update_status)

        textLog.movementMethod = ScrollingMovementMethod()

        findViewById<Button>(R.id.btn_open_accessibility).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            catch (e: Exception) { toast("无法打开无障碍设置，请手动前往 设置→无障碍") }
        }
        findViewById<Button>(R.id.btn_perm_notification).setOnClickListener {
            requestNotificationPermissionIfNeeded(force = true)
        }
        findViewById<Button>(R.id.btn_perm_battery).setOnClickListener { requestIgnoreBatteryOptimizations() }
        findViewById<Button>(R.id.btn_perm_overlay).setOnClickListener { requestOverlayPermission() }
        findViewById<Button>(R.id.btn_import_profile).setOnClickListener { pickProfileFile() }
        findViewById<Button>(R.id.btn_delete_profile).setOnClickListener { confirmDeleteProfile() }
        findViewById<Button>(R.id.btn_edit_profile).setOnClickListener { editSelectedProfile() }
        findViewById<Button>(R.id.btn_auto_grant).setOnClickListener { startWizard() }
        findViewById<Button>(R.id.btn_create_profile).setOnClickListener {
            startActivity(Intent(this, CreateProfileActivity::class.java))
        }
        findViewById<Button>(R.id.btn_start).setOnClickListener { onStartClicked() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            TicketAccessibilityService.instance?.cancelSession()
        }

        // Mode segmented buttons
        btnMode1.setOnClickListener { setMode(1) }
        btnMode2.setOnClickListener { setMode(2) }
        btnMode3.setOnClickListener { setMode(3) }

        // Read sale time from Damai page
        btnReadSaleTime.setOnClickListener { readSaleTimeFromPage() }

        // Tap sale time field → picker (still allows manual edit after focusing)
        editSaleTime.setOnClickListener { showSaleTimePicker() }
        editSaleTime.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                v.clearFocus()
                showSaleTimePicker()
            }
        }

        // Methods expand toggle
        var methodsExpanded = false
        btnExpandMethods.setOnClickListener {
            methodsExpanded = !methodsExpanded
            layoutMethodsDetail.visibility = if (methodsExpanded) View.VISIBLE else View.GONE
            btnExpandMethods.text = if (methodsExpanded) "收起" else "展开"
        }

        // Software self-update
        findViewById<Button>(R.id.btn_set_server).setOnClickListener { showServerAddressDialog() }
        findViewById<Button>(R.id.btn_check_update).setOnClickListener {
            if (UpdateManager.serverUrl(this).isBlank()) {
                toast("请先设置服务器地址")
                showServerAddressDialog()
            } else {
                checkUpdate(manual = true)
            }
        }
        refreshUpdateCard()

        switchDrill.setOnCheckedChangeListener { _, _ -> updateReadyBanner() }

        spinnerProfile.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position in profiles.indices) {
                    runCatching {
                        ProfileLoader.parse(profiles[position].first, profiles[position].second).selectionMode
                    }.getOrNull()?.let { m -> setMode(m) }
                }
                updateProfileSummary()
                updateReadyBanner()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        loadProfiles()
        restorePrefs()
        updateModeButtons()
        requestNotificationPermissionIfNeeded(force = false)
        // First launch: auto-start the permission wizard so the user just taps "允许".
        val prefs = getPreferences(MODE_PRIVATE)
        if (!prefs.contains("onboarded")) {
            prefs.edit().putBoolean("onboarded", true).putBoolean("wizard_active", true).apply()
            wizardActive = true
        } else {
            wizardActive = prefs.getBoolean("wizard_active", false)
        }
        ui.post(uiTick)

        // Silent auto-check on launch: only bother the user when an update exists.
        if (UpdateManager.serverUrl(this).isNotBlank()) checkUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        val newProfile = reloadRequested
        if (newProfile != null) {
            reloadRequested = null
            // A fresh profile with this name replaces any tombstoned entry.
            val deleted = deletedProfiles()
            if (deleted.remove(newProfile)) {
                getPreferences(MODE_PRIVATE).edit().putStringSet("deleted_profiles", deleted).apply()
            }
            loadProfiles()
            val index = profiles.indexOfFirst { it.first == newProfile }
            if (index >= 0) {
                spinnerProfile.setSelection(index)
                toast("已加载新配置：$newProfile")
            }
        }
        if (wizardActive) advanceWizard()
    }

    override fun onDestroy() {
        ui.removeCallbacks(uiTick)
        super.onDestroy()
    }

    // ---------- software self-update ----------

    private fun refreshUpdateCard() {
        textUpdateVersion.text = "当前版本：v${UpdateManager.localVersionName(this)}" +
            "（${UpdateManager.localVersionCode(this)}）"
        val server = UpdateManager.serverUrl(this)
        if (server.isBlank()) {
            textUpdateServer.text = "更新服务器：未设置"
            textUpdateServer.setTextColor(getColor(R.color.text_hint))
        } else {
            textUpdateServer.text = "更新服务器：$server"
            textUpdateServer.setTextColor(getColor(R.color.text_secondary))
        }
    }

    private fun setUpdateStatus(text: String, colorRes: Int = R.color.text_secondary) {
        textUpdateStatus.text = text
        textUpdateStatus.setTextColor(getColor(colorRes))
    }

    /** Dialog to enter/edit the server base URL; validated against update.json before saving. */
    private fun showServerAddressDialog() {
        val input = EditText(this).apply {
            hint = "示例：http://192.168.1.50:8000"
            setText(UpdateManager.serverUrl(this@MainActivity))
            setSelection(text.length)
            setPadding(28, 20, 28, 20)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("设置更新服务器地址")
            .setMessage("服务器上放好 update.json 和新版 APK 即可；地址会保存，以后换服务器随时改。")
            .setView(container)
            .setPositiveButton("验证并保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        // Intercept OK so a wrong address keeps the dialog open instead of silently closing.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val raw = input.text.toString().trim()
            if (raw.isBlank()) {
                toast("请输入服务器地址"); return@setOnClickListener
            }
            val base = UpdateManager.normalize(raw)
            input.setText(base)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            setUpdateStatus("正在连接 $base 验证…", R.color.amber)
            UpdateManager.check(this, baseOverride = base) { result ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                when (result) {
                    is UpdateManager.Result.UpToDate -> {
                        UpdateManager.saveServer(this, base)
                        refreshUpdateCard()
                        setUpdateStatus("✓ 地址有效，已是最新版本", R.color.green)
                        toast("连接成功，当前已是最新版本")
                        dialog.dismiss()
                    }
                    is UpdateManager.Result.Update -> {
                        UpdateManager.saveServer(this, base)
                        refreshUpdateCard()
                        dialog.dismiss()
                        showUpdateDialog(result.info)
                    }
                    is UpdateManager.Result.Failure -> {
                        setUpdateStatus("✗ 连接失败：${result.message}", R.color.red)
                        toast("地址验证失败：${result.message}")
                    }
                    is UpdateManager.Result.NoServer -> {
                        toast("请输入服务器地址")
                    }
                }
            }
        }
    }

    private fun checkUpdate(manual: Boolean) {
        setUpdateStatus("正在检查更新…", R.color.amber)
        UpdateManager.check(this) { result ->
            when (result) {
                is UpdateManager.Result.UpToDate -> {
                    setUpdateStatus("✓ 当前已是最新版本", R.color.green)
                    if (manual) toast("当前已是最新版本")
                }
                is UpdateManager.Result.Update -> {
                    setUpdateStatus("发现新版本 v${result.info.versionName}", R.color.brand)
                    showUpdateDialog(result.info)
                }
                is UpdateManager.Result.Failure -> {
                    setUpdateStatus("✗ 检查失败：${result.message}", R.color.red)
                    if (manual) toast("检查更新失败：${result.message}")
                }
                is UpdateManager.Result.NoServer -> {
                    setUpdateStatus("设置服务器地址后，有新版会自动提示", R.color.text_hint)
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateManager.Info) {
        val title = if (info.versionName.isNotBlank())
            "发现新版本 v${info.versionName}" else "发现新版本（${info.versionCode}）"
        val notes = info.notes.ifBlank { "（服务器未提供更新说明）" }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(notes)
            .setPositiveButton("立即更新") { _, _ -> startDownload(info) }
            .setNegativeButton("以后再说", null)
            .setCancelable(false)
            .show()
    }

    private fun startDownload(info: UpdateManager.Info) {
        val progress = android.app.ProgressDialog(this).apply {
            setTitle("下载更新")
            setMessage("正在从服务器下载新版安装包，请勿关闭 App")
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            progress = 0
            setCancelable(false)
        }
        progress.show()
        UpdateManager.download(this, info.apkUrl, onProgress = { pct ->
            progress.progress = pct
            progress.setMessage("正在下载… $pct%")
        }) { file ->
            progress.dismiss()
            if (file == null) {
                setUpdateStatus("✗ 下载失败，请检查网络后重试", R.color.red)
                toast("下载失败，请重试")
                return@download
            }
            setUpdateStatus("✓ 下载完成，正在拉起安装…", R.color.green)
            val ok = UpdateManager.install(this)
            if (!ok) {
                toast("请先允许「安装未知应用」权限，允许后再点一次「检查更新」")
            }
        }
    }


    private fun setMode(mode: Int) {
        selectedMode = mode.coerceIn(1, 3)
        updateModeButtons()
        updateModeHint()
        updateReadyBanner()
    }

    private fun updateModeButtons() {
        val selected = listOf(btnMode1, btnMode2, btnMode3)[selectedMode - 1]
        for ((i, btn) in listOf(btnMode1, btnMode2, btnMode3).withIndex()) {
            if (btn === selected) {
                btn.setBackgroundResource(R.drawable.bg_segment_selected)
                btn.setTextColor(0xFFFFFFFF.toInt())
            } else {
                btn.setBackgroundResource(R.drawable.bg_segment_normal)
                btn.setTextColor(getColorCompat(R.color.text_secondary))
            }
        }
    }

    /** Plain-language explanation of the selected mode: what it does + when to use it + prerequisites. */
    private fun updateModeHint() {
        when (selectedMode) {
            1 -> {
                textModeHintTitle.text = "模式1（推荐）· 已预约、目标价位有票"
                textModeHintBody.text =
                    "开售后票档页直接点「确认」，步骤最少、速度最快。\n前提：大麦里已对目标价位点过「预约」，开售时该价位有票。"
            }
            2 -> {
                textModeHintTitle.text = "模式2 · 已预约，但预约的价位可能卖光"
                textModeHintBody.text =
                    "开售自动点你提前选好的「替代票价」位置，再点确认，退一档价位也能抢到。\n前提：新建配置时「目标票价」填替代价位，并校准该票价坐标。"
            }
            else -> {
                textModeHintTitle.text = "模式3 · 没预约 / 要自动选场次"
                textModeHintBody.text =
                    "开售自动选「第 N 场」→ 点目标票价 → 点确认。\n前提：新建配置时填好场次序号，并校准场次和票价坐标。"
            }
        }
    }

    // --- sale time: read from page or pick ---

    private fun readSaleTimeFromPage() {
        val service = TicketAccessibilityService.instance
        if (service == null || !isAccessibilityEnabled()) {
            toast("请先开启无障碍服务，再读取页面时间")
            return
        }
        val ms = service.readPageSaleTimeMs()
        if (ms == null) {
            toast("没读到开售时间：请确认停在大麦演唱会详情页（页面显示\"开抢\"倒计时）")
            return
        }
        val text = DateTimeFormatter.ofPattern(SALE_TIME_FORMAT).format(
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), ZoneId.systemDefault())
        )
        editSaleTime.setText(text)
        toast("已读取开售时间：$text")
        updateReadyBanner()
    }

    private fun showSaleTimePicker() {
        val cal = Calendar.getInstance()
        // Parse current text if valid, else default to now
        runCatching {
            LocalDateTime.parse(editSaleTime.text.toString().trim(), DateTimeFormatter.ofPattern(SALE_TIME_FORMAT))
        }.getOrNull()?.let {
            cal.set(it.year, it.monthValue - 1, it.dayOfMonth, it.hour, it.minute)
        }
        DatePickerDialog(
            this,
            { _, year, month, day ->
                TimePickerDialog(
                    this,
                    { _, hour, minute ->
                        val text = String.format(Locale.US, "%04d-%02d-%02d %02d:%02d:00", year, month + 1, day, hour, minute)
                        editSaleTime.setText(text)
                        updateReadyBanner()
                    },
                    cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true
                ).show()
            },
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    // --- permission checklist ---

    private fun setPill(tv: TextView, granted: Boolean, grantedText: String, deniedText: String) {
        tv.text = if (granted) grantedText else deniedText
        if (granted) {
            tv.setBackgroundResource(R.drawable.pill_green)
            tv.setTextColor(getColorCompat(R.color.green))
        } else {
            tv.setBackgroundResource(R.drawable.pill_red)
            tv.setTextColor(getColorCompat(R.color.red))
        }
    }

    private fun getColorCompat(resId: Int): Int =
        if (Build.VERSION.SDK_INT >= 23) getColor(resId) else resources.getColor(resId)

    private fun isAccessibilityEnabled(): Boolean {
        val setting = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val serviceId = "$packageName/${TicketAccessibilityService::class.java.name}"
        return setting.split(':', ';').any { it.equals(serviceId, ignoreCase = true) }
    }

    private fun isNotificationGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

    private fun isBatteryWhitelisted(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isOverlayGranted(): Boolean = Settings.canDrawOverlays(this)

    private fun refreshPermissions() {
        val a11y = isAccessibilityEnabled()
        val notif = isNotificationGranted()
        val bat = isBatteryWhitelisted()
        val ov = isOverlayGranted()
        setPill(textAccessibility, a11y, "已开启", "未开启")
        setPill(textPermNotification, notif, "已授权", "未授权")
        setPill(textPermBattery, bat, "已允许", "未允许")
        setPill(textPermOverlay, ov, "已允许", "未允许")
        val allReady = a11y && notif && bat && ov
        layoutPermCollapsed.visibility = if (allReady) View.VISIBLE else View.GONE
        layoutPermDetail.visibility = if (allReady) View.GONE else View.VISIBLE
    }

    private fun requestNotificationPermissionIfNeeded(force: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else if (force) {
            toast("通知权限已授权")
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            toast("请手动在系统设置中允许本应用后台运行")
        }
    }

    private fun requestOverlayPermission() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            toast("无法打开悬浮窗设置，请手动前往 应用权限→悬浮窗")
        }
    }

    // --- permission wizard: walk the user through every grant automatically ---

    private fun startWizard() {
        wizardOpenedA11y = false
        wizardOpenedOverlay = false
        wizardAskedNotif = false
        wizardAskedBattery = false
        wizardActive = true
        getPreferences(MODE_PRIVATE).edit().putBoolean("wizard_active", true).apply()
        advanceWizard()
    }

    /** Fire the next missing permission's request. Each channel is triggered at most
     *  once per wizard run, so a user who declines is never looped. */
    private fun advanceWizard() {
        if (!wizardActive) return
        val a11y = isAccessibilityEnabled()
        val notif = isNotificationGranted()
        val bat = isBatteryWhitelisted()
        val ov = isOverlayGranted()
        when {
            !a11y && !wizardOpenedA11y -> {
                wizardOpenedA11y = true
                toast("第 1 步/共 4 步：请开启「抢票助手」无障碍服务")
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Exception) {}
            }
            !ov && !wizardOpenedOverlay -> {
                wizardOpenedOverlay = true
                toast("第 2 步/共 4 步：请允许「显示悬浮窗」")
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
            }
            !notif && !wizardAskedNotif -> {
                wizardAskedNotif = true
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
                }
            }
            !bat && !wizardAskedBattery -> {
                wizardAskedBattery = true
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                } catch (_: Exception) {}
            }
            else -> finishWizard(a11y && notif && bat && ov)
        }
    }

    private fun finishWizard(allDone: Boolean) {
        wizardActive = false
        getPreferences(MODE_PRIVATE).edit().putBoolean("wizard_active", false).apply()
        refreshPermissions()
        if (allDone) toast("✓ 全部授权完成，可以开始用了")
        else toast("部分权限未开启，可点「一键授权」重试或逐项手动开启")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS && wizardActive) advanceWizard()
    }

    // --- ready banner + status ---

    private fun updateReadyBanner() {
        val pos = spinnerProfile.selectedItemPosition
        val profileOk = pos in profiles.indices
        val saleOk = runCatching {
            LocalDateTime.parse(editSaleTime.text.toString().trim(), DateTimeFormatter.ofPattern(SALE_TIME_FORMAT))
        }.isSuccess
        // Damai visibility: throttle to ~1s to avoid hammering the a11y tree
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastDamaiProbeAt >= 1000) {
            lastDamaiProbeAt = now
            cachedDamaiVisible = TicketAccessibilityService.instance?.isDamaiDetailVisible() == true
        }
        val damaiOk = cachedDamaiVisible
        val drillOn = switchDrill.isChecked

        setReadyItem(textReadyProfile, profileOk, "已选配置", "选择配置")
        setReadyItem(textReadyTime, saleOk, "开售时间已设", "设置开售时间")
        setReadyItem(textReadyDamai, damaiOk, "已在大麦详情页", "停在大麦详情页")
        setReadyItem(textReadyDrill, true, if (drillOn) "演练模式" else "正式模式", "")

        val allOk = profileOk && saleOk && damaiOk
        if (allOk) {
            layoutReadyBanner.setBackgroundResource(R.drawable.bg_banner_ready)
            textReadyTitle.text = "✓ 准备就绪，可以启动"
            textReadyTitle.setTextColor(getColorCompat(R.color.green))
        } else {
            layoutReadyBanner.setBackgroundResource(R.drawable.bg_banner_pending)
            textReadyTitle.text = "⏳ 还差几步就能启动"
            textReadyTitle.setTextColor(getColorCompat(R.color.text_primary))
        }
    }

    private fun setReadyItem(tv: TextView, ok: Boolean, yesText: String, noText: String) {
        tv.text = if (ok) "✓ $yesText" else "✗ $noText"
        tv.setTextColor(if (ok) getColorCompat(R.color.green) else getColorCompat(R.color.text_secondary))
    }

    private fun refreshStatus() {
        refreshPermissions()
        val labels = mapOf(
            "idle" to "空闲", "preflight" to "预检中", "wait_detail" to "等待详情页",
            "waiting" to "等待开售", "triggered" to "已触发·点击购票", "ticket_panel" to "票档页",
            "order_page" to "确认购买页", "submitting" to "提交订单", "alipay_loop" to "等待支付宝",
            "done" to "已到支付宝", "drill_stopped" to "演练完成", "cancelled" to "已取消",
            "error" to "失败", "queuing" to "排队中"
        )
        val phaseLabel = labels[SessionBus.phase] ?: SessionBus.phase
        textPhasePill.text = phaseLabel
        val running = SessionBus.phase !in listOf("idle", "done", "drill_stopped", "cancelled", "error")
        when {
            SessionBus.phase == "done" || SessionBus.phase == "drill_stopped" -> {
                textPhasePill.setBackgroundResource(R.drawable.pill_green)
                textPhasePill.setTextColor(getColorCompat(R.color.green))
            }
            SessionBus.phase == "error" || SessionBus.phase == "cancelled" -> {
                textPhasePill.setBackgroundResource(R.drawable.pill_red)
                textPhasePill.setTextColor(getColorCompat(R.color.red))
            }
            running -> {
                textPhasePill.setBackgroundResource(R.drawable.pill_amber)
                textPhasePill.setTextColor(getColorCompat(R.color.amber))
            }
            else -> {
                textPhasePill.setBackgroundResource(R.drawable.pill_amber)
                textPhasePill.setTextColor(getColorCompat(R.color.text_hint))
            }
        }

        val sb = StringBuilder()
        if (SessionBus.detail.isNotEmpty()) sb.append(SessionBus.detail).append('\n')
        SessionBus.trigger?.let { sb.append("触发方式：").append(it).append('\n') }
        sb.append("刷新：").append(SessionBus.refreshCount)
            .append("　提交：").append(SessionBus.submitAttempts)
            .append("　重试：").append(SessionBus.retryAttempts).append('\n')
        SessionBus.ntpOffsetMs?.let { sb.append("手机时钟偏差：").append(it).append(" ms\n") }
        SessionBus.countdownLastSeenToSaleMs?.let {
            sb.append("倒计时最后出现：距开售 ")
                .append(String.format(Locale.US, "%.1f", it / 1000.0)).append(" s\n")
        }
        textStatus.text = sb.toString()
        val logs = SessionBus.snapshotLogs()
        textLog.text = if (logs.isEmpty()) "日志等待输出…" else logs.takeLast(12).joinToString("\n")
        updateReadyBanner()
    }

    private fun updateProfileSummary() {
        val position = spinnerProfile.selectedItemPosition
        if (position < 0 || position >= profiles.size) {
            textProfileSummary.text = "未选择配置"
            return
        }
        val name = profiles[position].first
        val summary = try {
            val cfg = ProfileLoader.parse(name, profiles[position].second)
            val json = org.json.JSONObject(profiles[position].second)
            val artist = json.optString("artist", "?")
            val city = json.optString("event_keyword", "?")
            // Filename: {city}_{artist}_{YYYY-MM-DD}_{HH-MM}_modeN.json — artist may contain underscores.
            val datePart = Regex("\\d{4}-\\d{2}-\\d{2}").find(name)?.value ?: "?"
            val timePart = Regex("\\d{2}-\\d{2}(?=_mode)").find(name)?.value?.replace('-', ':') ?: "?"
            "🎤 $artist　📍 $city\n" +
                "📅 ${datePart} $timePart　💰 ¥${cfg.priceKey}\n" +
                "🎟 模式 ${cfg.selectionMode}　📱 ${cfg.screenWidth}×${cfg.screenHeight}"
        } catch (e: Exception) {
            "配置无效：${e.message}"
        }
        textProfileSummary.text = summary
    }

    // --- profile management ---

    private fun loadProfiles() {
        profiles.clear()
        val deleted = deletedProfiles()
        try {
            val names = assets.list("profiles") ?: emptyArray()
            for (name in names.filter { it.endsWith(".json") && it !in deleted }) {
                val text = assets.open("profiles/$name").bufferedReader().use { it.readText() }
                profiles.add(Pair(name, text))
            }
        } catch (e: Exception) {
        }
        val importedDir = File(filesDir, "profiles")
        if (importedDir.isDirectory) {
            importedDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { file ->
                profiles.removeAll { it.first == file.name }
                if (file.name !in deleted) profiles.add(Pair(file.name, file.readText()))
            }
        }
        profiles.sortBy { it.first }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, profiles.map { it.first })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerProfile.adapter = adapter
    }

    /** Names hidden from the profile list. Covers bundled assets (which cannot be
     *  deleted physically) as well as imported files. Re-importing the same name
     *  removes the tombstone. */
    private fun deletedProfiles(): MutableSet<String> =
        (getPreferences(MODE_PRIVATE).getStringSet("deleted_profiles", null) ?: emptySet()).toMutableSet()

    /** Open the selected profile in the editor; unchanged key fields keep calibration. */
    private fun editSelectedProfile() {
        val pos = spinnerProfile.selectedItemPosition
        if (pos !in profiles.indices) {
            toast("请先选择要编辑的配置")
            return
        }
        val (name, json) = profiles[pos]
        if (runCatching { ProfileLoader.parse(name, json) }.isFailure) {
            toast("该配置无法解析，无法编辑")
            return
        }
        startActivity(
            Intent(this, CreateProfileActivity::class.java)
                .putExtra(CreateProfileActivity.EXTRA_EDIT_NAME, name)
                .putExtra(CreateProfileActivity.EXTRA_EDIT_JSON, json)
        )
    }

    private fun confirmDeleteProfile() {
        val pos = spinnerProfile.selectedItemPosition
        if (pos !in profiles.indices) {
            toast("没有可删除的配置")
            return
        }
        val name = profiles[pos].first
        AlertDialog.Builder(this)
            .setTitle("删除配置？")
            .setMessage("将删除「$name」。\n\n删除后如需再次使用，可重新导入或新建同名配置。")
            .setPositiveButton("删除") { _, _ -> deleteProfile(name) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteProfile(name: String) {
        try {
            val file = File(File(filesDir, "profiles"), name)
            if (file.isFile) file.delete()
            val deleted = deletedProfiles()
            deleted.add(name)
            getPreferences(MODE_PRIVATE).edit().putStringSet("deleted_profiles", deleted).apply()
            val wasSaved = getPreferences(MODE_PRIVATE).getString("profile_name", null) == name
            loadProfiles()
            if (profiles.isNotEmpty()) spinnerProfile.setSelection(0)
            if (wasSaved) getPreferences(MODE_PRIVATE).edit().remove("profile_name").apply()
            updateProfileSummary()
            updateReadyBanner()
            toast("已删除：$name")
        } catch (e: Exception) {
            toast("删除失败：${e.message}")
        }
    }

    private fun pickProfileFile() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "application/json"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(intent, "选择 profile JSON 文件"), REQUEST_IMPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        try {
            var name = queryFileName(uri) ?: "imported-profile.json"
            name = sanitizeFileName(name)
            val dir = File(filesDir, "profiles")
            dir.mkdirs()
            val target = File(dir, name)
            contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("无法读取所选文件")
            ProfileLoader.parse(name, target.readText())
            val deleted = deletedProfiles()
            if (deleted.remove(name)) {
                getPreferences(MODE_PRIVATE).edit().putStringSet("deleted_profiles", deleted).apply()
            }
            loadProfiles()
            val index = profiles.indexOfFirst { it.first == name }
            if (index >= 0) spinnerProfile.setSelection(index)
            toast("已导入：$name")
        } catch (e: Exception) {
            toast("导入失败：${e.message}")
        }
    }

    private fun queryFileName(uri: Uri): String? {
        var name: String? = null
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val columnIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (columnIndex >= 0 && cursor.moveToFirst()) name = cursor.getString(columnIndex)
        }
        return name ?: uri.lastPathSegment
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.map { c ->
            if (c.code in 0x20..0x7e && c !in "\\/:*?\"<>|") c else '_'
        }.joinToString("")
        val withExt = if (cleaned.endsWith(".json")) cleaned else "$cleaned.json"
        return if (withExt == ".json") "imported-profile.json" else withExt
    }

    // --- session control ---

    private fun onStartClicked() {
        val service = TicketAccessibilityService.instance
        if (service == null || !isAccessibilityEnabled()) {
            toast("请先开启无障碍服务")
            return
        }
        if (service.isBusy()) {
            toast("会话已在进行中，请先停止")
            return
        }
        if (profiles.isEmpty()) {
            toast("没有可用的 profile")
            return
        }
        val selected = profiles[spinnerProfile.selectedItemPosition.coerceAtLeast(0)]
        val config = try {
            val parsed = ProfileLoader.parse(selected.first, selected.second)
            val saleText = editSaleTime.text.toString().trim()
            val sale = LocalDateTime.parse(saleText, DateTimeFormatter.ofPattern(SALE_TIME_FORMAT))
            val epochMs = sale.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            parsed.copy(
                saleTimeEpochMs = epochMs,
                drillMode = switchDrill.isChecked,
                selectionMode = selectedMode
            )
        } catch (e: Exception) {
            toast("参数错误：${e.message}")
            return
        }
        val missing = buildList {
            if (!isNotificationGranted()) add("通知权限")
            if (!isBatteryWhitelisted()) add("后台运行")
            if (!isOverlayGranted()) add("悬浮窗")
        }
        if (missing.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("还差几项授权")
                .setMessage("缺少：${missing.joinToString("、")}。\n\n现在自动帮你逐个开启吗？跟着系统弹窗点「允许」即可。")
                .setPositiveButton("一键授权") { _, _ -> startWizard() }
                .setNegativeButton("暂不，直接启动") { _, _ -> launchSession(service, config, selected) }
                .show()
            return
        }
        if (!isNetworkAvailable()) {
            toast("手机当前未联网，请先连接网络再抢票")
            return
        }
        if (config.saleTimeEpochMs <= System.currentTimeMillis()) {
            toast("提示：开售时间已过，启动后将立即触发")
        }
        if (!config.drillMode) {
            AlertDialog.Builder(this)
                .setTitle("确认正式抢票？")
                .setMessage(
                    "正式模式会自动点击到「立即提交」，支付宝收银台出现后立刻停止，绝不替你付款。\n\n" +
                        "请确认：\n· 手机已停在大麦目标演唱会详情页\n· 目标票价已预约（模式 1）\n· 网络稳定、App 已保持屏幕常亮\n\n" +
                        "新手建议先勾上「演练模式」跑一遍（到确认购买页即停）。"
                )
                .setPositiveButton("确认启动") { _, _ -> launchSession(service, config, selected) }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        launchSession(service, config, selected)
    }

    private fun launchSession(service: TicketAccessibilityService, config: TicketConfig, selected: Pair<String, String>) {
        savePrefs(selected.first, editSaleTime.text.toString().trim(), switchDrill.isChecked, selectedMode - 1)
        val started = service.startSession(config)
        toast(if (started) "已启动，请切到大麦详情页等待" else "启动失败：会话已在进行中")
    }

    private fun isNetworkAvailable(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        true
    }

    private fun restorePrefs() {
        val prefs = getPreferences(MODE_PRIVATE)
        val savedName = prefs.getString("profile_name", null)
        val index = profiles.indexOfFirst { it.first == savedName }
        if (index >= 0) spinnerProfile.setSelection(index)
        editSaleTime.setText(prefs.getString("sale_time", ""))
        switchDrill.isChecked = prefs.getBoolean("drill", true)
        setMode(prefs.getInt("mode", 0) + 1)
    }

    private fun savePrefs(name: String, saleTime: String, drill: Boolean, modePosition: Int) {
        getPreferences(MODE_PRIVATE).edit()
            .putString("profile_name", name)
            .putString("sale_time", saleTime)
            .putBoolean("drill", drill)
            .putInt("mode", modePosition)
            .apply()
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
