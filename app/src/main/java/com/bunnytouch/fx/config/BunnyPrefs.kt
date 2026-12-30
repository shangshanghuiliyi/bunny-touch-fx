package com.bunnytouch.fx.config

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 全局特效参数与华为平板坐标校准配置中心（支持多组件实时热更新）
 */
data class EffectSettings(
    val themeStyle: String = BunnyPrefs.THEME_PURPLE_LUSI, // 特效主题："purple_lusi" 或 "pink_bunny"
    val sizeScale: Float = 1.12f,          // 特效大小倍率：0.6f ~ 1.8f
    val opacity: Float = 0.95f,            // 整体透明度：0.3f ~ 1.0f
    val durationMs: Int = 720,             // 动画持续时长：450ms ~ 1200ms
    val trailEnabled: Boolean = true,      // 滑动/摇杆跟手星心拖尾
    val highContrastHalo: Boolean = true,  // 腾讯会议高对比柔白外圈（防视频流压缩糊化）
    val autoAlignAspect: Boolean = true,   // 自动根据屏幕自然宽高比与触控芯片宽高比对齐 90° 偏转
    val swapXY: Boolean = false,           // 手动/校准后交换 X/Y 轴
    val invertX: Boolean = false,          // 手动/校准后水平镜像翻转
    val invertY: Boolean = false           // 手动/校准后垂直镜像翻转
)

/**
 * 用于“2 步傻瓜式自动校准”的最近一次底层原始归一化触控采样
 */
data class RawTouchSample(
    val normX: Float,
    val normY: Float,
    val rawWidth: Int,
    val rawHeight: Int,
    val timestampMs: Long
)

object BunnyPrefs {
    private const val PREF_NAME = "bunny_touch_fx_prefs"

    // 一级主题分类目录
    const val CAT_LUSI = "cat_lusi"       // 💜 赵露思主题目录
    const val CAT_HP = "cat_hp"           // ⚡ 哈利波特主题目录
    const val CAT_OTHER = "cat_other"     // 🌸 其他主题目录

    const val THEME_PURPLE_LUSI = "purple_lusi"         // 紫韵露思：双款 Q 版露思盲盒交替
    const val THEME_LUSI_WINK = "lusi_wink"             // 紫韵露思：仅双丸子紫蝴蝶结 Wink 款
    const val THEME_LUSI_HOOD = "lusi_hood"             // 紫韵露思：仅紫兔耳帽 ♡ROSY 款
    const val THEME_LUSI_XMAS_CYCLE = "lusi_xmas_cycle" // 🎄 圣诞四款轮播（2常规→3Wink→4常规→1Wink 循环）
    const val THEME_LUSI_XMAS_1 = "lusi_xmas_1"         // 🦆 圣诞·小黄鸭圣诞帽
    const val THEME_LUSI_XMAS_2 = "lusi_xmas_2"         // 🦌 圣诞·毛绒驯鹿角
    const val THEME_LUSI_XMAS_3 = "lusi_xmas_3"         // 🍬 圣诞·鹿角拐杖糖
    const val THEME_LUSI_XMAS_4 = "lusi_xmas_4"         // ⛄ 圣诞·红贝雷小雪人
    const val THEME_PINK_BUNNY = "pink_bunny"           // 经典粉色小兔子
    const val THEME_HP_HERMIONE = "hp_hermione"         // 🪄 持魔杖 Q 版赫敏（格兰芬多柔金星芒）
    const val THEME_HP_HARRY = "hp_harry"               // ⚡ 蓝咖围巾 Q 版哈利（奇幻星月极光）

    fun isPurpleTheme(style: String): Boolean =
        style == THEME_PURPLE_LUSI || style == THEME_LUSI_WINK || style == THEME_LUSI_HOOD

    fun isXmasLusiTheme(style: String): Boolean =
        style == THEME_LUSI_XMAS_CYCLE ||
            style == THEME_LUSI_XMAS_1 ||
            style == THEME_LUSI_XMAS_2 ||
            style == THEME_LUSI_XMAS_3 ||
            style == THEME_LUSI_XMAS_4

    fun isHermioneTheme(style: String): Boolean = style == THEME_HP_HERMIONE

    fun isHarryTheme(style: String): Boolean = style == THEME_HP_HARRY

    fun isHarryPotterTheme(style: String): Boolean =
        style == THEME_HP_HERMIONE || style == THEME_HP_HARRY

    fun categoryOfTheme(style: String): String = when {
        isHarryPotterTheme(style) -> CAT_HP
        style == THEME_PINK_BUNNY -> CAT_OTHER
        else -> CAT_LUSI
    }

