package com.bunnytouch.fx.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import com.bunnytouch.fx.R
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.config.EffectSettings
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * 高帧率（60fps/120fps 自适应）点击与滑动特效渲染引擎：
 * - 💜 紫韵 Q 版露思系列（双丸子 Wink / 紫兔帽 ♡ROSY 盲盒交替或单选 + 可露丽/胖紫星/小兔/爱心）
 * - 🩷 经典马卡龙粉小兔子 + 粉心金星粒子
 * - 🪄 哈利波特 · 魔杖赫敏（持魔杖 Q 版赫敏 + 璀璨发光星芒/金色飞贼/小闪电 + 丝滑柔金魔法光带拖尾）
 * - ⚡ 哈利波特 · 蓝咖围巾哈利（原图绿眸马海毛围巾哈利 + 极轻柔蓝涟漪 + 银金新月/幻彩荧光泡/微光雪羽/飞贼 + 极光双轨丝滑拖尾）
 *
 * 性能优化：贴纸 Bitmap 与所有粒子矢量 Path 均在初始化阶段预加载，对象池全程复用，onDraw 内零分配，空闲 0% CPU。
 */
class BunnyEffectView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val MAX_AVATARS = 64
        private const val MAX_PARTICLES = 340
        private const val MAX_RIBBON_POINTS = 180
        private const val RIBBON_LIFE_MS = 340L

        // 角色贴纸类型
        private const val AVATAR_PINK_BUNNY = 0
        private const val AVATAR_LUSI_WINK = 1
        private const val AVATAR_LUSI_HOOD = 2
        private const val AVATAR_HP_HERMIONE = 3
        private const val AVATAR_HP_HARRY = 4

        // 粒子形状枚举
        private const val SHAPE_HEART = 0
        private const val SHAPE_STAR_4 = 1
        private const val SHAPE_CHUBBY_STAR = 2
        private const val SHAPE_CANELE = 3
        private const val SHAPE_MINI_BUNNY = 4
        private const val SHAPE_LUMINOUS_STAR = 5
        private const val SHAPE_SNITCH = 6
        private const val SHAPE_MOON = 7
        private const val SHAPE_BOKEH_ORB = 8
        private const val SHAPE_FEATHER = 9
        private const val SHAPE_BOLT = 10

        // 丝滑光带样式
        private const val RIBBON_NONE = 0
        private const val RIBBON_HERMIONE_GOLD = 1
        private const val RIBBON_HARRY_AURORA = 2

        // 粉色小兔子配色
        private const val COLOR_BUNNY_FILL = 0xFFFFB6C8.toInt()
        private const val COLOR_BUNNY_STROKE = 0xFFFF7EA5.toInt()
        private const val COLOR_INNER_EAR = 0xFFFFD9E3.toInt()
        private const val COLOR_BLUSH = 0xFFFF8FAB.toInt()
        private const val COLOR_NOSE = 0xFFFF6B98.toInt()
        private const val COLOR_EYE_MOUTH = 0xFF3D232A.toInt()

        private val PINK_PARTICLE_COLORS = intArrayOf(
            0xFFFF7EA5.toInt(),
            0xFFFF9EBB.toInt(),
            0xFFFFD43B.toInt(),
            0xFFFFE373.toInt(),
            0xFFFFB6C8.toInt()
        )

        private val PURPLE_PARTICLE_COLORS = intArrayOf(
            0xFFD8B4FE.toInt(),
            0xFFE9D5FF.toInt(),
            0xFFC084FC.toInt(),
            0xFFF3E8FF.toInt(),
            0xFFDDD6FE.toInt()
        )

        private val HERMIONE_STAR_COLORS = intArrayOf(
            0xFFFDE047.toInt(), // 星尘流金
            0xFFFFF8D2.toInt(), // 奶油星白
            0xFFF47282.toInt(), // 格兰芬多玫红
            0xFFFACC15.toInt()  // 暖金星芒
        )

        private val HARRY_STAR_COLORS = intArrayOf(
            0xFF9ED4FF.toInt(), // 秘境冰蓝
            0xFFFDE047.toInt(), // 星月流金
            0xFFC4B5FD.toInt(), // 星云淡紫
            0xFF86EFC0.toInt()  // 翡翠微闪
        )

        private val HARRY_ORB_COLORS = intArrayOf(
            0xFF7DD3FC.toInt(), // 冰蓝荧光泡
            0xFFC4B5FD.toInt(), // 淡紫荧光泡
            0xFFFDE047.toInt()  // 流金荧光泡
        )
    }

    private class AvatarNode {
        var active = false
        var avatarKind = AVATAR_LUSI_WINK
        var startX = 0f
        var startY = 0f
        var startTimeMs = 0L
        var durationMs = 760
        var baseRadiusPx = 52f
        var maxAlpha = 0.96f
        var tiltDeg = 0f
        var floatDistancePx = 36f
    }

    private class ParticleNode {
        var active = false
        var shape = SHAPE_CANELE
        var color = 0xFFD8B4FE.toInt()
        var startX = 0f
        var startY = 0f
        var targetDx = 0f
        var targetDy = 0f
        var startTimeMs = 0L
        var durationMs = 700
        var baseSizePx = 14f
        var startAngleDeg = 0f
        var spinDeg = 70f
        var maxAlpha = 0.95f
        var phase = 0f
    }

    private class RibbonNode {
        var active = false
        var slot = -1
        var strokeId = 0
        var style = RIBBON_NONE
        var x = 0f
        var y = 0f
        var timeMs = 0L
        var maxWidthPx = 10f
        var maxAlpha = 0.95f
    }

    private val density = resources.displayMetrics.density
    private val overshoot = OvershootInterpolator(2.45f)
    private val windowLocation = IntArray(2)
    private val dstStickerRect = RectF()
    private val tmpWingLeftPath = Path()
    private val tmpWingRightPath = Path()

    private val stickerWinkBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_lusi_wink)
    }.getOrNull()

    private val stickerHoodBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_lusi_hood)
    }.getOrNull()

    private val stickerHermioneBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_hermione_wand)
    }.getOrNull()

    private val stickerHarryBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_harry_mohair)
    }.getOrNull()

    private var blindBoxToggle = 0

    private val avatarPool = Array(MAX_AVATARS) { AvatarNode() }
    private var avatarCursor = 0

    private val particlePool = Array(MAX_PARTICLES) { ParticleNode() }
    private var particleCursor = 0

    // 丝滑抗锯齿滑动魔法光带环形队列（onDraw 零分配）
    private val ribbonPool = Array(MAX_RIBBON_POINTS) { RibbonNode() }
    private var ribbonHead = 0
    private var ribbonCount = 0
    private val slotStrokeId = IntArray(128)
    private var nextStrokeId = 1

    private val lastTrailX = FloatArray(128) { Float.NaN }
    private val lastTrailY = FloatArray(128) { Float.NaN }
    private val lastTrailTimeMs = LongArray(128)
    private val lastRibbonX = FloatArray(128) { Float.NaN }
    private val lastRibbonY = FloatArray(128) { Float.NaN }

    @Volatile
    var effectSettings: EffectSettings = EffectSettings()

    var interactivePreview: Boolean = false
    var onPreviewTapListener: (() -> Unit)? = null

    // 预构建矢量路径
    private val leftEarOuterPath = Path()
    private val rightEarOuterPath = Path()
    private val leftEarInnerPath = Path()
    private val rightEarInnerPath = Path()
    private val bunnyHeadRect = RectF(-76f, -46f, 76f, 74f)
    private val bunnyMouthPath = Path()

    private val heartUnitPath = Path()
    private val star4UnitPath = Path()
    private val star4DiagUnitPath = Path()
    private val chubbyStarUnitPath = Path()
    private val caneleBodyUnitPath = Path()
    private val miniBunnyUnitPath = Path()
    private val moonUnitPath = Path()
    private val featherUnitPath = Path()
    private val boltUnitPath = Path()

    // 预构建画笔（onDraw 零分配）
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        buildUnitVectorPaths()
    }

    private fun buildUnitVectorPaths() {
        leftEarOuterPath.apply {
            reset()
            moveTo(-46f, -34f)
            cubicTo(-64f, -86f, -54f, -132f, -34f, -130f)
            cubicTo(-15f, -128f, -12f, -82f, -18f, -38f)
            close()
        }
        leftEarInnerPath.apply {
            reset()
            moveTo(-39f, -44f)
            cubicTo(-50f, -80f, -45f, -112f, -34f, -111f)
            cubicTo(-23f, -110f, -21f, -79f, -25f, -46f)
            close()
        }
        rightEarOuterPath.apply {
            reset()
            moveTo(46f, -34f)
            cubicTo(64f, -86f, 54f, -132f, 34f, -130f)
            cubicTo(15f, -128f, 12f, -82f, 18f, -38f)
            close()
        }
        rightEarInnerPath.apply {
            reset()
            moveTo(39f, -44f)
            cubicTo(50f, -80f, 45f, -112f, 34f, -111f)
            cubicTo(23f, -110f, 21f, -79f, 25f, -46f)
            close()
        }
        bunnyMouthPath.apply {
            reset()
            moveTo(-17f, 25f)
            quadTo(-9f, 38f, 0f, 26f)
            quadTo(9f, 38f, 17f, 25f)
        }

        heartUnitPath.apply {
            reset()
            moveTo(0f, 0.84f)
            cubicTo(-1.08f, 0.18f, -1.00f, -0.74f, -0.46f, -0.78f)
            cubicTo(-0.16f, -0.80f, 0f, -0.52f, 0f, -0.35f)
            cubicTo(0f, -0.52f, 0.16f, -0.80f, 0.46f, -0.78f)
            cubicTo(1.00f, -0.74f, 1.08f, 0.18f, 0f, 0.84f)
            close()
        }

        star4UnitPath.apply {
            reset()
            moveTo(0f, -1.08f)
            quadTo(0.14f, -0.14f, 1.08f, 0f)
            quadTo(0.14f, 0.14f, 0f, 1.08f)
            quadTo(-0.14f, 0.14f, -1.08f, 0f)
            quadTo(-0.14f, -0.14f, 0f, -1.08f)
            close()
        }

        // 斜向 45° 细光芒（叠加在发光主星上形成通透八角魔法星芒）
        star4DiagUnitPath.apply {
            reset()
            val d = 0.50f
            val k = 0.10f
            moveTo(-d, -d)
            quadTo(0f, -k, d, -d)
            quadTo(k, 0f, d, d)
            quadTo(0f, k, -d, d)
            quadTo(-k, 0f, -d, -d)
            close()
        }

        chubbyStarUnitPath.apply {
            reset()
            var angle = -Math.PI / 2.0
            val step = Math.PI / 5.0
            for (i in 0 until 10) {
                val r = if (i % 2 == 0) 0.96f else 0.55f
                val px = (cos(angle) * r).toFloat()
                val py = (sin(angle) * r).toFloat()
                if (i == 0) moveTo(px, py) else lineTo(px, py)
                angle += step
            }
            close()
        }

        caneleBodyUnitPath.apply {
            reset()
            moveTo(-0.55f, -0.55f)
            quadTo(0f, -0.72f, 0.55f, -0.55f)
            lineTo(0.75f, 0.58f)
            quadTo(0.40f, 0.78f, 0f, 0.72f)
            quadTo(-0.40f, 0.78f, -0.75f, 0.58f)
            close()
        }

        miniBunnyUnitPath.apply {
            reset()
            moveTo(-0.42f, -0.15f)
            cubicTo(-0.62f, -0.95f, -0.15f, -1.05f, -0.06f, -0.32f)
            cubicTo(0.08f, -1.05f, 0.58f, -0.95f, 0.40f, -0.15f)
            cubicTo(0.78f, 0.05f, 0.72f, 0.72f, 0f, 0.74f)
            cubicTo(-0.72f, 0.72f, -0.78f, 0.05f, -0.42f, -0.15f)
            close()
        }

        // 🌙 梦幻弯月矢量路径
        moonUnitPath.apply {
            reset()
            moveTo(0.28f, -0.92f)
            cubicTo(-0.55f, -0.92f, -1.02f, -0.25f, -0.82f, 0.42f)
            cubicTo(-0.60f, 1.02f, 0.22f, 1.12f, 0.78f, 0.65f)
            cubicTo(0.18f, 0.72f, -0.34f, 0.34f, -0.32f, -0.22f)
            cubicTo(-0.30f, -0.56f, -0.06f, -0.82f, 0.28f, -0.92f)
            close()
        }

        // 🪶 柔光微飘雪白羽毛矢量路径
        featherUnitPath.apply {
            reset()
            moveTo(-0.88f, 0.80f)
            cubicTo(-0.56f, 0.14f, -0.18f, -0.44f, 0.86f, -0.88f)
            cubicTo(0.68f, -0.16f, 0.24f, 0.44f, -0.68f, 0.74f)
            close()
        }

        // ⚡ 精致小巧闪电路径
        boltUnitPath.apply {
            reset()
            moveTo(0.18f, -0.98f)
            lineTo(-0.52f, 0.08f)
            lineTo(0.06f, 0.08f)
            lineTo(-0.22f, 0.98f)
            lineTo(0.58f, -0.14f)
            lineTo(0.06f, -0.14f)
            close()
        }
    }

    fun triggerTapAtScreen(slot: Int, screenX: Float, screenY: Float) {
        getLocationOnScreen(windowLocation)
        val localX = screenX - windowLocation[0]
        val localY = screenY - windowLocation[1]
        val clampedSlot = slot.coerceIn(0, lastTrailX.lastIndex)
        lastTrailX[clampedSlot] = localX
        lastTrailY[clampedSlot] = localY
        lastRibbonX[clampedSlot] = localX
        lastRibbonY[clampedSlot] = localY
        lastTrailTimeMs[clampedSlot] = SystemClock.uptimeMillis()
        slotStrokeId[clampedSlot] = nextStrokeId++
        triggerTapLocal(localX, localY)
    }

    fun triggerMoveAtScreen(slot: Int, screenX: Float, screenY: Float) {
        if (!effectSettings.trailEnabled) return
        getLocationOnScreen(windowLocation)
        val localX = screenX - windowLocation[0]
        val localY = screenY - windowLocation[1]
        triggerMoveLocal(slot, localX, localY)
    }

    fun triggerUp(slot: Int) {
        val clampedSlot = slot.coerceIn(0, lastTrailX.lastIndex)
        lastTrailX[clampedSlot] = Float.NaN
        lastTrailY[clampedSlot] = Float.NaN
        lastRibbonX[clampedSlot] = Float.NaN
        lastRibbonY[clampedSlot] = Float.NaN
        slotStrokeId[clampedSlot] = nextStrokeId++
    }

    private fun resolveAvatarKind(themeStyle: String): Int {
        return when (themeStyle) {
            BunnyPrefs.THEME_PINK_BUNNY -> AVATAR_PINK_BUNNY
            BunnyPrefs.THEME_LUSI_WINK -> AVATAR_LUSI_WINK
            BunnyPrefs.THEME_LUSI_HOOD -> AVATAR_LUSI_HOOD
            BunnyPrefs.THEME_HP_HERMIONE -> AVATAR_HP_HERMIONE
            BunnyPrefs.THEME_HP_HARRY -> AVATAR_HP_HARRY
            else -> {
                blindBoxToggle++
                if (blindBoxToggle % 2 == 1) AVATAR_LUSI_WINK else AVATAR_LUSI_HOOD
            }
        }
    }

    fun triggerTapLocal(localX: Float, localY: Float) {
        val cfg = effectSettings
        val style = cfg.themeStyle
        val isPurple = BunnyPrefs.isPurpleTheme(style)
        val isHermione = BunnyPrefs.isHermioneTheme(style)
        val isHarry = BunnyPrefs.isHarryTheme(style)
        val now = SystemClock.uptimeMillis()
        val baseRadius = (if (style == BunnyPrefs.THEME_PINK_BUNNY) 25f else 39f) * density * cfg.sizeScale

        val node = avatarPool[avatarCursor]
        avatarCursor = (avatarCursor + 1) % MAX_AVATARS
        node.active = true
        node.avatarKind = resolveAvatarKind(style)
        node.startX = localX
        node.startY = localY
        node.startTimeMs = now
        node.durationMs = cfg.durationMs
        node.baseRadiusPx = baseRadius
        node.maxAlpha = cfg.opacity
        node.tiltDeg = (Random.nextFloat() - 0.5f) * 12f
        node.floatDistancePx = 22f * density * cfg.sizeScale

        val particleCount = when {
            isHarry -> 9
            isHermione -> 8
            else -> 7
        }
        val angleStep = (Math.PI * 2.0) / particleCount
        val baseAngleOffset = Random.nextDouble(0.0, Math.PI * 2.0)

        for (i in 0 until particleCount) {
            val jitter = (Random.nextDouble() - 0.5) * 0.34
            val angle = baseAngleOffset + i * angleStep + jitter
            val dist = baseRadius * when {
                isHarry -> 1.24f + Random.nextFloat() * 0.58f
                isHermione -> 1.24f + Random.nextFloat() * 0.55f
                isPurple -> 1.26f + Random.nextFloat() * 0.56f
                else -> 1.45f + Random.nextFloat() * 0.70f
            }
            val p = nextParticle()
            p.active = true
            p.phase = Random.nextFloat() * 6.28f

            when {
                isHarry -> {
                    // 哈利奇幻星月魔法：银金新月 + 幻彩荧光泡 + 冰蓝/流金/淡紫星芒 + 轻柔雪羽 + 迷你飞贼 + 迷你闪电
                    p.shape = when (i) {
                        0 -> SHAPE_MOON
                        1 -> SHAPE_BOKEH_ORB
                        2 -> SHAPE_LUMINOUS_STAR
                        3 -> SHAPE_SNITCH
                        4 -> SHAPE_LUMINOUS_STAR
                        5 -> SHAPE_BOKEH_ORB
                        6 -> SHAPE_FEATHER
                        7 -> SHAPE_LUMINOUS_STAR
                        else -> SHAPE_BOLT
                    }
                    p.color = when (p.shape) {
                        SHAPE_BOKEH_ORB -> HARRY_ORB_COLORS[i % HARRY_ORB_COLORS.size]
                        SHAPE_LUMINOUS_STAR -> HARRY_STAR_COLORS[i % HARRY_STAR_COLORS.size]
                        else -> 0xFFFDE047.toInt()
                    }
                    p.baseSizePx = when (p.shape) {
                        SHAPE_SNITCH -> 12.0f
                        SHAPE_MOON -> 10.8f
                        SHAPE_FEATHER -> 11.5f
                        SHAPE_BOKEH_ORB -> 7.2f + Random.nextFloat() * 3.0f
                        SHAPE_BOLT -> 8.2f
                        else -> 9.8f + Random.nextFloat() * 3.2f
                    } * density * cfg.sizeScale
                }

                isHermione -> {
                    // 赫敏魔杖柔金星芒：璀璨暖金/奶油/酒红星芒为主 + 1 枚金色飞贼 + 1 枚迷你闪电
                    p.shape = when (i) {
                        0 -> SHAPE_SNITCH
                        4 -> SHAPE_BOLT
                        else -> SHAPE_LUMINOUS_STAR
                    }
                    p.color = HERMIONE_STAR_COLORS[i % HERMIONE_STAR_COLORS.size]
                    p.baseSizePx = when (p.shape) {
                        SHAPE_SNITCH -> 12.2f
                        SHAPE_BOLT -> 8.6f
                        else -> 9.8f + Random.nextFloat() * 3.5f
                    } * density * cfg.sizeScale
                }

                isPurple -> {
                    p.shape = when (i % 4) {
                        0 -> SHAPE_CANELE
                        1 -> SHAPE_CHUBBY_STAR
                        2 -> SHAPE_MINI_BUNNY
                        else -> SHAPE_HEART
                    }
                    p.color = PURPLE_PARTICLE_COLORS[i % PURPLE_PARTICLE_COLORS.size]
                    p.baseSizePx = (9.0f + Random.nextFloat() * 3.2f) * density * cfg.sizeScale
                }

                else -> {
                    p.shape = when (i % 3) {
                        0 -> SHAPE_HEART
                        1 -> SHAPE_STAR_4
                        else -> SHAPE_CHUBBY_STAR
                    }
                    p.color = PINK_PARTICLE_COLORS[i % PINK_PARTICLE_COLORS.size]
                    p.baseSizePx = (6.8f + Random.nextFloat() * 3.2f) * density * cfg.sizeScale
                }
            }

            p.startX = localX + (cos(angle) * baseRadius * 0.28f).toFloat()
            p.startY = localY + (sin(angle) * baseRadius * 0.28f).toFloat()
            p.targetDx = (cos(angle) * dist).toFloat()
            p.targetDy = (sin(angle) * dist).toFloat() - (if (isHarry) 14f else 8f) * density * cfg.sizeScale
            p.startTimeMs = now
            p.durationMs = (cfg.durationMs * (0.86f + Random.nextFloat() * 0.22f)).toInt()
            p.startAngleDeg = Random.nextFloat() * 28f - 14f
            p.spinDeg = (if (Random.nextBoolean()) 1f else -1f) * (30f + Random.nextFloat() * 52f)
            p.maxAlpha = cfg.opacity
        }

        postInvalidateOnAnimation()
    }

    fun triggerMoveLocal(slot: Int, localX: Float, localY: Float) {
        val cfg = effectSettings
        if (!cfg.trailEnabled) return
        val style = cfg.themeStyle
        val isPurple = BunnyPrefs.isPurpleTheme(style)
        val isHermione = BunnyPrefs.isHermioneTheme(style)
        val isHarry = BunnyPrefs.isHarryTheme(style)
        val isHP = isHermione || isHarry

        val idx = slot.coerceIn(0, lastTrailX.lastIndex)
        val now = SystemClock.uptimeMillis()

        // 1. 哈利波特主题专属：记录高频丝滑抗锯齿魔法光带采样点（每 ~5dp 一个点，绝无像素锯齿！）
        if (isHP) {
            val prevRX = lastRibbonX[idx]
            val prevRY = lastRibbonY[idx]
            val minRibbonStep = 4.5f * density
            if (prevRX.isNaN() || prevRY.isNaN() || hypot(localX - prevRX, localY - prevRY) >= minRibbonStep) {
                lastRibbonX[idx] = localX
                lastRibbonY[idx] = localY
                if (slotStrokeId[idx] == 0) slotStrokeId[idx] = nextStrokeId++
                pushRibbonPoint(
                    slot = idx,
                    strokeId = slotStrokeId[idx],
                    style = if (isHarry) RIBBON_HARRY_AURORA else RIBBON_HERMIONE_GOLD,
                    x = localX,
                    y = localY,
                    timeMs = now,
                    maxWidthPx = 7.5f * density * cfg.sizeScale,
                    maxAlpha = cfg.opacity
                )
            }
        }

        // 2. 沿轨迹散落精致星芒 / 荧光光泡 / 新月 / 羽毛粒子（间隔适中，优雅不遮挡视野）
        val prevX = lastTrailX[idx]
        val prevY = lastTrailY[idx]
        if (!prevX.isNaN() && !prevY.isNaN()) {
            val dist = hypot(localX - prevX, localY - prevY)
            val minStepPx = (if (isHP) 20f else 14f) * density
            if (dist < minStepPx && (now - lastTrailTimeMs[idx] < (if (isHP) 52L else 36L) || dist < 5f * density)) {
                if (isHP) postInvalidateOnAnimation()
                return
            }
        }

        lastTrailX[idx] = localX
        lastTrailY[idx] = localY
        lastTrailTimeMs[idx] = now

        val p = nextParticle()
        p.active = true
        p.phase = Random.nextFloat() * 6.28f

        when {
            isHarry -> {
                val roll = Random.nextInt(10)
                p.shape = when {
                    roll < 5 -> SHAPE_LUMINOUS_STAR
                    roll < 8 -> SHAPE_BOKEH_ORB
                    roll == 8 -> SHAPE_MOON
                    else -> SHAPE_FEATHER
                }
                p.color = when (p.shape) {
                    SHAPE_BOKEH_ORB -> HARRY_ORB_COLORS[Random.nextInt(HARRY_ORB_COLORS.size)]
                    else -> HARRY_STAR_COLORS[Random.nextInt(HARRY_STAR_COLORS.size)]
                }
                p.baseSizePx = when (p.shape) {
                    SHAPE_BOKEH_ORB -> 6.0f + Random.nextFloat() * 2.5f
                    SHAPE_MOON -> 9.2f
                    SHAPE_FEATHER -> 9.8f
                    else -> 8.2f + Random.nextFloat() * 2.8f
                } * density * cfg.sizeScale
            }

            isHermione -> {
                p.shape = SHAPE_LUMINOUS_STAR
                p.color = HERMIONE_STAR_COLORS[Random.nextInt(HERMIONE_STAR_COLORS.size)]
                p.baseSizePx = (8.0f + Random.nextFloat() * 2.8f) * density * cfg.sizeScale
            }

            isPurple -> {
                p.shape = when (Random.nextInt(4)) {
                    0 -> SHAPE_CHUBBY_STAR
                    1 -> SHAPE_MINI_BUNNY
                    2 -> SHAPE_HEART
                    else -> SHAPE_CANELE
                }
                p.color = PURPLE_PARTICLE_COLORS[Random.nextInt(PURPLE_PARTICLE_COLORS.size)]
                p.baseSizePx = 7.4f * density * cfg.sizeScale
            }

            else -> {
                p.shape = when (Random.nextInt(3)) {
                    0 -> SHAPE_HEART
                    1 -> SHAPE_STAR_4
                    else -> SHAPE_CHUBBY_STAR
                }
                p.color = PINK_PARTICLE_COLORS[Random.nextInt(PINK_PARTICLE_COLORS.size)]
                p.baseSizePx = 5.5f * density * cfg.sizeScale
            }
        }

        val spread = (if (isHP) 17f else 15f) * density * cfg.sizeScale
        p.startX = localX + (Random.nextFloat() - 0.5f) * 8f * density
        p.startY = localY + (Random.nextFloat() - 0.5f) * 8f * density
        p.targetDx = (Random.nextFloat() - 0.5f) * spread * 1.4f
        p.targetDy = -spread * (0.45f + Random.nextFloat() * 0.80f)
        p.startTimeMs = now
        p.durationMs = (cfg.durationMs * 0.66f).toInt().coerceAtLeast(360)
        p.startAngleDeg = Random.nextFloat() * 24f - 12f
        p.spinDeg = (Random.nextFloat() - 0.5f) * 80f
        p.maxAlpha = (cfg.opacity * 0.94f).coerceAtMost(1f)

        postInvalidateOnAnimation()
    }

    private fun pushRibbonPoint(
        slot: Int,
        strokeId: Int,
        style: Int,
        x: Float,
        y: Float,
        timeMs: Long,
        maxWidthPx: Float,
        maxAlpha: Float
    ) {
        val writeIdx = (ribbonHead + ribbonCount) % MAX_RIBBON_POINTS
        if (ribbonCount == MAX_RIBBON_POINTS) {
            ribbonHead = (ribbonHead + 1) % MAX_RIBBON_POINTS
        } else {
            ribbonCount++
        }
        val n = ribbonPool[writeIdx]
        n.active = true
        n.slot = slot
        n.strokeId = strokeId
        n.style = style
        n.x = x
        n.y = y
        n.timeMs = timeMs
        n.maxWidthPx = maxWidthPx
        n.maxAlpha = maxAlpha
    }

    fun clearAllEffects() {
        for (b in avatarPool) b.active = false
        for (p in particlePool) p.active = false
        for (r in ribbonPool) r.active = false
        ribbonHead = 0
        ribbonCount = 0
        invalidate()
    }

    private fun nextParticle(): ParticleNode {
        val node = particlePool[particleCursor]
        particleCursor = (particleCursor + 1) % MAX_PARTICLES
        return node
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!interactivePreview) return false
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!interactivePreview) return false
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!interactivePreview) return false
        return super.onHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactivePreview) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pointerId = event.getPointerId(idx).coerceIn(0, 63)
                val x = event.getX(idx)
                val y = event.getY(idx)
                lastTrailX[pointerId] = x
                lastTrailY[pointerId] = y
                lastRibbonX[pointerId] = x
                lastRibbonY[pointerId] = y
                lastTrailTimeMs[pointerId] = SystemClock.uptimeMillis()
                slotStrokeId[pointerId] = nextStrokeId++
                triggerTapLocal(x, y)
                onPreviewTapListener?.invoke()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(i).coerceIn(0, 63)
                    triggerMoveLocal(pointerId, event.getX(i), event.getY(i))
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val idx = event.actionIndex
                val pointerId = event.getPointerId(idx).coerceIn(0, 63)
                triggerUp(pointerId)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        var hasActiveAnimation = false
        val highContrast = effectSettings.highContrastHalo
        val isPurple = BunnyPrefs.isPurpleTheme(effectSettings.themeStyle)

        // 0. 绘制哈利波特主题专属丝滑抗锯齿滑动光带（底层最先画，衬托星芒与角色）
        if (drawMagicRibbons(canvas, now)) {
            hasActiveAnimation = true
        }

        // 1. 绘制周围散开与拖尾的粒子（星芒 / 荧光浮泡 / 新月 / 雪羽 / 飞贼 / 可露丽 / 爱心等）
        for (p in particlePool) {
            if (!p.active) continue
            val elapsed = now - p.startTimeMs
            if (elapsed >= p.durationMs) {
                p.active = false
                continue
            }
            hasActiveAnimation = true
            val t = (elapsed.toFloat() / p.durationMs.toFloat()).coerceIn(0f, 1f)
            val moveProgress = 1f - (1f - t) * (1f - t) * (1f - t)
            var cx = p.startX + p.targetDx * moveProgress
            var cy = p.startY + p.targetDy * moveProgress

            // 羽毛与荧光泡带轻柔漂浮摇曳感
            if (p.shape == SHAPE_FEATHER || p.shape == SHAPE_BOKEH_ORB) {
                cx += sin(t * 5.2f + p.phase) * 5.5f * density
                cy -= t * 8f * density
            } else if (p.shape == SHAPE_SNITCH) {
                cy -= sin(t * Math.PI).toFloat() * 9f * density
            }

            val baseScale = if (t < 0.18f) {
                0.35f + (t / 0.18f) * 0.75f
            } else {
                1.10f * (1f - ((t - 0.18f) / 0.82f) * 0.68f)
            }
            // 发光星芒带细腻呼吸微闪
            val twinkle = if (p.shape == SHAPE_LUMINOUS_STAR) {
                0.88f + 0.16f * sin(elapsed * 0.018f + p.phase)
            } else {
                1f
            }
            val alphaFactor = if (t < 0.42f) 1f else (1f - (t - 0.42f) / 0.58f)
            val alphaInt = (p.maxAlpha * alphaFactor * 255f).toInt().coerceIn(0, 255)
            if (alphaInt <= 2) continue

            val rot = p.startAngleDeg + p.spinDeg * moveProgress
            drawStickerParticle(
                canvas = canvas,
                shape = p.shape,
                color = p.color,
                cx = cx,
                cy = cy,
                radiusPx = p.baseSizePx * baseScale * twinkle,
                rotationDeg = rot,
                alpha = alphaInt,
                highContrastHalo = highContrast,
                crayonOutline = isPurple,
                elapsedMs = elapsed,
                phase = p.phase
            )
        }

        // 2. 绘制主角贴纸（露思 / 粉兔 / 魔杖赫敏 / 蓝咖围巾哈利）
        for (b in avatarPool) {
            if (!b.active) continue
            val elapsed = now - b.startTimeMs
            if (elapsed >= b.durationMs) {
                b.active = false
                continue
            }
            hasActiveAnimation = true
            val t = (elapsed.toFloat() / b.durationMs.toFloat()).coerceIn(0f, 1f)

            // 轻柔点击波纹（哈利版特别弱化为极淡单圈星光涟漪，绝不喧宾夺主！）
            drawTapRipple(canvas, b, t, highContrast)

            val scale = if (t < 0.44f) {
                val popT = (t / 0.44f).coerceIn(0f, 1f)
                0.20f + 0.80f * overshoot.getInterpolation(popT)
            } else {
                val tailT = (t - 0.44f) / 0.56f
                1.00f - 0.07f * tailT
            }

            val floatProgress = 1f - (1f - t) * (1f - t)
            val cy = b.startY - b.floatDistancePx * floatProgress
            val alphaFactor = if (t < 0.56f) {
                1f
            } else {
                val fadeT = (t - 0.56f) / 0.44f
                (1f - fadeT) * (1f - fadeT)
            }
            val alphaInt = (b.maxAlpha * alphaFactor * 255f).toInt().coerceIn(0, 255)
            if (alphaInt <= 2) continue

            val stickerBmp = when (b.avatarKind) {
                AVATAR_LUSI_WINK -> stickerWinkBitmap
                AVATAR_LUSI_HOOD -> stickerHoodBitmap
                AVATAR_HP_HERMIONE -> stickerHermioneBitmap
                AVATAR_HP_HARRY -> stickerHarryBitmap
                else -> null
            }

            if (stickerBmp != null) {
                drawRosyStickerBitmap(
                    canvas = canvas,
                    bitmap = stickerBmp,
                    cx = b.startX,
                    cy = cy,
                    radiusPx = b.baseRadiusPx * scale,
                    tiltDeg = b.tiltDeg * (1f - 0.35f * t),
                    alpha = alphaInt
                )
            } else {
                drawCuteBunny(
                    canvas = canvas,
                    cx = b.startX,
                    cy = cy,
                    radiusPx = b.baseRadiusPx * scale,
                    tiltDeg = b.tiltDeg * (1f - 0.35f * t),
                    alpha = alphaInt,
                    highContrastHalo = highContrast
                )
            }
        }

        if (hasActiveAnimation) {
            postInvalidateOnAnimation()
        }
    }

    /**
     * 绘制丝滑抗锯齿渐细魔法光带（赫敏：暖香槟金丝带；哈利：星云淡紫→秘境冰蓝→香槟流金极光双轨丝带）
     */
    private fun drawMagicRibbons(canvas: Canvas, now: Long): Boolean {
        // 先剔除队列头部已过期的点
        while (ribbonCount > 0) {
            val oldest = ribbonPool[ribbonHead]
            if (!oldest.active || now - oldest.timeMs >= RIBBON_LIFE_MS) {
                oldest.active = false
                ribbonHead = (ribbonHead + 1) % MAX_RIBBON_POINTS
                ribbonCount--
            } else {
                break
            }
        }
        if (ribbonCount < 2) return ribbonCount > 0

        for (i in 0 until ribbonCount - 1) {
            val a = ribbonPool[(ribbonHead + i) % MAX_RIBBON_POINTS]
            val b = ribbonPool[(ribbonHead + i + 1) % MAX_RIBBON_POINTS]
            if (!a.active || !b.active || a.strokeId != b.strokeId || a.slot != b.slot) continue

            val ageB = (now - b.timeMs).coerceIn(0L, RIBBON_LIFE_MS)
            val life = 1f - ageB.toFloat() / RIBBON_LIFE_MS.toFloat() // 0(尾) -> 1(指尖)
            if (life <= 0.03f) continue

            val widthFactor = life * life
            val outerW = (b.maxWidthPx * (0.28f + 0.95f * widthFactor)).coerceAtLeast(1.2f * density)
            val innerW = (outerW * 0.38f).coerceAtLeast(0.8f * density)
            val outerAlpha = (b.maxAlpha * life * life * 125f).toInt().coerceIn(0, 255)
            val innerAlpha = (b.maxAlpha * life * 195f).toInt().coerceIn(0, 255)

            val outerRgb = if (b.style == RIBBON_HARRY_AURORA) {
                // 哈利极光丝带：尾部星云淡紫 -> 中段秘境冰蓝 -> 指尖暖流金
                when {
                    life < 0.45f -> blendRgb(0xFFA78BFA.toInt(), 0xFF7DD3FC.toInt(), life / 0.45f)
                    else -> blendRgb(0xFF7DD3FC.toInt(), 0xFFFDE047.toInt(), (life - 0.45f) / 0.55f)
                }
            } else {
                // 赫敏柔金丝带：香槟金 -> 暖白金
                blendRgb(0xFFEAB308.toInt(), 0xFFFDE047.toInt(), life)
            }

            // 第 1 层：柔光外晕
            ribbonPaint.color = applyAlpha(outerRgb, outerAlpha)
            ribbonPaint.strokeWidth = outerW
            canvas.drawLine(a.x, a.y, b.x, b.y, ribbonPaint)

            // 第 2 层：哈利专属细腻金粉螺旋副线（奇幻双轨感）
            if (b.style == RIBBON_HARRY_AURORA && life > 0.18f) {
                val dx = b.x - a.x
                val dy = b.y - a.y
                val len = hypot(dx, dy).coerceAtLeast(1f)
                val nx = -dy / len
                val ny = dx / len
                val amp = 4.6f * density * life
                val wispPhase = (i * 0.72f) - (now * 0.008f)
                val offA = sin(wispPhase - 0.72f) * amp
                val offB = sin(wispPhase) * amp
                ribbonPaint.color = applyAlpha(0xFFFEF08A.toInt(), (outerAlpha * 0.85f).toInt())
                ribbonPaint.strokeWidth = (1.6f * density * life).coerceAtLeast(0.9f)
                canvas.drawLine(a.x + nx * offA, a.y + ny * offA, b.x + nx * offB, b.y + ny * offB, ribbonPaint)
            }

            // 第 3 层：纯白柔亮丝绸芯
            ribbonPaint.color = Color.argb(innerAlpha, 255, 253, 244)
            ribbonPaint.strokeWidth = innerW
            canvas.drawLine(a.x, a.y, b.x, b.y, ribbonPaint)
        }
        return true
    }

    private fun drawTapRipple(canvas: Canvas, b: AvatarNode, t: Float, highContrast: Boolean) {
        when (b.avatarKind) {
            AVATAR_HP_HARRY -> {
                // 哈利版：极轻单圈半透明星光涟漪（快速柔散，绝不喧宾夺主！）
                if (t >= 0.40f) return
                val rt = t / 0.40f
                val rippleR = b.baseRadiusPx * (0.36f + rt * 0.72f)
                val softAlpha = ((1f - rt) * (1f - rt) * b.maxAlpha * 98f).toInt().coerceIn(0, 255)
                if (softAlpha <= 2) return
                ripplePaint.color = applyAlpha(0xFF93C5FD.toInt(), (softAlpha * 0.55f).toInt())
                ripplePaint.strokeWidth = 3.2f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
                ripplePaint.color = applyAlpha(0xFFE0F2FE.toInt(), softAlpha)
                ripplePaint.strokeWidth = 1.3f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
            }

            AVATAR_HP_HERMIONE -> {
                // 赫敏版：优雅暖金轻波纹
                if (t >= 0.44f) return
                val rt = t / 0.44f
                val rippleR = b.baseRadiusPx * (0.30f + rt * 0.78f)
                val softAlpha = ((1f - rt) * (1f - rt) * b.maxAlpha * 130f).toInt().coerceIn(0, 255)
                if (softAlpha <= 2) return
                ripplePaint.color = applyAlpha(0xFFFDE047.toInt(), (softAlpha * 0.58f).toInt())
                ripplePaint.strokeWidth = 3.6f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
                ripplePaint.color = applyAlpha(0xFFFFFCEB.toInt(), softAlpha)
                ripplePaint.strokeWidth = 1.5f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
            }

            else -> {
                if (t >= 0.46f) return
                val rt = t / 0.46f
                val rippleR = b.baseRadiusPx * (0.25f + rt * 0.82f)
                val rippleAlpha = ((1f - rt) * b.maxAlpha * 185f).toInt().coerceIn(0, 255)
                if (highContrast) {
                    ripplePaint.color = Color.argb((rippleAlpha * 0.88f).toInt(), 255, 255, 255)
                    ripplePaint.strokeWidth = 4.0f * density
                    canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
                }
                val ringColor = if (b.avatarKind != AVATAR_PINK_BUNNY) 0xFFC084FC.toInt() else COLOR_BUNNY_STROKE
                ripplePaint.color = applyAlpha(ringColor, rippleAlpha)
                ripplePaint.strokeWidth = 2.2f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
            }
        }
    }

    private fun drawRosyStickerBitmap(
        canvas: Canvas,
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        tiltDeg: Float,
        alpha: Int
    ) {
        if (radiusPx <= 1f) return
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(tiltDeg)
        bitmapPaint.alpha = alpha
        dstStickerRect.set(-radiusPx, -radiusPx, radiusPx, radiusPx)
        canvas.drawBitmap(bitmap, null, dstStickerRect, bitmapPaint)
        canvas.restore()
    }

    private fun drawStickerParticle(
        canvas: Canvas,
        shape: Int,
        color: Int,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        rotationDeg: Float,
        alpha: Int,
        highContrastHalo: Boolean,
        crayonOutline: Boolean,
        elapsedMs: Long,
        phase: Float
    ) {
        if (radiusPx <= 1f) return

        canvas.save()
        canvas.translate(cx, cy)

        when (shape) {
            SHAPE_LUMINOUS_STAR -> {
                // ✨ 璀璨发光魔法八角星（柔光外晕 + 细斜光芒 + 主星 + 纯白高光星芯）
                canvas.rotate(rotationDeg * 0.45f)
                canvas.scale(radiusPx, radiusPx)
                fillPaint.color = applyAlpha(color, (alpha * 0.24f).toInt())
                canvas.drawCircle(0f, 0f, 1.05f, fillPaint)
                fillPaint.color = applyAlpha(color, (alpha * 0.45f).toInt())
                canvas.drawCircle(0f, 0f, 0.62f, fillPaint)
                fillPaint.color = Color.argb((alpha * 0.72f).toInt(), 255, 253, 240)
                canvas.drawPath(star4DiagUnitPath, fillPaint)
                fillPaint.color = applyAlpha(color, alpha)
                canvas.drawPath(star4UnitPath, fillPaint)
                canvas.scale(0.58f, 0.58f)
                fillPaint.color = Color.argb(alpha, 255, 255, 255)
                canvas.drawPath(star4UnitPath, fillPaint)
                canvas.drawCircle(0f, 0f, 0.26f, fillPaint)
            }

            SHAPE_MOON -> {
                // 🌙 梦幻银金新月 + 依偎小星光
                canvas.rotate(-14f + rotationDeg * 0.25f)
                canvas.scale(radiusPx, radiusPx)
                fillPaint.color = applyAlpha(0xFF93C5FD.toInt(), (alpha * 0.28f).toInt())
                canvas.drawCircle(-0.08f, 0.04f, 1.06f, fillPaint)
                fillPaint.color = applyAlpha(0xFFFEF08A.toInt(), (alpha * 0.46f).toInt())
                canvas.drawCircle(-0.08f, 0.04f, 0.76f, fillPaint)
                fillPaint.color = Color.argb(alpha, 255, 250, 224)
                canvas.drawPath(moonUnitPath, fillPaint)
                // 弯月怀里的迷你小蓝星
                canvas.save()
                canvas.translate(0.32f, -0.22f)
                canvas.scale(0.34f, 0.34f)
                fillPaint.color = applyAlpha(0xFFBAE6FD.toInt(), alpha)
                canvas.drawPath(star4UnitPath, fillPaint)
                canvas.restore()
            }

            SHAPE_BOKEH_ORB -> {
                // 🫧 奇幻幻彩荧光浮泡（萤火虫柔光晕 + 半透明泡壁 + 纯白高光点）
                canvas.scale(radiusPx, radiusPx)
                fillPaint.color = applyAlpha(color, (alpha * 0.25f).toInt())
                canvas.drawCircle(0f, 0f, 1.25f, fillPaint)
                fillPaint.color = applyAlpha(color, (alpha * 0.48f).toInt())
                canvas.drawCircle(0f, 0f, 0.82f, fillPaint)
                strokePaint.color = applyAlpha(color, (alpha * 0.88f).toInt())
                strokePaint.strokeWidth = 0.14f
                canvas.drawCircle(0f, 0f, 0.82f, strokePaint)
                fillPaint.color = Color.argb((alpha * 0.94f).toInt(), 255, 255, 255)
                canvas.drawCircle(-0.28f, -0.28f, 0.22f, fillPaint)
            }

            SHAPE_FEATHER -> {
                // 🪶 柔光微飘雪白羽毛
                val sway = sin(elapsedMs * 0.009f + phase) * 14f
                canvas.rotate(-12f + sway)
                canvas.scale(radiusPx, radiusPx)
                fillPaint.color = applyAlpha(0xFF93C5FD.toInt(), (alpha * 0.28f).toInt())
                canvas.drawCircle(0f, 0f, 1.02f, fillPaint)
                fillPaint.color = Color.argb((alpha * 0.90f).toInt(), 246, 251, 255)
                canvas.drawPath(featherUnitPath, fillPaint)
                strokePaint.color = applyAlpha(0xFFBAE6FD.toInt(), (alpha * 0.85f).toInt())
                strokePaint.strokeWidth = 0.11f
                canvas.drawPath(featherUnitPath, strokePaint)
                strokePaint.color = Color.argb(alpha, 255, 255, 255)
                strokePaint.strokeWidth = 0.10f
                canvas.drawLine(-0.92f, 0.84f, 0.68f, -0.68f, strokePaint)
            }

            SHAPE_SNITCH -> {
                // 🟡 振翅飞舞的迷你金色飞贼（60fps 实时扇动小翅膀！）
                canvas.scale(radiusPx, radiusPx)
                val flap = sin(elapsedMs * 0.032f + phase) * 0.34f
                // 外围柔金微光
                fillPaint.color = applyAlpha(0xFFFACC15.toInt(), (alpha * 0.26f).toInt())
                canvas.drawCircle(0f, 0f, 0.95f, fillPaint)

                // 左翼 & 右翼动态扇动
                tmpWingLeftPath.apply {
                    reset()
                    moveTo(-0.36f, -0.06f)
                    lineTo(-1.38f, -0.62f - flap)
                    lineTo(-1.58f, -0.18f - flap * 0.7f)
                    lineTo(-1.22f, 0.20f - flap * 0.4f)
                    lineTo(-0.44f, 0.18f)
                    close()
                }
                tmpWingRightPath.apply {
                    reset()
                    moveTo(0.36f, -0.06f)
                    lineTo(1.38f, -0.62f - flap)
                    lineTo(1.58f, -0.18f - flap * 0.7f)
                    lineTo(1.22f, 0.20f - flap * 0.4f)
                    lineTo(0.44f, 0.18f)
                    close()
                }
                fillPaint.color = Color.argb((alpha * 0.96f).toInt(), 255, 252, 240)
                strokePaint.color = applyAlpha(0xFFD99B26.toInt(), alpha)
                strokePaint.strokeWidth = 0.09f
                canvas.drawPath(tmpWingLeftPath, fillPaint)
                canvas.drawPath(tmpWingLeftPath, strokePaint)
                canvas.drawPath(tmpWingRightPath, fillPaint)
                canvas.drawPath(tmpWingRightPath, strokePaint)

                // 金色飞贼球体 + 高光
                fillPaint.color = applyAlpha(0xFFF5BE34.toInt(), alpha)
                canvas.drawCircle(0f, 0f, 0.52f, fillPaint)
                strokePaint.color = applyAlpha(0xFF925410.toInt(), alpha)
                strokePaint.strokeWidth = 0.10f
                canvas.drawCircle(0f, 0f, 0.52f, strokePaint)
                fillPaint.color = Color.argb((alpha * 0.95f).toInt(), 255, 250, 215)
                canvas.drawCircle(-0.18f, -0.18f, 0.15f, fillPaint)
            }

            SHAPE_BOLT -> {
                // ⚡ 精致流金小闪电
                canvas.rotate(rotationDeg * 0.2f)
                canvas.scale(radiusPx, radiusPx)
                fillPaint.color = applyAlpha(0xFFFACC15.toInt(), (alpha * 0.30f).toInt())
                canvas.drawCircle(0f, 0f, 0.98f, fillPaint)
                fillPaint.color = applyAlpha(0xFFFEF08A.toInt(), alpha)
                canvas.drawPath(boltUnitPath, fillPaint)
                strokePaint.color = applyAlpha(0xFFD97706.toInt(), (alpha * 0.85f).toInt())
                strokePaint.strokeWidth = 0.10f
                canvas.drawPath(boltUnitPath, strokePaint)
            }

            SHAPE_CANELE -> {
                canvas.rotate(rotationDeg * 0.5f)
                canvas.scale(radiusPx, radiusPx)
                if (highContrastHalo) {
                    haloPaint.color = Color.argb((alpha * 0.95f).toInt(), 255, 255, 255)
                    haloPaint.strokeWidth = 0.42f
                    canvas.drawPath(caneleBodyUnitPath, haloPaint)
                }
                fillPaint.color = applyAlpha(0xFFC68B59.toInt(), alpha)
                strokePaint.color = applyAlpha(0xFF5C4038.toInt(), alpha)
                strokePaint.strokeWidth = 0.16f
                canvas.drawPath(caneleBodyUnitPath, fillPaint)
                canvas.drawPath(caneleBodyUnitPath, strokePaint)

                fillPaint.color = applyAlpha(0xFF4A302C.toInt(), alpha)
                canvas.drawCircle(-0.23f, 0.12f, 0.08f, fillPaint)
                canvas.drawCircle(0.23f, 0.12f, 0.08f, fillPaint)

                fillPaint.color = applyAlpha(0xFFFB4B6F.toInt(), alpha)
                canvas.drawCircle(0f, -0.68f, 0.25f, fillPaint)
                canvas.drawCircle(0f, -0.68f, 0.25f, strokePaint)
            }

            SHAPE_MINI_BUNNY -> {
                canvas.rotate(rotationDeg * 0.5f)
                canvas.scale(radiusPx, radiusPx)
                if (highContrastHalo) {
                    haloPaint.color = Color.argb((alpha * 0.95f).toInt(), 255, 255, 255)
                    haloPaint.strokeWidth = 0.44f
                    canvas.drawPath(miniBunnyUnitPath, haloPaint)
                }
                fillPaint.color = applyAlpha(0xFFE9D5FF.toInt(), alpha)
                strokePaint.color = applyAlpha(0xFF5A4664.toInt(), alpha)
                strokePaint.strokeWidth = 0.16f
                canvas.drawPath(miniBunnyUnitPath, fillPaint)
                canvas.drawPath(miniBunnyUnitPath, strokePaint)
            }

            else -> {
                canvas.rotate(rotationDeg * 0.5f)
                canvas.scale(radiusPx, radiusPx)
                val unitPath = when (shape) {
                    SHAPE_HEART -> heartUnitPath
                    SHAPE_STAR_4 -> star4UnitPath
                    else -> chubbyStarUnitPath
                }
                if (highContrastHalo) {
                    haloPaint.color = Color.argb((alpha * 0.92f).toInt(), 255, 255, 255)
                    haloPaint.strokeWidth = 0.42f
                    canvas.drawPath(unitPath, haloPaint)
                }
                fillPaint.color = applyAlpha(color, alpha)
                canvas.drawPath(unitPath, fillPaint)
                if (crayonOutline) {
                    strokePaint.color = applyAlpha(0xFF5A4664.toInt(), alpha)
                    strokePaint.strokeWidth = 0.16f
                    canvas.drawPath(unitPath, strokePaint)
                }
            }
        }

        canvas.restore()
    }

    private fun drawCuteBunny(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        tiltDeg: Float,
        alpha: Int,
        highContrastHalo: Boolean
    ) {
        if (radiusPx <= 1f) return
        val unitScale = radiusPx / 100f

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(tiltDeg)
        canvas.scale(unitScale, unitScale)

        if (highContrastHalo) {
            haloPaint.color = Color.argb((alpha * 0.90f).toInt().coerceIn(0, 255), 255, 255, 255)
            haloPaint.strokeWidth = 15.5f
            canvas.drawPath(leftEarOuterPath, haloPaint)
            canvas.drawPath(rightEarOuterPath, haloPaint)
            canvas.drawOval(bunnyHeadRect, haloPaint)
        }

        fillPaint.color = applyAlpha(COLOR_BUNNY_FILL, alpha)
        strokePaint.color = applyAlpha(COLOR_BUNNY_STROKE, alpha)
        strokePaint.strokeWidth = 7.2f

        canvas.drawPath(leftEarOuterPath, fillPaint)
        canvas.drawPath(leftEarOuterPath, strokePaint)
        canvas.drawPath(rightEarOuterPath, fillPaint)
        canvas.drawPath(rightEarOuterPath, strokePaint)

        fillPaint.color = applyAlpha(COLOR_INNER_EAR, alpha)
        canvas.drawPath(leftEarInnerPath, fillPaint)
        canvas.drawPath(rightEarInnerPath, fillPaint)

        fillPaint.color = applyAlpha(COLOR_BUNNY_FILL, alpha)
        canvas.drawOval(bunnyHeadRect, fillPaint)
        canvas.drawOval(bunnyHeadRect, strokePaint)

        val blushAlpha = (alpha * 0.88f).toInt().coerceIn(0, 255)
        fillPaint.color = applyAlpha(COLOR_BLUSH, blushAlpha)
        canvas.drawOval(-56f, 15f, -30f, 33f, fillPaint)
        canvas.drawOval(30f, 15f, 56f, 33f, fillPaint)

        fillPaint.color = applyAlpha(COLOR_EYE_MOUTH, alpha)
        canvas.drawOval(-35f, -6f, -19f, 13f, fillPaint)
        canvas.drawOval(19f, -6f, 35f, 13f, fillPaint)

        fillPaint.color = Color.argb(alpha, 255, 255, 255)
        canvas.drawCircle(-29.5f, -0.5f, 3.3f, fillPaint)
        canvas.drawCircle(24.5f, -0.5f, 3.3f, fillPaint)

        fillPaint.color = applyAlpha(COLOR_NOSE, alpha)
        canvas.drawOval(-5.5f, 12f, 5.5f, 19.5f, fillPaint)

        strokePaint.color = applyAlpha(COLOR_EYE_MOUTH, alpha)
        strokePaint.strokeWidth = 5.6f
        canvas.drawPath(bunnyMouthPath, strokePaint)

        canvas.restore()
    }

    private fun applyAlpha(rgbColor: Int, alpha: Int): Int {
        return (rgbColor and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
    }

    private fun blendRgb(c1: Int, c2: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * k).toInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * k).toInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * k).toInt()
        return Color.rgb(r, g, b)
    }
}
