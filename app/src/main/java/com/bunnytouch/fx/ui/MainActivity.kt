package com.bunnytouch.fx.ui

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bunnytouch.fx.BuildConfig
import com.bunnytouch.fx.R
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.config.EffectSettings
import com.bunnytouch.fx.databinding.ActivityMainBinding
import com.bunnytouch.fx.service.BunnyOverlayService
import com.bunnytouch.fx.update.UpdateManager
import rikka.shizuku.Shizuku
import kotlin.math.roundToInt

/**
 * 粉色系主界面：
 * 1. 悬浮窗权限 & Shizuku 运行状态实时卡片与一键跳转授权；
 * 2. 中央大开关 + 运行时一键“打字防窥暂停”按钮；
 * 3. 免权限多指点击 & 滑动测试区（打开 App 即可立即体验粉色小兔子动画）；
 * 4. 大小、透明度、动画时长滑块及拖尾/高对比外圈实时调节；
 * 5. 华为平板 2 步点击自动校准与手动轴向微调开关。
 */
class MainActivity : AppCompatActivity(), BunnyPrefs.StateObserver {

    companion object {
        private const val REQUEST_CODE_SHIZUKU = 1001
        private const val REQUEST_CODE_NOTIFICATIONS = 1002
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }

    private lateinit var binding: ActivityMainBinding
    private var currentSettings: EffectSettings = EffectSettings()
    private var suppressUiEvents = false
    private var shouldCheckUpdateOnOpen = true
    private var jumpingToPermissionScreen = false
    private var isWelcomeDialogShowing = false

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                runOnUiThread {
                    refreshPermissionCards()
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        Toast.makeText(this, "Shizuku 授权成功！可以开启小兔子特效啦 🐰", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "未授予 Shizuku 权限，请在弹窗中点击允许", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshPermissionCards() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshPermissionCards() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentSettings = BunnyPrefs.load(this)

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        BunnyPrefs.addObserver(this)

        setupPreviewArea()
        setupButtons()
        setupControlsFromSettings(currentSettings)
        bindSettingControlListeners()
        requestNotificationPermissionIfNeeded()

        binding.tvHeaderSubtitle.text = "v${BuildConfig.VERSION_NAME} · 华为平板 HarmonyOS 4.x 专版"
    }

    override fun onStart() {
        super.onStart()
        // 新用户首次打开先展示专属欢迎弹窗（关闭后永久不再显示），再进行远程更新检查
        if (!BunnyPrefs.hasShownWelcome(this)) {
            showFirstTimeWelcomeDialog()
        } else if (shouldCheckUpdateOnOpen && UpdateManager.pendingInstallApkFile == null) {
            shouldCheckUpdateOnOpen = false
            UpdateManager.checkForUpdateInActivity(this, manualTrigger = false)
        }
        jumpingToPermissionScreen = false
    }

    private fun showFirstTimeWelcomeDialog() {
        if (isWelcomeDialogShowing || isFinishing || isDestroyed) return
        isWelcomeDialogShowing = true

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_welcome, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)

        val screenW = resources.displayMetrics.widthPixels
        val maxDialogW = (440 * resources.displayMetrics.density).toInt()
        val targetW = (screenW * 0.86f).toInt().coerceAtMost(maxDialogW)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        dialog.setOnDismissListener {
            isWelcomeDialogShowing = false
            BunnyPrefs.markWelcomeShown(this)
            if (shouldCheckUpdateOnOpen && UpdateManager.pendingInstallApkFile == null) {
                shouldCheckUpdateOnOpen = false
                UpdateManager.checkForUpdateInActivity(this, manualTrigger = false)
            }
        }

        view.findViewById<View>(R.id.btnWelcomeClose).setOnClickListener {
            BunnyPrefs.markWelcomeShown(this)
            dialog.dismiss()
        }

        dialog.show()
    }

    override fun onStop() {
        super.onStop()
        // 退到后台后重新置位，确保点“关闭”后下次再次打开应用依然会弹出提醒（点“关闭且不再提示”则由版本号过滤）
        if (!jumpingToPermissionScreen && !isChangingConfigurations) {
            shouldCheckUpdateOnOpen = true
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionCards()
        renderRunningState(
            running = BunnyPrefs.isServiceRunning,
            paused = BunnyPrefs.isPrivacyPaused,
            deviceInfo = BunnyPrefs.detectedDeviceSummary
        )
        // 若用户刚从“允许安装未知应用”开关返回，自动继续安装已下载好的更新包
        val pendingApk = UpdateManager.pendingInstallApkFile
        if (pendingApk != null && pendingApk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                UpdateManager.installApk(this, pendingApk)
            }
        }
    }

