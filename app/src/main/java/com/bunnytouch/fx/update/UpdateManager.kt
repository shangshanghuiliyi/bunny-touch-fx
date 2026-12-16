package com.bunnytouch.fx.update

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.bunnytouch.fx.BuildConfig
import com.bunnytouch.fx.R
import com.bunnytouch.fx.ui.MainActivity
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 远程版本信息模型
 */
data class RemoteUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val title: String,
    val changelog: String,
    val forceUpdate: Boolean,
    val apkUrls: List<String>,
    val webFallbackUrl: String,
    val webPasscode: String
)

/**
 * 国内免梯子多线路自动容灾 OTA 更新推送管理器
 *
 * 架构特性：
 * 1. 【多镜像并发竞速检查】：同时向 gh-proxy、Fastly CDN、TestingCF CDN、GCore CDN 与 GitHub 源站请求 `version.json`，
 *    自动选取返回成功的最高 `versionCode` 版本，单条线路被墙或缓存未刷新也不影响秒收推送；
 * 2. 【多线路自动切换下载 + PK 文件头校验】：下载 `.apk` 时按线路自动重试，并严格校验 ZIP/APK 魔数 `PK\x03\x04`，
 *    绝不会把错误网页当作安装包，下载完毕通过 `FileProvider` 一键拉起系统覆盖安装；
 * 3. 【后台快捷磁贴静默提醒】：即使用户只从华为平板控制中心开关小兔子而不打开主界面，发现新版也会发送温柔的通知栏提醒。
 */
object UpdateManager {

    private const val GITHUB_OWNER = "shangshanghuiliyi"
    private const val GITHUB_REPO = "bunny-touch-fx"
    private const val BRANCH = "main"

    private const val UPDATE_NOTIF_CHANNEL_ID = "bunny_ota_update_channel"
    private const val UPDATE_NOTIF_ID = 202688

