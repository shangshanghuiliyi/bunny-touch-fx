package com.bunnytouch.fx.update

import android.app.Activity
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.bunnytouch.fx.BuildConfig
import com.bunnytouch.fx.R
import com.bunnytouch.fx.config.BunnyPrefs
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
 * 冰南南南南专属版 · 国内多镜像远程更新推送管理器
 *
 * 交互逻辑：
 * 1. 每次用户从桌面/后台打开应用时自动通过国内 4 大免梯子镜像并发检查更新；
 * 2. 发现更高 `versionCode` 时弹出专属粉色卡片弹窗，文案固定为：
 *    “亲爱的冰南南南南，您的专属点击特效软件收到了一条新更新，更新内容为：xxxxxx”
 * 3. 提供三个选择：
 *    - 【立即更新】：应用内进度条下载并自动拉起系统覆盖安装；
 *    - 【关闭】：仅关闭本次弹窗，下次重新打开应用仍会温馨提醒；
 *    - 【关闭且不再提示】：持久化记录当前 `versionCode`，当前版本不再自动弹窗，但当你发布下一个更高版本时会自动恢复弹窗；
 *      （点击主界面右上角“检查更新”按钮则无论是否点过“不再提示”都会正常弹出）。
 */
object UpdateManager {

    private const val GITHUB_OWNER = "shangshanghuiliyi"
    private const val GITHUB_REPO = "bunny-touch-fx"
    private const val BRANCH = "main"

    private const val UPDATE_NOTIF_CHANNEL_ID = "bunny_ota_update_channel"
    private const val UPDATE_NOTIF_ID = 202688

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

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ioPool = Executors.newCachedThreadPool()

    @Volatile
    private var isDialogCurrentlyShowing: Boolean = false

    @Volatile
    var pendingInstallApkFile: File? = null

    /**
     * 生成专属更新提示正文
     */
    fun buildPersonalizedMessage(changelog: String): String {
        val cleanLog = changelog.trim().ifBlank { "优化了小兔子点击特效体验~" }
        return if (cleanLog.contains('\n')) {
            "亲爱的冰南南南南，您的专属点击特效软件收到了一条新更新，更新内容为：\n$cleanLog"
        } else {
            "亲爱的冰南南南南，您的专属点击特效软件收到了一条新更新，更新内容为：$cleanLog"
        }
    }

    /**
     * 主界面检查更新（每次用户打开应用时自动调用，也可点右上角按钮手动触发）
     */
    fun checkForUpdateInActivity(activity: Activity, manualTrigger: Boolean) {
        if (isDialogCurrentlyShowing && !manualTrigger) return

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
                    val permanentlyIgnoredVersion = BunnyPrefs.getIgnoredUpdateVersion(activity)
                    if (!manualTrigger && !bestInfo.forceUpdate && permanentlyIgnoredVersion >= bestInfo.versionCode) {
                        return@post
                    }
                    showPersonalizedUpdateDialog(activity, bestInfo)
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
     * 前台服务启动时后台静默检查（未点过“不再提示”时发送通知栏温馨提醒）
     */
    fun checkSilentlyFromService(context: Context) {
        val appCtx = context.applicationContext
        ioPool.execute {
            val info = fetchLatestVersionAcrossMirrors() ?: return@execute
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                val ignoredVersion = BunnyPrefs.getIgnoredUpdateVersion(appCtx)
                if (!info.forceUpdate && ignoredVersion >= info.versionCode) return@execute
                mainHandler.post {
                    postUpdateAvailableNotification(appCtx, info)
                }
            }
        }
    }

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
            val title = obj.optString("title", "💌 专属新版本更新提醒")
            val changelog = obj.optString("changelog", "优化了小兔子点击特效体验~")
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