    override fun onDestroy() {
        BunnyPrefs.removeObserver(this)
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        super.onDestroy()
    }

    private fun setupPreviewArea() {
        binding.previewEffectView.apply {
            interactivePreview = true
            effectSettings = currentSettings
            onPreviewTapListener = {
                binding.tvPreviewWatermark.animate()
                    .alpha(0.32f)
                    .setDuration(220)
                    .start()
            }
        }
    }

    private fun setupButtons() {
        // 0. 顶部手动检查远程更新按钮
        binding.btnCheckUpdate.setOnClickListener {
            UpdateManager.checkForUpdateInActivity(this, manualTrigger = true)
        }

        // 0b. 主题一键切换按钮（双款露思盲盒交替 / 双丸子Wink / 紫兔帽ROSY / 粉色小兔子）
        fun selectTheme(style: String) {
            val updated = currentSettings.copy(themeStyle = style)
            saveAndSyncSettings(updated)
            applyThemePalette(updated.themeStyle)
            binding.previewEffectView.triggerTapLocal(
                binding.previewEffectView.width * 0.5f,
                binding.previewEffectView.height * 0.55f
            )
        }
        binding.btnThemePurpleLusi.setOnClickListener { selectTheme(BunnyPrefs.THEME_PURPLE_LUSI) }
        binding.btnThemeLusiWink.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_WINK) }
        binding.btnThemeLusiHood.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_HOOD) }
        binding.btnThemePinkBunny.setOnClickListener { selectTheme(BunnyPrefs.THEME_PINK_BUNNY) }

        // 1. 悬浮窗权限跳转按钮
        binding.btnGrantOverlay.setOnClickListener {
            openOverlayPermissionSettings()
        }

        // 2. Shizuku 授权或打开 Shizuku 应用按钮
        binding.btnGrantShizuku.setOnClickListener {
            handleShizukuActionClick()
        }

        // 3. 中央开启/关闭大按钮
        binding.btnToggleMaster.setOnClickListener {
            if (BunnyPrefs.isServiceRunning) {
                BunnyOverlayService.stop(this)
            } else {
                tryStartBunnyEffect()
            }
        }

        // 4. 快捷防窥暂停/恢复按钮
        binding.btnQuickPause.setOnClickListener {
            if (BunnyPrefs.isServiceRunning) {
                BunnyOverlayService.togglePause(this)
            }
        }

        // 5. 华为平板 2 步傻瓜式自动校准
        binding.btnAutoCalibrate.setOnClickListener {
            if (!BunnyPrefs.isServiceRunning) {
                Toast.makeText(
                    this,
                    "请先点击上方【开启小兔子特效】，再进行 2 步点击自动校准哦 🎯",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            CalibrationDialog(this) {
                currentSettings = BunnyPrefs.load(this)
                setupControlsFromSettings(currentSettings)
            }.show()
        }

        // 6. 重置坐标校准参数为默认
        binding.btnResetCalibration.setOnClickListener {
            val reset = currentSettings.copy(
                autoAlignAspect = true,
                swapXY = false,
                invertX = false,
                invertY = false
            )
            saveAndSyncSettings(reset)
            setupControlsFromSettings(reset)
            Toast.makeText(this, "已恢复默认自动横竖屏映射参数", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupControlsFromSettings(s: EffectSettings) {
        suppressUiEvents = true
        try {
            val snappedSize = ((s.sizeScale * 20f).roundToInt() / 20f).coerceIn(0.65f, 1.75f)
            val snappedOpacity = ((s.opacity * 50f).roundToInt() / 50f).coerceIn(0.30f, 1.00f)
            val snappedDuration = (((s.durationMs - 450) / 30.0).roundToInt() * 30 + 450).coerceIn(450, 1170)

            binding.sliderSize.value = snappedSize
            binding.sliderOpacity.value = snappedOpacity
            binding.sliderDuration.value = snappedDuration.toFloat()

            binding.switchTrail.isChecked = s.trailEnabled
            binding.switchHighContrast.isChecked = s.highContrastHalo
            binding.switchAutoAlign.isChecked = s.autoAlignAspect
            binding.switchSwapXY.isChecked = s.swapXY
            binding.switchInvertX.isChecked = s.invertX
            binding.switchInvertY.isChecked = s.invertY

            updateSliderLabels(snappedSize, snappedOpacity, snappedDuration)
            binding.previewEffectView.effectSettings = s
            applyThemePalette(s.themeStyle)
        } finally {
            suppressUiEvents = false
        }
    }

    /**
     * 根据当前选中的特效主题，动态切换全局紫色（可露丽香芋紫）与粉色（马卡龙粉）界面视觉风格
     */
    private fun applyThemePalette(themeStyle: String) {
        val isPurple = BunnyPrefs.isPurpleTheme(themeStyle)
        val primaryColor = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_primary else R.color.pink_primary
        )
        val darkColor = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_primary_dark else R.color.pink_primary_dark
        )
        val softColor = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_soft_fill else R.color.pink_soft_fill
        )
        val pageBg = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_bg_page else R.color.pink_bg_page
        )
        val mutedText = ContextCompat.getColor(this, R.color.text_secondary)
        val white = ContextCompat.getColor(this, R.color.white)

        window.statusBarColor = pageBg
        binding.rootScrollView.setBackgroundColor(pageBg)

        val themeButtons = listOf(
            binding.btnThemePurpleLusi to BunnyPrefs.THEME_PURPLE_LUSI,
            binding.btnThemeLusiWink to BunnyPrefs.THEME_LUSI_WINK,
            binding.btnThemeLusiHood to BunnyPrefs.THEME_LUSI_HOOD,
            binding.btnThemePinkBunny to BunnyPrefs.THEME_PINK_BUNNY
        )
        for ((btn, key) in themeButtons) {
            if (key == themeStyle) {
                btn.backgroundTintList = ColorStateList.valueOf(primaryColor)
                btn.setTextColor(white)
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.setTextColor(mutedText)
            }
        }

        if (isPurple) {
            binding.tvPreviewWatermark.text = "💜 在此区域用单指、多指点击或按住滑动\n立刻预览Q版露思贴纸 + 可露丽小蛋糕/胖紫星粒子"
        } else {
            binding.tvPreviewWatermark.text = "🐰 在此区域用单指、多指点击或按住滑动\n立刻预览粉色小兔子 + 星星爱心特效"
        }
        binding.tvPreviewWatermark.setTextColor(primaryColor)

        val primaryTint = ColorStateList.valueOf(primaryColor)
        val softTint = ColorStateList.valueOf(softColor)
        binding.btnGrantOverlay.backgroundTintList = primaryTint
        binding.btnGrantShizuku.backgroundTintList = primaryTint
        binding.btnAutoCalibrate.backgroundTintList = primaryTint
        binding.btnCheckUpdate.setTextColor(darkColor)

        for (slider in listOf(binding.sliderSize, binding.sliderOpacity, binding.sliderDuration)) {
            slider.thumbTintList = primaryTint
            slider.trackActiveTintList = primaryTint
            slider.trackInactiveTintList = softTint
        }
        binding.tvSizeValue.setTextColor(darkColor)
        binding.tvOpacityValue.setTextColor(darkColor)
        binding.tvDurationValue.setTextColor(darkColor)

        renderRunningState(
            running = BunnyPrefs.isServiceRunning,
            paused = BunnyPrefs.isPrivacyPaused,
            deviceInfo = BunnyPrefs.detectedDeviceSummary
        )
    }

    private fun bindSettingControlListeners() {
        binding.sliderSize.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(sizeScale = value)
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.sliderOpacity.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(opacity = value)
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.sliderDuration.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(durationMs = value.roundToInt())
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.switchTrail.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(trailEnabled = checked))
        }
        binding.switchHighContrast.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(highContrastHalo = checked))
        }
        binding.switchAutoAlign.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(autoAlignAspect = checked))
        }
        binding.switchSwapXY.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(swapXY = checked))
        }
        binding.switchInvertX.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(invertX = checked))
        }
        binding.switchInvertY.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(invertY = checked))
        }
    }

    private fun saveAndSyncSettings(updated: EffectSettings) {
        currentSettings = updated
        binding.previewEffectView.effectSettings = updated
        BunnyPrefs.save(this, updated)
    }

    private fun updateSliderLabels(size: Float, opacity: Float, durationMs: Int) {
        val sizeDesc = when {
            size < 0.85f -> "小"
            size < 1.20f -> "中"
            size < 1.50f -> "大"
            else -> "超大"
        }
        binding.tvSizeValue.text = String.format("%s (%.2fx)", sizeDesc, size)
        binding.tvOpacityValue.text = "${(opacity * 100).roundToInt()}%"
        binding.tvDurationValue.text = "$durationMs ms"
    }

    private fun refreshPermissionCards() {
        // 1. 悬浮窗状态
        val overlayGranted = Settings.canDrawOverlays(this)
        if (overlayGranted) {
            binding.tvOverlayStatus.text = "已授权 · 支持全屏透明零触摸拦截覆盖"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
            binding.btnGrantOverlay.text = "已开启"
            binding.btnGrantOverlay.isEnabled = false
            binding.btnGrantOverlay.alpha = 0.65f
        } else {
            binding.tvOverlayStatus.text = "未开启 · 点击右侧按钮找到“兔兔点点特效”打开开关"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantOverlay.text = "去开启"
            binding.btnGrantOverlay.isEnabled = true
            binding.btnGrantOverlay.alpha = 1f
        }

        // 2. Shizuku 状态
        val shizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!shizukuRunning) {
            val installed = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null
            binding.tvShizukuStatus.text = if (installed) {
                "Shizuku 已安装但未启动 · 点击右侧打开并启动无线调试服务"
            } else {
                "未检测到 Shizuku 运行 · 请先安装并启动 Shizuku 应用"
            }
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantShizuku.text = if (installed) "打开 Shizuku" else "未启动"
            binding.btnGrantShizuku.isEnabled = true
            binding.btnGrantShizuku.alpha = 1f
            return
        }

        val shizukuGranted = try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (shizukuGranted) {
            val uidDesc = if (Shizuku.getUid() == 0) "Root (UID 0)" else "ADB Shell (UID 2000)"
            binding.tvShizukuStatus.text = "已就绪并授权 · $uidDesc"
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
            binding.btnGrantShizuku.text = "已授权"
            binding.btnGrantShizuku.isEnabled = false
            binding.btnGrantShizuku.alpha = 0.65f
        } else {
            binding.tvShizukuStatus.text = "Shizuku 正在运行 · 点击右侧按钮一键授予权限"
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantShizuku.text = "一键授权"
            binding.btnGrantShizuku.isEnabled = true
            binding.btnGrantShizuku.alpha = 1f
        }
    }

    private fun openOverlayPermissionSettings() {
        jumpingToPermissionScreen = true
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun handleShizukuActionClick() {
        val running = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!running) {
            val launchIntent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Toast.makeText(
                    this,
                    "请先在平板上安装 Shizuku 应用并通过“开发者选项 -> 无线调试”启动",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        if (Shizuku.isPreV11()) {
            Toast.makeText(this, "Shizuku 版本过旧，请升级至最新版 Shizuku", Toast.LENGTH_LONG).show()
            return
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
        }
    }

    private fun tryStartBunnyEffect() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先完成第 ① 步：开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            openOverlayPermissionSettings()
            return
        }

        val shizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!shizukuRunning) {
            Toast.makeText(this, "请先完成第 ② 步：启动 Shizuku 服务", Toast.LENGTH_SHORT).show()
            handleShizukuActionClick()
            return
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "请在弹出的窗口中允许 Shizuku 授权", Toast.LENGTH_SHORT).show()
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            return
        }

        BunnyOverlayService.start(this)
    }

    private fun renderRunningState(running: Boolean, paused: Boolean, deviceInfo: String) {
        val isPurple = BunnyPrefs.isPurpleTheme(currentSettings.themeStyle)
        val activeColor = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_primary else R.color.pink_primary
        )
        val runningColor = ContextCompat.getColor(
            this,
            if (isPurple) R.color.purple_primary_dark else R.color.pink_primary_dark
        )
        val themeName = if (isPurple) "紫韵Q版露思特效" else "粉色小兔子特效"

        if (running) {
            binding.btnToggleMaster.text = "关闭$themeName（运行中）"
            binding.btnToggleMaster.backgroundTintList = ColorStateList.valueOf(runningColor)
            binding.btnQuickPause.visibility = View.VISIBLE
            binding.btnQuickPause.setTextColor(runningColor)
            binding.btnQuickPause.text = if (paused) {
                "✨ 恢复显示$themeName（当前防窥暂停中）"
            } else {
                "🙈 临时暂停显示（切出游戏打字/输密码防窥）"
            }
            binding.tvRunningDeviceHint.text = if (deviceInfo.isNotBlank()) {
                "已连接触控硬件：$deviceInfo"
            } else {
                "全屏穿透运行中 · 可在通知栏或下拉控制中心随时关闭"
            }
        } else {
            binding.btnToggleMaster.text = "开启$themeName"
            binding.btnToggleMaster.backgroundTintList = ColorStateList.valueOf(activeColor)
            binding.btnQuickPause.visibility = View.GONE
            binding.tvRunningDeviceHint.text = "开启后可在通知栏或右上角下拉控制中心随时关闭/暂停"
        }
    }

    override fun onServiceStateChanged(running: Boolean, paused: Boolean, deviceInfo: String) {
        runOnUiThread {
            renderRunningState(running, paused, deviceInfo)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_CODE_NOTIFICATIONS
                )
            }
        }
    }
}
