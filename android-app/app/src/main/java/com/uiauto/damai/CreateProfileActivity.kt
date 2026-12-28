package com.uiauto.damai

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.graphics.Point
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale

/**
 * Beginner-friendly phone-side profile creator.
 * The user fills a form, then calibrates by actually tapping the real button
 * positions in Damai through an accessibility overlay (no PC, no guessed
 * coordinates). Output is a standard-named profile JSON in files/profiles.
 */
class CreateProfileActivity : Activity() {

    companion object {
        const val EXTRA_EDIT_NAME = "edit_name"
        const val EXTRA_EDIT_JSON = "edit_json"
    }

    private lateinit var editCity: EditText
    private lateinit var editArtist: EditText
    private lateinit var editDate: EditText
    private lateinit var editTime: EditText
    private lateinit var editPrice: EditText
    private lateinit var editSession: EditText
    private lateinit var labelSession: TextView
    private lateinit var spinnerMode: Spinner
    private lateinit var textFilename: TextView
    private lateinit var modeButtons: List<TextView>

    // Authoritative mode state. The spinner is GONE (hidden), so its setSelection
    // callback does not fire reliably; segmented buttons update this directly.
    private var modePosition: Int = 0

    // Edit mode: pre-filled from an existing profile. If mode/price/session are
    // unchanged the original calibrated_points are kept; any change triggers the
    // (fully automatic) re-calibration.
    private var editMode = false
    private var originalName: String? = null
    private var originalJson: String? = null
    private var origMode = 1
    private var origPriceKey = ""
    private var origSessionIndex = 1
    private var origScreenW = 0
    private var origScreenH = 0