    /**
     * 展示粉色圆角专属更新卡片弹窗（立即更新 / 关闭 / 关闭且不再提示）
     */
    private fun showPersonalizedUpdateDialog(activity: Activity, info: RemoteUpdateInfo) {
        if (isDialogCurrentlyShowing) return
        isDialogCurrentlyShowing = true

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val rootView = LayoutInflater.from(activity).inflate(R.layout.dialog_update_push, null)
        dialog.setContentView(rootView)
        dialog.setCancelable(!info.forceUpdate)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            isDialogCurrentlyShowing = false
        }

        val screenW = activity.resources.displayMetrics.widthPixels
        val maxDialogW = (460 * activity.resources.displayMetrics.density).toInt()
        val targetW = (screenW * 0.88f).toInt().coerceAtMost(maxDialogW)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val tvTitle = rootView.findViewById<TextView>(R.id.tvUpdateTitle)
        val tvBadge = rootView.findViewById<TextView>(R.id.tvUpdateVersionBadge)
        val tvMessage = rootView.findViewById<TextView>(R.id.tvUpdateMessage)
        val btnUpdateNow = rootView.findViewById<View>(R.id.btnUpdateNow)
        val btnWebFallback = rootView.findViewById<View>(R.id.btnUpdateWebFallback)
        val layoutDismiss = rootView.findViewById<View>(R.id.layoutDismissButtons)
        val btnClose = rootView.findViewById<View>(R.id.btnUpdateClose)
        val btnDontRemind = rootView.findViewById<View>(R.id.btnUpdateDontRemind)

        tvTitle.text = info.title.ifBlank { "💌 专属新版本更新提醒" }
        tvBadge.text = "新版本 v${info.versionName}"
        tvMessage.text = buildPersonalizedMessage(info.changelog)

        // 1. 立即更新
        btnUpdateNow.setOnClickListener {
            dialog.dismiss()
            if (info.apkUrls.isNotEmpty()) {
                startMultiMirrorDownload(activity, info)
            } else if (info.webFallbackUrl.startsWith("http")) {
                openWebFallback(activity, info)
            } else {
                Toast.makeText(activity, "暂未配置更新包下载链接", Toast.LENGTH_SHORT).show()
            }
        }

        // 备用网页下载链接（可选）
        if (info.apkUrls.isNotEmpty() && info.webFallbackUrl.startsWith("http")) {
            btnWebFallback.visibility = View.VISIBLE
            btnWebFallback.setOnClickListener {
                dialog.dismiss()
                openWebFallback(activity, info)
            }
        } else {
            btnWebFallback.visibility = View.GONE
        }

        if (info.forceUpdate) {
            layoutDismiss.visibility = View.GONE
        } else {
            layoutDismiss.visibility = View.VISIBLE
            // 2. 关闭（仅关闭本次，下次重新打开 App 还会弹出提醒）
            btnClose.setOnClickListener {
                dialog.dismiss()
            }
            // 3. 关闭且不再提示（当前版本不再自动弹窗，直到发布下一个新版本）
            btnDontRemind.setOnClickListener {
                BunnyPrefs.setIgnoredUpdateVersion(activity, info.versionCode)
                dialog.dismiss()
                Toast.makeText(activity, "已忽略当前版本提醒，下次有新版本时再通知你~", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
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
        isDialogCurrentlyShowing = true
        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("正在下载 v${info.versionName} 更新包")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("取消") { dlg, _ ->
                cancelled = true
                dlg.dismiss()
            }
            .create()
        progressDialog.setOnDismissListener {
            isDialogCurrentlyShowing = false
        }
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
                "兔兔点点专属更新提醒",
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

        val fullMsg = buildPersonalizedMessage(info.changelog)
        val notif = NotificationCompat.Builder(context, UPDATE_NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_bunny)
            .setContentTitle("💌 冰南南南南的专属更新 (v${info.versionName})")
            .setContentText(fullMsg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullMsg))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setColor(0xFFFF7EA5.toInt())
            .build()

        nm.notify(UPDATE_NOTIF_ID, notif)
    }
}
