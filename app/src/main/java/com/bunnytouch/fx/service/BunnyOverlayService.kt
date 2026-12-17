package com.bunnytouch.fx.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.bunnytouch.fx.BuildConfig
import com.bunnytouch.fx.R
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.config.EffectSettings
import com.bunnytouch.fx.config.RawTouchSample
import com.bunnytouch.fx.overlay.BunnyEffectView
import com.bunnytouch.fx.shizuku.ITouchEventListener
import com.bunnytouch.fx.shizuku.ITouchMonitorService
import com.bunnytouch.fx.shizuku.TouchMonitorUserService
import com.bunnytouch.fx.touch.CalibrationParams
import com.bunnytouch.fx.touch.CoordinateMapper
import com.bunnytouch.fx.touch.ParsedTouchEvent
import com.bunnytouch.fx.ui.MainActivity
import com.bunnytouch.fx.update.UpdateManager
import rikka.shizuku.Shizuku

/**
 * 核心前台服务：
 * 1. 创建全屏透明、100% 不拦截任何单指/多指触摸的 `TYPE_APPLICATION_OVERLAY` 悬浮窗（不设 FLAG_SECURE，确保腾讯会议清晰录制）；
 * 2. 绑定 Shizuku `TouchMonitorUserService` 运行后台 `getevent` 监听底层触控屏与手写笔事件；
 * 3. 实时监听华为平板 `Display.rotation`（0°/90°/180°/270°）与真实物理分辨率变化，精准映射指尖坐标；
 * 4. 提供通知栏常驻控制：支持一键“暂停防窥（切出游戏输密码/回微信不暴露落点）”与“停止特效（彻底销毁 getevent 进程零残留）”。
 */
class BunnyOverlayService : Service(), BunnyPrefs.StateObserver {