    private val modeLabels = listOf(
        "模式 1 · 已预约票价有票（推荐）",
        "模式 2 · 预约票价售罄，改选替代票价",
        "模式 3 · 未预约，自动选场次+票价"
    )

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_create_profile)

        editCity = findViewById(R.id.edit_city)
        editArtist = findViewById(R.id.edit_artist)
        editDate = findViewById(R.id.edit_date)
        editTime = findViewById(R.id.edit_time)
        editPrice = findViewById(R.id.edit_price)
        editSession = findViewById(R.id.edit_session)
        labelSession = findViewById(R.id.label_session)
        spinnerMode = findViewById(R.id.spinner_mode)
        textFilename = findViewById(R.id.text_filename)

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerMode.adapter = adapter
        spinnerMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: android.view.View?,
                position: Int,
                id: Long
            ) {
                applyMode(position)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = updateFilename()
        }
        listOf(editCity, editArtist, editDate, editTime).forEach { it.addTextChangedListener(watcher) }

        // Auto-lowercase pinyin on blur (防呆：用户不小心大写也会被纠正)
        listOf(editCity, editArtist).forEach { et ->
            et.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                if (!hasFocus) {
                    val cur = et.text.toString()
                    val low = cur.lowercase()
                    if (cur != low) {
                        et.setText(low)
                        et.setSelection(low.length)
                    }
                }
            }
        }

        // Date / Time pickers instead of free text
        editDate.setOnClickListener { showDatePicker() }
        editTime.setOnClickListener { showTimePicker() }

        // Mode segmented buttons sync to the hidden spinner (which drives filename + session field)
        modeButtons = listOf(
            findViewById<TextView>(R.id.btn_mode_1),
            findViewById<TextView>(R.id.btn_mode_2),
            findViewById<TextView>(R.id.btn_mode_3)
        )
        modeButtons.forEachIndexed { idx, btn ->
            btn.setOnClickListener {
                modePosition = idx
                spinnerMode.setSelection(idx)
                updateModeButtons(modeButtons, idx)
                applyMode(idx)
            }
        }
        modePosition = spinnerMode.selectedItemPosition
        updateModeButtons(modeButtons, spinnerMode.selectedItemPosition)
        applyMode(modePosition)

        findViewById<Button>(R.id.btn_cancel).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_create).setOnClickListener { startCalibration() }

        // Edit mode: pre-fill everything from the existing profile JSON.
        val editName = intent.getStringExtra(EXTRA_EDIT_NAME)
        val editJson = intent.getStringExtra(EXTRA_EDIT_JSON)
        if (editName != null && editJson != null) {
            editMode = true
            originalName = editName
            originalJson = editJson
            findViewById<TextView>(R.id.text_create_title).text = "✏️ 编辑演唱会配置"
            findViewById<TextView>(R.id.text_create_subtitle).text =
                "保存即可修改；改了模式/票价/场次会自动重新定位，无需手动点坐标"
            findViewById<Button>(R.id.btn_create).text = "保存"
            prefillFromJson(editName, editJson)
        }
    }

    private fun prefillFromJson(name: String, jsonText: String) {
        runCatching {
            val root = JSONObject(jsonText)
            editCity.setText(root.optString("event_keyword"))
            editArtist.setText(root.optString("artist"))
            val price = root.optDouble("target_price", Double.NaN)
            if (!price.isNaN()) {
                editPrice.setText(
                    if (price == price.toLong().toDouble()) price.toLong().toString() else price.toString()
                )
            }
            editSession.setText(root.optInt("session_index", 1).coerceAtLeast(1).toString())
            origMode = root.optInt("selection_mode", 1).coerceIn(1, 3)
            origPriceKey = if (price.isNaN()) "" else priceKeyOf(price)
            origSessionIndex = root.optInt("session_index", 1).coerceAtLeast(1)
            val screen = root.optJSONArray("screen_size")
            if (screen != null && screen.length() == 2) {
                origScreenW = screen.getInt(0)
                origScreenH = screen.getInt(1)
            }
            modePosition = origMode - 1
            updateModeButtons(modeButtons, modePosition)
            applyMode(modePosition)
            // date/time live in the filename, not the JSON body
            Regex("\\d{4}-\\d{2}-\\d{2}").find(name)?.value?.let { editDate.setText(it) }
            Regex("\\d{2}-\\d{2}(?=_mode)").find(name)?.value?.replace('-', ':')?.let { editTime.setText(it) }
            updateFilename()
        }.onFailure { toast("原配置解析失败：${it.message}") }
    }

    private fun priceKeyOf(price: Double): String =
        if (price == price.toLong().toDouble()) price.toLong().toString() else price.toString()

    /** Original filename when identity/date/time are untouched (allows legacy Chinese fields). */
    private fun unchangedIdentityAndTime(): String? {
        val orig = runCatching { JSONObject(originalJson ?: return null) }.getOrNull() ?: return null
        if (editCity.text.toString().trim() != orig.optString("event_keyword")) return null
        if (editArtist.text.toString().trim() != orig.optString("artist")) return null
        val date = editDate.text.toString().trim()
        val time = editTime.text.toString().trim()
        if (!dateRegex.matches(date) || !timeRegex.matches(time)) return null
        return originalName
    }

    /** All side effects of a mode change: filename preview, session field visibility, hint box. */
    private fun applyMode(position: Int) {
        modePosition = position
        updateFilename()
        val isMode3 = position == 2
        labelSession.visibility = if (isMode3) android.view.View.VISIBLE else android.view.View.GONE
        editSession.visibility = if (isMode3) android.view.View.VISIBLE else android.view.View.GONE
        updateModeHint(position)
    }

    /** Plain-language mode explanation: tells the user which calibration steps this mode needs. */
    private fun updateModeHint(position: Int) {
        val title = findViewById<TextView>(R.id.text_mode_hint_title)
        val body = findViewById<TextView>(R.id.text_mode_hint_body)
        when (position) {
            0 -> {
                title.text = "模式1（推荐）· 已预约、目标价位有票"
                body.text =
                    "开售后直接点票档页「确认」，不需要额外校准票价。\n前提：大麦里已对该价位点过「预约」，开售时该价位有票。"
            }
            1 -> {
                title.text = "模式2 · 已预约，但预约的价位可能卖光"
                body.text =
                    "开售自动改点你校准的「替代票价」位置再确认。\n接下来校准时请点你准备改买的那个价位；目标票价也填它。"
            }
            else -> {
                title.text = "模式3 · 没预约 / 要自动选场次"
                body.text =
                    "开售自动选「第 N 场」→ 点目标票价 → 点确认。\n接下来校准会让你依次点：场次位置、票价位置；下方填要选第几场。"
            }
        }
    }

    private fun updateModeButtons(buttons: List<TextView>, selected: Int) {
        buttons.forEachIndexed { i, btn ->
            if (i == selected) {
                btn.setBackgroundResource(R.drawable.bg_segment_selected)
                btn.setTextColor(0xFFFFFFFF.toInt())
            } else {
                btn.setBackgroundResource(R.drawable.bg_segment_normal)
                btn.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private fun showDatePicker() {
        val cal = Calendar.getInstance()
        val current = editDate.text.toString().trim()
        if (current.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
            val parts = current.split("-")
            cal.set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
        }
        DatePickerDialog(
            this,
            { _, year, month, day ->
                editDate.setText(String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day))
            },
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun showTimePicker() {
        val cal = Calendar.getInstance()
        val current = editTime.text.toString().trim()
        if (current.matches(Regex("\\d{1,2}:\\d{2}"))) {
            val parts = current.split(":")
            cal.set(Calendar.HOUR_OF_DAY, parts[0].toInt())
            cal.set(Calendar.MINUTE, parts[1].toInt())
        }
        TimePickerDialog(
            this,
            { _, hour, minute ->
                editTime.setText(String.format(Locale.US, "%02d:%02d", hour, minute))
            },
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true
        ).show()
    }

    // --- form validation ---

    private val pinyinRegex = Regex("^[a-z][a-z0-9]*(_[a-z0-9]+)*$")
    private val dateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val timeRegex = Regex("^\\d{1,2}:\\d{2}$")

    private fun buildFilename(): String? {
        val city = editCity.text.toString().trim().lowercase()
        val artist = editArtist.text.toString().trim().lowercase()
        val date = editDate.text.toString().trim()
        val time = editTime.text.toString().trim()
        if (!pinyinRegex.matches(city) || !pinyinRegex.matches(artist)) return null
        if (!dateRegex.matches(date) || !timeRegex.matches(time)) return null
        val parts = time.split(":")
        val hh = parts[0].padStart(2, '0')
        val mm = parts[1]
        return "${city}_${artist}_${date}_${hh}-${mm}_mode${modePosition + 1}.json"
    }

    private fun updateFilename() {
        val name = buildFilename() ?: (if (editMode) originalName else null)
        if (name == null) {
            textFilename.text = "（填好后自动生成）"
            textFilename.setTextColor(0xFF8A9BA8.toInt())
        } else {
            textFilename.text = "将保存为：$name"
            textFilename.setTextColor(0xFF7EE787.toInt())
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun startCalibration() {
        var filename = buildFilename()
        if (filename == null && editMode) {
            // Legacy profiles may store Chinese in artist/event_keyword; when
            // identity and date/time are untouched, keep the original file name.
            val kept = unchangedIdentityAndTime()
            if (kept != null) filename = kept
        }
        if (filename == null) {
            toast("请检查：城市/艺人用全小写拼音，日期如 2026-12-04，时间如 12:00")
            return
        }
        val priceText = editPrice.text.toString().trim()
        val price = priceText.toDoubleOrNull()
        if (price == null || price <= 0) {
            toast("请填写正确的目标票价，如 780")
            return
        }
        if (price > 99_999) {
            toast("票价数字看起来不对，请只填票价数字，如 780")
            return
        }
        val priceKey = if (price == price.toLong().toDouble()) price.toLong().toString() else price.toString()
        val mode = modePosition + 1
        val sessionIndex = (editSession.text.toString().trim().toIntOrNull() ?: 1).coerceAtLeast(1)

        var replaceOldName: String? = null
        if (editMode) {
            val changed = mode != origMode || priceKey != origPriceKey || sessionIndex != origSessionIndex
            if (!changed) {
                // Nothing that affects coordinates changed: keep original calibrated points.
                saveEditedUnchanged(mode, price, priceKey, sessionIndex, filename)
                return
            }
            if (filename != originalName && File(filesDir, "profiles/$filename").exists()) {
                toast("已存在同名配置：$filename，请换个日期/时间或先删除它")
                return
            }
            replaceOldName = originalName?.takeIf { it != filename }
        } else if (File(filesDir, "profiles/$filename").exists()) {
            toast("该配置文件已存在：$filename，如需重校准请先删除旧文件")
            return
        }
        val service = TicketAccessibilityService.instance
        if (service == null) {
            toast("请先开启无障碍服务，再开始校准")
            return
        }
        if (service.isBusy()) {
            toast("抢票会话进行中，请先停止")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先在授权检查里开启悬浮窗权限，校准需要浮层")
            return
        }

        val (w, h) = realScreenSize()

        // Foolproof: a past sale time is almost always a typo in date/time.
        val date = editDate.text.toString().trim()
        val timeParts = editTime.text.toString().trim().split(":")
        val hh = timeParts[0].padStart(2, '0')
        val mm = timeParts[1]
        val saleEpoch = runCatching {
            java.time.LocalDateTime.parse(
                "$date $hh:$mm:00",
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            ).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
        if (saleEpoch != null && saleEpoch < System.currentTimeMillis()) {
            AlertDialog.Builder(this)
                .setTitle("开售时间在过去？")
                .setMessage(
                    "填写的开售时间 $date $hh:$mm 已经过去了，通常是日期或时间填错。\n\n" +
                        "请点「返回修改」改正；如果确实要用这个时间（例如补录配置），点「仍然继续」。"
                )
                .setPositiveButton("仍然继续") { _, _ ->
                    proceedToCalibration(service, mode, price, priceKey, sessionIndex, w, h, filename, replaceOldName)
                }
                .setNegativeButton("返回修改", null)
                .show()
            return
        }
        proceedToCalibration(service, mode, price, priceKey, sessionIndex, w, h, filename, replaceOldName)
    }

    private fun proceedToCalibration(
        service: TicketAccessibilityService,
        mode: Int,
        price: Double,
        priceKey: String,
        sessionIndex: Int,
        w: Int,
        h: Int,
        filename: String,
        replaceOldName: String?
    ) {
        toast("自动校准开始：请切到大麦，按顶部悬浮条提示操作")
        val started = service.startAutoCalibration(mode, priceKey, sessionIndex) { result ->
            runOnUiThread {
                if (result == null) {
                    toast("校准已取消")
                    return@runOnUiThread
                }
                try {
                    val text = buildProfileJson(
                        mode = mode,
                        price = price,
                        priceKey = priceKey,
                        sessionIndex = sessionIndex,
                        screenW = w,
                        screenH = h,
                        filename = filename,
                        purchase = result.purchase,
                        session = result.session,
                        pricePoint = result.price
                    )
                    writeProfile(text, filename, replaceOldName)
                } catch (e: Exception) {
                    toast("生成失败：${e.message}")
                }
            }
        }
        if (!started) toast("校准启动失败（服务忙或无悬浮窗权限）")
    }

    /** Persist, validate, clear any delete-tombstone, then return to the main screen. */
    private fun writeProfile(text: String, filename: String, replaceOldName: String?) {
        val dir = File(filesDir, "profiles")
        dir.mkdirs()
        File(dir, filename).writeText(text)
        ProfileLoader.parse(filename, text) // validate before declaring success
        if (replaceOldName != null && replaceOldName != filename) {
            File(dir, replaceOldName).delete()
        }
        val prefs = getSharedPreferences("MainActivity", MODE_PRIVATE)
        val deleted = prefs.getStringSet("deleted_profiles", null)
        if (deleted != null && filename in deleted) {
            val mutable = deleted.toMutableSet()
            mutable.remove(filename)
            prefs.edit().putStringSet("deleted_profiles", mutable).apply()
        }
        MainActivity.reloadRequested = filename
        toast("配置已保存：$filename")
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    /** Edit saved without changing mode/price/session: keep the original calibrated points. */
    private fun saveEditedUnchanged(
        mode: Int,
        price: Double,
        priceKey: String,
        sessionIndex: Int,
        filename: String
    ) {
        try {
            val orig = JSONObject(originalJson!!)
            val preset = orig.optJSONObject("calibrated_points")
            val screen = orig.optJSONArray("screen_size")
            val real = realScreenSize()
            val sw = if (screen != null && screen.length() == 2) screen.getInt(0) else real.first
            val sh = if (screen != null && screen.length() == 2) screen.getInt(1) else real.second
            val text = buildProfileJson(
                mode = mode,
                price = price,
                priceKey = priceKey,
                sessionIndex = sessionIndex,
                screenW = sw,
                screenH = sh,
                filename = filename,
                purchase = intArrayOf(0, 0),
                session = null,
                pricePoint = null,
                presetCalibrated = preset
            )
            writeProfile(text, filename, originalName?.takeIf { it != filename })
        } catch (e: Exception) {
            toast("保存失败：${e.message}")
        }
    }

    // --- JSON writing ---

    private fun realScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val point = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        return Pair(point.x, point.y)
    }

    private fun pointArray(x: Int, y: Int): JSONArray = JSONArray().put(x).put(y)

    private fun buildProfileJson(
        mode: Int,
        price: Double,
        priceKey: String,
        sessionIndex: Int,
        screenW: Int,
        screenH: Int,
        filename: String,
        purchase: IntArray,
        session: IntArray?,
        pricePoint: IntArray?,
        presetCalibrated: JSONObject? = null
    ): String {
        val root = JSONObject()
        val baseName = filename.removeSuffix(".json")
        root.put("artist", baseName.substringAfter("_").substringBefore("_"))
        root.put("event_keyword", baseName.substringBefore("_"))
        root.put("selection_mode", mode)
        root.put("target_price", price)
        if (mode == 3) root.put("session_index", sessionIndex)
        root.put("screen_size", JSONArray().put(screenW).put(screenH))
        root.put("timeout", 30)
        root.put("queue_timeout", 180)
        root.put("artifacts", "artifacts/$baseName")

        // Refresh swipe points scale with the real screen (ratios reproduce both
        // factory-calibrated profiles: y_start ≈ 0.156h, y_end ≈ 0.5625h).
        val refreshX = screenW / 2
        val refreshStartY = Math.round(screenH * 0.15625f).toInt()
        val refreshEndY = Math.round(screenH * 0.5625f).toInt()

        val saleWait = JSONObject()
        saleWait.put("timeout", 1800)
        saleWait.put("refresh_interval", 0.5)
        saleWait.put("refresh_settle", 0.25)
        saleWait.put("refresh_start", pointArray(refreshX, refreshStartY))
        saleWait.put("refresh_end", pointArray(refreshX, refreshEndY))
        saleWait.put("refresh_duration_ms", 180)

        val selector = JSONObject()
        selector.put("resource_id", "cn.damai:id/id_project_count_down_layout")
        selector.put("confirm_count", 2)
        selector.put("poll_interval_s", 0.01)
        selector.put("refresh_interval_s", 10)
        selector.put("refresh_stop_at_s", 2.0)
        selector.put("t_fallback_ms", 150)
        saleWait.put("selector", selector)
        root.put("sale_wait", saleWait)

        val calibrated = presetCalibrated ?: JSONObject().apply {
            put("purchase", pointArray(purchase[0], purchase[1]))
            if (mode == 2 && pricePoint != null) {
                val prices = JSONObject()
                prices.put(priceKey, pointArray(pricePoint[0], pricePoint[1]))
                put("replacement_prices", prices)
            }
            if (mode == 3) {
                if (session != null) put("session", pointArray(session[0], session[1]))
                if (pricePoint != null) {
                    val prices = JSONObject()
                    prices.put(priceKey, pointArray(pricePoint[0], pricePoint[1]))
                    put("moving_prices", prices)
                }
            }
        }
        root.put("calibrated_points", calibrated)
        return root.toString(2)
    }
}
