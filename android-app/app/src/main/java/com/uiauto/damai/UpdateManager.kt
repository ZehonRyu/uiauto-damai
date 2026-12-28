package com.uiauto.damai

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update over a user-provided server address.
 *
 * Server contract: host two files under the configured base URL:
 *   update.json  -> {"versionCode":2,"versionName":"1.1","apkUrl":"app.apk","notes":"..."}
 *   app.apk      -> the new APK (apkUrl may also be an absolute http(s) URL)
 *
 * The address lives in SharedPreferences and can be changed any time; it is
 * only persisted after a successful validation against update.json.
 */
object UpdateManager {

    private const val PREFS = "update"
    private const val KEY_SERVER = "server_url"
    private const val MANIFEST_NAME = "update.json"
    const val APK_NAME = "damai-ticket-helper.apk"

    data class Info(
        val versionCode: Long,
        val versionName: String,
        val apkUrl: String,
        val notes: String
    )

    sealed class Result {
        object NoServer : Result()
        object UpToDate : Result()
        data class Update(val info: Info, val currentCode: Long) : Result()
        data class Failure(val message: String) : Result()
    }

    // ---------- server address persistence ----------

    fun serverUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SERVER, "") ?: ""

    fun saveServer(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SERVER, normalize(url))
            .apply()
    }

    /** Accepts "192.168.1.5:8000", "http://x/", "https://x/dir/" → canonical base without trailing slash. */
    fun normalize(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        return u
    }

    // ---------- local version ----------

    fun localVersionCode(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }

    fun localVersionName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    // ---------- check ----------

    /** Fetches update.json on a background thread; [cb] always runs on the main thread. */
    fun check(ctx: Context, baseOverride: String? = null, cb: (Result) -> Unit) {
        val base = baseOverride?.let { normalize(it) } ?: serverUrl(ctx)
        if (base.isEmpty()) {
            cb(Result.NoServer)
            return
        }
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            try {
                val text = httpGetString("$base/$MANIFEST_NAME", 8000, 12000)
                val json = JSONObject(text)
                val code = json.optLong("versionCode", json.optLong("version_code", 0L))
                if (code <= 0L) throw IOException("update.json 缺少 versionCode 字段")
                val name = json.optString("versionName", json.optString("version_name", ""))
                var apk = json.optString("apkUrl", json.optString("apk_url", ""))
                if (apk.isBlank()) throw IOException("update.json 缺少 apkUrl 字段")
                apk = apk.trim()
                if (!apk.startsWith("http://") && !apk.startsWith("https://")) {
                    apk = "$base/${apk.trimStart('/')}"
                }
                val notes = json.optString("notes", json.optString("message", ""))
                val local = localVersionCode(app)
                main.post {
                    if (code > local) cb(Result.Update(Info(code, name, apk, notes), local))
                    else cb(Result.UpToDate)
                }
            } catch (e: Exception) {
                main.post { cb(Result.Failure(humanError(e))) }
            }
        }.start()
    }

    // ---------- download & install ----------

    /** Downloads the APK to app-specific external storage; callbacks run on the main thread. */
    fun download(
        ctx: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit,
        onDone: (File?) -> Unit
    ) {
        val app = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            try {
                val dir = app.getExternalFilesDir(null)
                    ?: throw IOException("外部存储不可用")
                val target = File(dir, APK_NAME)
                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                }
                try {
                    conn.connect()
                    if (conn.responseCode !in 200..299) {
                        throw IOException("下载失败 HTTP ${conn.responseCode}")
                    }
                    val total = conn.contentLengthLong.coerceAtLeast(1L)
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        FileOutputStream(target).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                val pct = (copied * 100 / total).toInt().coerceAtMost(100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    main.post { onProgress(pct) }
                                }
                            }
                            out.flush()
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (target.length() < 10_000L) throw IOException("下载的文件不完整")
                main.post { onDone(target) }
            } catch (e: Exception) {
                main.post { onDone(null) }
            }
        }.start()
    }

    /**
     * Launches the system installer. Returns false when the "install unknown apps"
     * permission is missing — in that case the settings page has been opened and the
     * caller should ask the user to retry after enabling it.
     */
    fun install(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !ctx.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return false
        }
        val uri = Uri.parse("content://${ctx.packageName}.apkprovider/$APK_NAME")
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        return true
    }

    // ---------- helpers ----------

    private fun httpGetString(url: String, connectMs: Int, readMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = true
        }
        try {
            conn.connect()
            if (conn.responseCode !in 200..299) {
                throw IOException("HTTP ${conn.responseCode}")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun humanError(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "域名/IP 无法解析，请检查地址"
        is java.net.ConnectException -> "连接被拒绝，服务器未启动或端口不对"
        is java.net.SocketTimeoutException -> "连接超时，检查手机与服务器网络"
        is IOException -> e.message ?: "网络错误"
        is org.json.JSONException -> "返回内容不是有效的 update.json"
        else -> e.message ?: "未知错误"
    }
}