    companion object {
        private const val TAG = "BunnyOverlayService"
        private const val CHANNEL_ID = "bunny_touch_fx_channel"
        private const val NOTIFICATION_ID = 202601

        const val ACTION_START = "com.bunnytouch.fx.action.START"
        const val ACTION_STOP = "com.bunnytouch.fx.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.bunnytouch.fx.action.TOGGLE_PAUSE"

        fun start(context: Context) {
            val intent = Intent(context, BunnyOverlayService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, BunnyOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, BunnyOverlayService::class.java).apply {
                action = ACTION_TOGGLE_PAUSE
            }
            context.startService(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private var overlayView: BunnyEffectView? = null

    @Volatile
    private var screenWidthPx: Int = 1920

    @Volatile
    private var screenHeightPx: Int = 1200

    @Volatile
    private var currentRotation: Int = Surface.ROTATION_0

    @Volatile
    private var currentSettings: EffectSettings = EffectSettings()

    @Volatile
    private var calibrationParams: CalibrationParams = CalibrationParams()

    private var remoteMonitorService: ITouchMonitorService? = null
    private var userServiceBound = false
    private var isShuttingDown = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, TouchMonitorUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("touch_getevent")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                refreshDisplayMetrics()
            }
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.post {
            Toast.makeText(this, "Shizuku 服务已断开，小兔子特效自动停止", Toast.LENGTH_SHORT).show()
            shutdownCompletely()
        }
    }

    /**
     * 来自 Shizuku UserService 的异步触控事件回调（运行在 Binder 线程池）
     */
    private val touchEventListener = object : ITouchEventListener.Stub() {
        override fun onRawTouchEvent(
            action: Int,
            slot: Int,
            rawX: Int,
            rawY: Int,
            minX: Int,
            maxX: Int,
            minY: Int,
            maxY: Int
        ) {
            val spanX = (maxX - minX).coerceAtLeast(1)
            val spanY = (maxY - minY).coerceAtLeast(1)

            // 记录最近一次按下采样，供主界面“2步傻瓜式自动校准”实时比对
            if (action == ParsedTouchEvent.ACTION_DOWN) {
                BunnyPrefs.latestRawDownSample = RawTouchSample(
                    normX = ((rawX - minX).toFloat() / spanX.toFloat()).coerceIn(0f, 1f),
                    normY = ((rawY - minY).toFloat() / spanY.toFloat()).coerceIn(0f, 1f),
                    rawWidth = spanX,
                    rawHeight = spanY,
                    timestampMs = SystemClock.uptimeMillis()
                )
            }

            // 防窥暂停状态下，不绘制任何屏幕特效（防止直播切出游戏打字回微信/输密码暴露按键位置）
            if (BunnyPrefs.isPrivacyPaused) return

            val mapped = CoordinateMapper.mapToScreen(
                rawX = rawX,
                rawY = rawY,
                minX = minX,
                maxX = maxX,
                minY = minY,
                maxY = maxY,
                screenWidth = screenWidthPx,
                screenHeight = screenHeightPx,
                displayRotation = currentRotation,
                calibration = calibrationParams
            )

            mainHandler.post {
                val view = overlayView ?: return@post
                when (action) {
                    ParsedTouchEvent.ACTION_DOWN -> view.triggerTapAtScreen(slot, mapped.x, mapped.y)
                    ParsedTouchEvent.ACTION_MOVE -> view.triggerMoveAtScreen(slot, mapped.x, mapped.y)
                    ParsedTouchEvent.ACTION_UP -> view.triggerUp(slot)
                }
            }
        }

        override fun onDeviceDetected(summary: String?) {
            val info = summary ?: ""
            mainHandler.post {
                BunnyPrefs.updateServiceState(
                    running = true,
                    paused = BunnyPrefs.isPrivacyPaused,
                    deviceInfo = info
                )
                updateForegroundNotification()
            }
        }

        override fun onError(message: String?) {
            val errMsg = message ?: "未知 getevent 错误"
            Log.e(TAG, "TouchMonitorUserService error: $errMsg")
            mainHandler.post {
                Toast.makeText(this@BunnyOverlayService, errMsg, Toast.LENGTH_LONG).show()
                BunnyPrefs.updateServiceState(
                    running = true,
                    paused = BunnyPrefs.isPrivacyPaused,
                    deviceInfo = "错误: $errMsg"
                )
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (isShuttingDown || binder == null || !binder.pingBinder()) return
            val service = ITouchMonitorService.Stub.asInterface(binder)
            remoteMonitorService = service
            userServiceBound = true
            try {
                service.startMonitoring(touchEventListener)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to call startMonitoring", t)
                Toast.makeText(
                    this@BunnyOverlayService,
                    "连接 Shizuku 触控服务失败: ${t.message}",
                    Toast.LENGTH_LONG
                ).show()
                shutdownCompletely()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteMonitorService = null
            userServiceBound = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val visualContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && defaultDisplay != null) {
            createDisplayContext(defaultDisplay)
        } else {
            this
        }
        windowManager = visualContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        applySettings(BunnyPrefs.load(this))
        BunnyPrefs.addObserver(this)
        displayManager.registerDisplayListener(displayListener, mainHandler)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownCompletely()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (BunnyPrefs.isServiceRunning) {
                    val newPaused = !BunnyPrefs.isPrivacyPaused
                    if (newPaused) {
                        overlayView?.clearAllEffects()
                    }
                    BunnyPrefs.updateServiceState(
                        running = true,
                        paused = newPaused,
                        deviceInfo = BunnyPrefs.detectedDeviceSummary
                    )
                    updateForegroundNotification()
                    requestTileRefresh()
                    val tip = if (newPaused) "已暂停点击显示（打字防窥中）🙈" else "已恢复粉色小兔子特效 🐰"
                    Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
                }
                return START_NOT_STICKY
            }
        }

        // 启动前台服务前先进入 Foreground 状态，符合 Android 8~14+ 严格时限要求
        startForegroundCompat(buildNotification())

        // 校验悬浮窗权限与 Shizuku 权限
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启悬浮窗权限后再启动小兔子特效", Toast.LENGTH_SHORT).show()
            shutdownCompletely()
            return START_NOT_STICKY
        }
        if (!isShizukuReadyAndGranted()) {
            Toast.makeText(this, "Shizuku 未运行或未授权，请先在主界面点击授权", Toast.LENGTH_SHORT).show()
            shutdownCompletely()
            return START_NOT_STICKY
        }

        refreshDisplayMetrics()
        ensureOverlayAttached()
        BunnyPrefs.updateServiceState(
            running = true,
            paused = false,
            deviceInfo = BunnyPrefs.detectedDeviceSummary.ifBlank { "正在识别触控屏设备..." }
        )
        updateForegroundNotification()
        requestTileRefresh()
        bindShizukuTouchService()
        UpdateManager.checkSilentlyFromService(this)

        return START_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * 创建并挂载全屏透明穿透悬浮窗
     * - FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE：100% 物理穿透，绝不拦截底层游戏单指/多指触摸
     * - FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS + SHORT_EDGES：完整覆盖刘海、状态栏与导航栏
     * - 绝不设置 FLAG_SECURE：确保腾讯会议共享屏幕与系统录屏能清晰捕获小兔子特效
     */
    private fun ensureOverlayAttached() {
        if (overlayView != null) return

        val view = BunnyEffectView(this).apply {
            interactivePreview = false
            effectSettings = currentSettings
        }

        val safeOverlayAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val maxAllowed = runCatching {
                (getSystemService(Context.INPUT_SERVICE) as InputManager).maximumObscuringOpacityForTouch
            }.getOrDefault(0.8f)
            // 严格低于 Android 12 / HarmonyOS 4.x 防遮挡阈值 (默认 0.8f)，防止系统 InputDispatcher 拦截手指与 M-Pencil 点击
            (maxAllowed - 0.02f).coerceIn(0.50f, 0.78f)
        } else {
            1.0f
        }

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = safeOverlayAlpha
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "BunnyTouchFXOverlay"
        }