    private const val KEY_THEME_STYLE = "theme_style"
    private const val KEY_SIZE_SCALE = "size_scale"
    private const val KEY_OPACITY = "opacity"
    private const val KEY_DURATION_MS = "duration_ms"
    private const val KEY_TRAIL_ENABLED = "trail_enabled"
    private const val KEY_HIGH_CONTRAST = "high_contrast_halo"
    private const val KEY_AUTO_ALIGN = "auto_align_aspect"
    private const val KEY_SWAP_XY = "swap_xy"
    private const val KEY_INVERT_X = "invert_x"
    private const val KEY_INVERT_Y = "invert_y"
    private const val KEY_IGNORED_UPDATE_VERSION = "ignored_update_version_code"
    private const val KEY_WELCOME_SHOWN = "welcome_dialog_shown"

    interface StateObserver {
        fun onServiceStateChanged(running: Boolean, paused: Boolean, deviceInfo: String) {}
        fun onSettingsChanged(settings: EffectSettings) {}
    }

    private val observers = CopyOnWriteArraySet<StateObserver>()

    @Volatile
    var isServiceRunning: Boolean = false
        private set

    @Volatile
    var isPrivacyPaused: Boolean = false
        private set

    @Volatile
    var detectedDeviceSummary: String = ""
        private set

    @Volatile
    var latestRawDownSample: RawTouchSample? = null

    fun addObserver(observer: StateObserver) {
        observers.add(observer)
    }

    fun removeObserver(observer: StateObserver) {
        observers.remove(observer)
    }

    fun updateServiceState(
        running: Boolean,
        paused: Boolean = isPrivacyPaused,
        deviceInfo: String = detectedDeviceSummary
    ) {
        isServiceRunning = running
        isPrivacyPaused = if (running) paused else false
        detectedDeviceSummary = if (running) deviceInfo else ""
        for (obs in observers) {
            obs.onServiceStateChanged(isServiceRunning, isPrivacyPaused, detectedDeviceSummary)
        }
    }

    fun load(context: Context): EffectSettings {
        val sp = prefs(context)
        return EffectSettings(
            themeStyle = sp.getString(KEY_THEME_STYLE, THEME_PURPLE_LUSI) ?: THEME_PURPLE_LUSI,
            sizeScale = sp.getFloat(KEY_SIZE_SCALE, 1.12f).coerceIn(0.6f, 1.8f),
            opacity = sp.getFloat(KEY_OPACITY, 0.95f).coerceIn(0.3f, 1.0f),
            durationMs = sp.getInt(KEY_DURATION_MS, 720).coerceIn(450, 1200),
            trailEnabled = sp.getBoolean(KEY_TRAIL_ENABLED, true),
            highContrastHalo = sp.getBoolean(KEY_HIGH_CONTRAST, true),
            autoAlignAspect = sp.getBoolean(KEY_AUTO_ALIGN, true),
            swapXY = sp.getBoolean(KEY_SWAP_XY, false),
            invertX = sp.getBoolean(KEY_INVERT_X, false),
            invertY = sp.getBoolean(KEY_INVERT_Y, false)
        )
    }

    fun save(context: Context, settings: EffectSettings) {
        prefs(context).edit()
            .putString(KEY_THEME_STYLE, settings.themeStyle)
            .putFloat(KEY_SIZE_SCALE, settings.sizeScale)
            .putFloat(KEY_OPACITY, settings.opacity)
            .putInt(KEY_DURATION_MS, settings.durationMs)
            .putBoolean(KEY_TRAIL_ENABLED, settings.trailEnabled)
            .putBoolean(KEY_HIGH_CONTRAST, settings.highContrastHalo)
            .putBoolean(KEY_AUTO_ALIGN, settings.autoAlignAspect)
            .putBoolean(KEY_SWAP_XY, settings.swapXY)
            .putBoolean(KEY_INVERT_X, settings.invertX)
            .putBoolean(KEY_INVERT_Y, settings.invertY)
            .apply()
        for (obs in observers) {
            obs.onSettingsChanged(settings)
        }
    }

    /**
     * 获取用户点击了“关闭且不再提示”的版本号（仅跳过该特定版本，下次发布更高版本依然会自动弹窗）
     */
    fun getIgnoredUpdateVersion(context: Context): Int =
        prefs(context).getInt(KEY_IGNORED_UPDATE_VERSION, -1)

    fun setIgnoredUpdateVersion(context: Context, versionCode: Int) {
        prefs(context).edit().putInt(KEY_IGNORED_UPDATE_VERSION, versionCode).apply()
    }

    /**
     * 新用户首次打开应用欢迎弹窗状态（关闭后永久置 true，不再显示）
     */
    fun hasShownWelcome(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WELCOME_SHOWN, false)

    fun markWelcomeShown(context: Context) {
        prefs(context).edit().putBoolean(KEY_WELCOME_SHOWN, true).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
}