    // 5 条独立国内免梯子镜像 + 官方直连兜底
    private fun buildVersionJsonUrls(): List<String> {
        val ts = System.currentTimeMillis() / 15000L
        val rawUrl = "https://raw.githubusercontent.com/$GITHUB_OWNER/$GITHUB_REPO/$BRANCH/version.json"
        return listOf(
            "https://gh-proxy.com/$rawUrl?t=$ts",
            "https://fastly.jsdelivr.net/gh/$GITHUB_OWNER/$GITHUB_REPO@$BRANCH/version.json?t=$ts",
            "https://testingcf.jsdelivr.net/gh/$GITHUB_OWNER/$GITHUB_REPO@$BRANCH/version.json?t=$ts",
            "https://gcore.jsdelivr.net/gh/$GITHUB_OWNER/$GITHUB_REPO@$BRANCH/version.json?t=$ts",
            "$rawUrl?t=$ts"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newCachedThreadPool()

    @Volatile
    private var ignoredVersionInSession: Int = -1

    @Volatile
    var pendingInstallApkFile: File? = null

    /**
     * 主界面检查更新（支持自动静默检查与手动点击“检查更新”按钮）
     */
    fun checkForUpdateInActivity(activity: Activity, manualTrigger: Boolean) {
        if (manualTrigger) {
            Toast.makeText(activity, "正在连接国内镜像检查新版本...", Toast.LENGTH_SHORT).show()
        }
        ioPool.execute {
            val bestInfo = fetchLatestVersionAcrossMirrors()
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (bestInfo == null) {
                    if (manualTrigger) {
                        Toast.makeText(activity, "暂时无法连接更新源，请检查 Wi-Fi 网络", Toast.LENGTH_SHORT).show()
                    }
                    return@post
                }

                if (bestInfo.versionCode > BuildConfig.VERSION_CODE) {
                    if (!manualTrigger && !bestInfo.forceUpdate && ignoredVersionInSession == bestInfo.versionCode) {
                        return@post
                    }
                    showUpdateDialog(activity, bestInfo)
                } else if (manualTrigger) {
                    Toast.makeText(
                        activity,
                        "当前已是最新版本 v${BuildConfig.VERSION_NAME} 🐰",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    /**
     * 前台服务启动时后台静默检查：如果朋友只用平板控制中心磁贴开关特效，也能在通知栏收到你的更新推送！
     */
    fun checkSilentlyFromService(context: Context) {
        val appCtx = context.applicationContext
        ioPool.execute {
            val info = fetchLatestVersionAcrossMirrors() ?: return@execute
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                mainHandler.post {
                    postUpdateAvailableNotification(appCtx, info)
                }
            }
        }
    }

    /**
     * 并发查询前 4 条高速镜像（若全失败再查兜底源），取合法 JSON 中 versionCode 最高的结果
     */
    private fun fetchLatestVersionAcrossMirrors(): RemoteUpdateInfo? {
        val urls = buildVersionJsonUrls()
        val futures = urls.map { url ->
            ioPool.submit<RemoteUpdateInfo?> {
                fetchAndParseSingleJson(url)
            }
        }

        var best: RemoteUpdateInfo? = null
        for (f in futures) {
            val item = try {
                f.get(8, TimeUnit.SECONDS)
            } catch (_: Throwable) {
                null
            }
            if (item != null && (best == null || item.versionCode > best.versionCode)) {
                best = item
            }
        }
        return best
    }

    private fun fetchAndParseSingleJson(urlStr: String): RemoteUpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5500
                readTimeout = 5500
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", "BunnyTouchFX/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseVersionJson(body)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun parseVersionJson(jsonText: String): RemoteUpdateInfo? {
        return try {
            val cleaned = jsonText.trim().removePrefix("\uFEFF")
            val obj = JSONObject(cleaned)
            val versionCode = obj.optInt("versionCode", -1)
            if (versionCode <= 0) return null
            val versionName = obj.optString("versionName", "1.0.0")
            val title = obj.optString("title", "🐰 发现兔兔点点新版本 v$versionName")
            val changelog = obj.optString("changelog", "优化了小兔子点击特效体验，快来一键升级吧~")
            val forceUpdate = obj.optBoolean("forceUpdate", false)

            val urls = mutableListOf<String>()
            val arr = obj.optJSONArray("apkUrls")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.startsWith("http")) urls.add(u)
                }
            }
            val singleUrl = obj.optString("apkUrl", "").trim()
            if (singleUrl.startsWith("http") && !urls.contains(singleUrl)) {
                urls.add(singleUrl)
            }

            RemoteUpdateInfo(
                versionCode = versionCode,
                versionName = versionName,
                title = title,
                changelog = changelog,
                forceUpdate = forceUpdate,
                apkUrls = urls,
                webFallbackUrl = obj.optString("webFallbackUrl", "").trim(),
                webPasscode = obj.optString("webPasscode", "").trim()
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun showUpdateDialog(activity: Activity, info: RemoteUpdateInfo) {
        val builder = AlertDialog.Builder(activity)
            .setTitle(info.title)
            .setMessage("最新版本：v${info.versionName}\n\n${info.changelog}")
            .setCancelable(!info.forceUpdate)

        if (info.apkUrls.isNotEmpty()) {
            builder.setPositiveButton("立即一键更新") { _, _ ->
                startMultiMirrorDownload(activity, info)
            }
            if (info.webFallbackUrl.startsWith("http")) {
                builder.setNeutralButton("备用网页下载") { _, _ ->
                    openWebFallback(activity, info)
                }
            }
        } else if (info.webFallbackUrl.startsWith("http")) {
            builder.setPositiveButton("前往下载新版") { _, _ ->
                openWebFallback(activity, info)
            }
        }

        if (!info.forceUpdate) {
            builder.setNegativeButton("稍后再说") { _, _ ->
                ignoredVersionInSession = info.versionCode
            }
        }

        builder.show()
    }

    private fun startMultiMirrorDownload(activity: Activity, info: RemoteUpdateInfo) {
        val density = activity.resources.displayMetrics.density
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (22 * density).toInt()
            setPadding(pad, (16 * density).toInt(), pad, (12 * density).toInt())
        }
        val statusTv = TextView(activity).apply {
            text = "正在连接国内高速加速线路..."
            textSize = 14f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        container.addView(statusTv)
        container.addView(progressBar)

        var cancelled = false
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("正在下载 v${info.versionName} 更新包")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消") { dlg, _ ->
                cancelled = true
                dlg.dismiss()
            }
            .create()
        progressDialog.show()

        ioPool.execute {
            val otaDir = File(activity.cacheDir, "ota").apply { mkdirs() }
            val targetFile = File(otaDir, "bunny-touch-fx-v${info.versionCode}.apk")
            var downloadedOk = false

            for ((index, urlStr) in info.apkUrls.withIndex()) {
                if (cancelled) return@execute
                val routeNum = index + 1
                val totalRoutes = info.apkUrls.size
                mainHandler.post {
                    statusTv.text = "正在通过加速线路 ($routeNum/$totalRoutes) 下载..."
                    progressBar.isIndeterminate = true
                }

                val ok = downloadAndVerifyApk(urlStr, targetFile, { percent ->
                    mainHandler.post {
                        if (percent >= 0) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            statusTv.text = "正在高速下载 ($percent%) · 线路 $routeNum/$totalRoutes"
                        }
                    }
                }, { cancelled })

                if (ok) {
                    downloadedOk = true
                    break
                }
            }

            mainHandler.post {
                if (cancelled || activity.isFinishing || activity.isDestroyed) return@post
                runCatching { progressDialog.dismiss() }

                if (downloadedOk && targetFile.exists()) {
                    installApk(activity, targetFile)
                } else if (info.webFallbackUrl.startsWith("http")) {
                    Toast.makeText(activity, "直连线路繁忙，已为你切换至备用浏览器下载", Toast.LENGTH_LONG).show()
                    openWebFallback(activity, info)
                } else {
                    Toast.makeText(activity, "下载更新包失败，请稍后重试", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * 下载单个 URL 并严格校验 APK (ZIP) 文件魔数 `PK\x03\x04`，防止被网关错误 HTML 页面冒充
     */
    private fun downloadAndVerifyApk(
        urlStr: String,
        destFile: File,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean {
        var conn: HttpURLConnection? = null
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "BunnyTouchFX/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return false
            val totalLen = conn.contentLengthLong

            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        if (isCancelled()) return false
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalLen > 0) {
                            val pct = ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) {
                                lastPercent = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            // 校验文件大小（至少 200KB）及 ZIP/APK 文件头 0x50 0x4B 0x03 0x04 ("PK\003\004")
            if (tempFile.length() < 200 * 1024) return false
            val header = ByteArray(4)
            val readHeader = tempFile.inputStream().use { it.read(header) }
            val isValidZip = readHeader == 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
            if (!isValidZip) return false

            if (destFile.exists()) destFile.delete()
            tempFile.renameTo(destFile)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { tempFile.delete() }
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 拉起 Android / HarmonyOS 系统安装器直接覆盖安装（同签名覆盖保留全部悬浮窗与 Shizuku 权限）
     */
    fun installApk(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                pendingInstallApkFile = apkFile
                Toast.makeText(
                    activity,
                    "请先开启“允许安装更新应用”开关，返回后将自动开始安装",
                    Toast.LENGTH_LONG
                ).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(intent)
                return
            }
        }

        pendingInstallApkFile = null
        val apkUri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(installIntent)
    }

    private fun openWebFallback(context: Context, info: RemoteUpdateInfo) {
        if (info.webPasscode.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("提取码", info.webPasscode))
            Toast.makeText(context, "已自动复制网盘提取码：${info.webPasscode}", Toast.LENGTH_LONG).show()
        }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(info.webFallbackUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    private fun postUpdateAvailableNotification(context: Context, info: RemoteUpdateInfo) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                UPDATE_NOTIF_CHANNEL_ID,
                "兔兔点点版本更新提醒",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            context,
            301,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, UPDATE_NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_bunny)
            .setContentTitle(info.title)
            .setContentText(info.changelog.lineSequence().firstOrNull() ?: "点击打开兔兔点点一键升级")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setColor(0xFFFF7EA5.toInt())
            .build()

        nm.notify(UPDATE_NOTIF_ID, notif)
    }
}