        windowManager.addView(view, layoutParams)
        overlayView = view
    }

    private fun bindShizukuTouchService() {
        if (remoteMonitorService != null) return
        try {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
        } catch (t: Throwable) {
            Log.e(TAG, "bindUserService failed", t)
            Toast.makeText(this, "绑定 Shizuku 服务失败: ${t.message}", Toast.LENGTH_LONG).show()
            shutdownCompletely()
        }
    }

    /**
     * 刷新华为平板当前的屏幕旋转角度 (0°/90°/180°/270°) 与真实物理像素分辨率
     */
    private fun refreshDisplayMetrics() {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        currentRotation = display?.rotation ?: Surface.ROTATION_0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                screenWidthPx = bounds.width()
                screenHeightPx = bounds.height()
                return
            }
        }
        if (display != null) {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                screenWidthPx = dm.widthPixels
                screenHeightPx = dm.heightPixels
            }
        }
    }

    private fun applySettings(settings: EffectSettings) {
        currentSettings = settings
        calibrationParams = CalibrationParams(
            autoAlignAspect = settings.autoAlignAspect,
            swapXY = settings.swapXY,
            invertX = settings.invertX,
            invertY = settings.invertY
        )
        overlayView?.effectSettings = settings
    }

    override fun onSettingsChanged(settings: EffectSettings) {
        mainHandler.post { applySettings(settings) }
    }

    /**
     * 彻底销毁后台 getevent 进程、解绑 Shizuku UserService、移除全屏悬浮窗并停止前台服务（零残留、零耗电）
     */
    private fun shutdownCompletely() {
        if (isShuttingDown) return
        isShuttingDown = true

        // 1. 停止并销毁远程 Shizuku getevent 进程
        runCatching { remoteMonitorService?.stopMonitoring() }
        remoteMonitorService = null

        if (userServiceBound || isShizukuReadyAndGranted()) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true) }
        }
        userServiceBound = false

        // 2. 移除全屏穿透悬浮窗 View
        overlayView?.let { view ->
            view.clearAllEffects()
            runCatching { windowManager.removeViewImmediate(view) }
        }
        overlayView = null

        // 3. 同步全局状态并刷新鸿蒙控制中心磁贴
        BunnyPrefs.updateServiceState(running = false, paused = false, deviceInfo = "")
        requestTileRefresh()

        // 4. 移除前台常驻通知并终止服务
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        BunnyPrefs.removeObserver(this)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        shutdownCompletely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isShizukuReadyAndGranted(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateForegroundNotification() {
        if (isShuttingDown || !BunnyPrefs.isServiceRunning) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val paused = BunnyPrefs.isPrivacyPaused
        val openMainIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val togglePauseIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, BunnyOverlayService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, BunnyOverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isPurple = BunnyPrefs.isPurpleTheme(currentSettings.themeStyle)
        val fxLabel = if (isPurple) "紫韵Q版露思特效" else "粉色小兔子特效"
        val title = if (paused) {
            "冰南&RosyClick 已暂停（打字防窥中）"
        } else {
            "$fxLabel 运行中"
        }
        val subtitle = if (paused) {
            "直播打字/输密码防窥保护中，点击下方“恢复显示”继续"
        } else {
            val dev = BunnyPrefs.detectedDeviceSummary
            if (dev.isNotBlank()) "无感穿透监听中 · $dev" else "全屏零延迟穿透中，不影响任何多指游戏操作"
        }

        val pauseActionLabel = if (paused) "恢复显示" else "暂停防窥"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_bunny)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openMainIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(if (isPurple) 0xFF9333EA.toInt() else 0xFFFF7EA5.toInt())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, pauseActionLabel, togglePauseIntent)
            .addAction(0, "停止特效", stopIntent)
            .build()
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, BunnyTileService::class.java)
            )
        }
    }
}
