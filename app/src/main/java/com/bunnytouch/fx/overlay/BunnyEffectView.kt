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
 * 高帧率（60fps/120fps 自适应）点击特效渲染引擎：
 * - 💜 紫韵 Q 版露思系列（软萌蜡笔手账贴纸风：香芋紫蝴蝶结双丸子 Wink 款 / 香芋紫 ♡ROSY 兔耳帽款，支持盲盒交替或单选）
 *   搭配同画风手账粒子：🍒 迷你可露丽小蛋糕、⭐ 软萌胖紫五角星、🐰 丁香紫小兔头贴纸、💜 香芋紫小爱心
 * - 🩷 经典马卡龙粉小兔子 + 粉心金星粒子
 *
 * 性能优化：贴纸 Bitmap 与所有粒子矢量 Path 均在初始化阶段预加载，对象池全程复用，onDraw 内零分配，空闲 0% CPU。
 */
class BunnyEffectView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val MAX_AVATARS = 64
        private const val MAX_PARTICLES = 320

        // 角色贴纸类型
        private const val AVATAR_PINK_BUNNY = 0
        private const val AVATAR_LUSI_WINK = 1
        private const val AVATAR_LUSI_HOOD = 2

        // 粒子形状枚举
        private const val SHAPE_HEART = 0
        private const val SHAPE_STAR_4 = 1
        private const val SHAPE_CHUBBY_STAR = 2
        private const val SHAPE_CANELE = 3
        private const val SHAPE_MINI_BUNNY = 4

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
            0xFFD8B4FE.toInt(), // 香芋粉紫
            0xFFE9D5FF.toInt(), // 丁香淡紫
            0xFFC084FC.toInt(), // 星河亮紫
            0xFFF3E8FF.toInt(), // 奶油淡紫
            0xFFDDD6FE.toInt()  // 水晶紫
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
    }

    private val density = resources.displayMetrics.density
    private val overshoot = OvershootInterpolator(2.45f)
    private val windowLocation = IntArray(2)
    private val dstStickerRect = RectF()

    private val stickerWinkBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_lusi_wink)
    }.getOrNull()

    private val stickerHoodBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.sticker_lusi_hood)
    }.getOrNull()

    private var blindBoxToggle = 0

    private val avatarPool = Array(MAX_AVATARS) { AvatarNode() }
    private var avatarCursor = 0

    private val particlePool = Array(MAX_PARTICLES) { ParticleNode() }
    private var particleCursor = 0

    private val lastTrailX = FloatArray(128) { Float.NaN }
    private val lastTrailY = FloatArray(128) { Float.NaN }
    private val lastTrailTimeMs = LongArray(128)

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
    private val chubbyStarUnitPath = Path()
    private val caneleBodyUnitPath = Path()
    private val miniBunnyUnitPath = Path()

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
            moveTo(0f, -1.05f)
            quadTo(0.16f, -0.16f, 1.05f, 0f)
            quadTo(0.16f, 0.16f, 0f, 1.05f)
            quadTo(-0.16f, 0.16f, -1.05f, 0f)
            quadTo(-0.16f, -0.16f, 0f, -1.05f)
            close()
        }

        // 软萌胖乎乎五角星手账贴纸路径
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

        // 🍒 可露丽小蛋糕主体路径（露思粉丝团可露丽彩蛋贴纸）
        caneleBodyUnitPath.apply {
            reset()
            moveTo(-0.55f, -0.55f)
            quadTo(0f, -0.72f, 0.55f, -0.55f)
            lineTo(0.75f, 0.58f)
            quadTo(0.40f, 0.78f, 0f, 0.72f)
            quadTo(-0.40f, 0.78f, -0.75f, 0.58f)
            close()
        }

        // 🐰 丁香紫迷你小兔头手账贴纸路径
        miniBunnyUnitPath.apply {
            reset()
            moveTo(-0.42f, -0.15f)
            cubicTo(-0.62f, -0.95f, -0.15f, -1.05f, -0.06f, -0.32f)
            cubicTo(0.08f, -1.05f, 0.58f, -0.95f, 0.40f, -0.15f)
            cubicTo(0.78f, 0.05f, 0.72f, 0.72f, 0f, 0.74f)
            cubicTo(-0.72f, 0.72f, -0.78f, 0.05f, -0.42f, -0.15f)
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
        lastTrailTimeMs[clampedSlot] = SystemClock.uptimeMillis()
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
    }

    private fun resolveAvatarKind(themeStyle: String): Int {
        return when (themeStyle) {
            BunnyPrefs.THEME_PINK_BUNNY -> AVATAR_PINK_BUNNY
            BunnyPrefs.THEME_LUSI_WINK -> AVATAR_LUSI_WINK
            BunnyPrefs.THEME_LUSI_HOOD -> AVATAR_LUSI_HOOD
            else -> {
                blindBoxToggle++
                if (blindBoxToggle % 2 == 1) AVATAR_LUSI_WINK else AVATAR_LUSI_HOOD
            }
        }
    }

    fun triggerTapLocal(localX: Float, localY: Float) {
        val cfg = effectSettings
        val isPurple = BunnyPrefs.isPurpleTheme(cfg.themeStyle)
        val now = SystemClock.uptimeMillis()
        val baseRadius = (if (isPurple) 38f else 25f) * density * cfg.sizeScale

        val node = avatarPool[avatarCursor]
        avatarCursor = (avatarCursor + 1) % MAX_AVATARS
        node.active = true
        node.avatarKind = resolveAvatarKind(cfg.themeStyle)
        node.startX = localX
        node.startY = localY
        node.startTimeMs = now
        node.durationMs = cfg.durationMs
        node.baseRadiusPx = baseRadius
        node.maxAlpha = cfg.opacity
        node.tiltDeg = (Random.nextFloat() - 0.5f) * 14f
        node.floatDistancePx = 21f * density * cfg.sizeScale

        val particleCount = 7
        val angleStep = (Math.PI * 2.0) / particleCount
        val baseAngleOffset = Random.nextDouble(0.0, Math.PI * 2.0)
        val palette = if (isPurple) PURPLE_PARTICLE_COLORS else PINK_PARTICLE_COLORS

        for (i in 0 until particleCount) {
            val jitter = (Random.nextDouble() - 0.5) * 0.36
            val angle = baseAngleOffset + i * angleStep + jitter
            val dist = baseRadius * (if (isPurple) (1.26f + Random.nextFloat() * 0.56f) else (1.45f + Random.nextFloat() * 0.70f))
            val p = nextParticle()
            p.active = true
            p.shape = if (isPurple) {
                when (i % 4) {
                    0 -> SHAPE_CANELE
                    1 -> SHAPE_CHUBBY_STAR
                    2 -> SHAPE_MINI_BUNNY
                    else -> SHAPE_HEART
                }
            } else {
                when (i % 3) {
                    0 -> SHAPE_HEART
                    1 -> SHAPE_STAR_4
                    else -> SHAPE_CHUBBY_STAR
                }
            }
            p.color = palette[i % palette.size]
            p.startX = localX + (cos(angle) * baseRadius * 0.26f).toFloat()
            p.startY = localY + (sin(angle) * baseRadius * 0.26f).toFloat()
            p.targetDx = (cos(angle) * dist).toFloat()
            p.targetDy = (sin(angle) * dist).toFloat() - 8f * density * cfg.sizeScale
            p.startTimeMs = now
            p.durationMs = (cfg.durationMs * (0.85f + Random.nextFloat() * 0.22f)).toInt()
            p.baseSizePx = (if (isPurple) (9.0f + Random.nextFloat() * 3.2f) else (6.8f + Random.nextFloat() * 3.2f)) * density * cfg.sizeScale
            p.startAngleDeg = Random.nextFloat() * 28f - 14f
            p.spinDeg = (if (Random.nextBoolean()) 1f else -1f) * (35f + Random.nextFloat() * 55f)
            p.maxAlpha = cfg.opacity
        }

        postInvalidateOnAnimation()
    }

    fun triggerMoveLocal(slot: Int, localX: Float, localY: Float) {
        val cfg = effectSettings
        if (!cfg.trailEnabled) return
        val isPurple = BunnyPrefs.isPurpleTheme(cfg.themeStyle)

        val idx = slot.coerceIn(0, lastTrailX.lastIndex)
        val now = SystemClock.uptimeMillis()
        val prevX = lastTrailX[idx]
        val prevY = lastTrailY[idx]

        if (!prevX.isNaN() && !prevY.isNaN()) {
            val dist = hypot(localX - prevX, localY - prevY)
            val minStepPx = 14f * density
            if (dist < minStepPx && (now - lastTrailTimeMs[idx] < 36L || dist < 5f * density)) {
                return
            }
        }

        lastTrailX[idx] = localX
        lastTrailY[idx] = localY
        lastTrailTimeMs[idx] = now

        val p = nextParticle()
        p.active = true
        p.shape = if (isPurple) {
            when (Random.nextInt(4)) {
                0 -> SHAPE_CHUBBY_STAR
                1 -> SHAPE_MINI_BUNNY
                2 -> SHAPE_HEART
                else -> SHAPE_CANELE
            }
        } else {
            when (Random.nextInt(3)) {
                0 -> SHAPE_HEART
                1 -> SHAPE_STAR_4
                else -> SHAPE_CHUBBY_STAR
            }
        }
        val palette = if (isPurple) PURPLE_PARTICLE_COLORS else PINK_PARTICLE_COLORS
        p.color = palette[Random.nextInt(palette.size)]
        val spread = 15f * density * cfg.sizeScale
        p.startX = localX + (Random.nextFloat() - 0.5f) * 6f * density
        p.startY = localY + (Random.nextFloat() - 0.5f) * 6f * density
        p.targetDx = (Random.nextFloat() - 0.5f) * spread * 1.5f
        p.targetDy = -spread * (0.45f + Random.nextFloat() * 0.75f)
        p.startTimeMs = now
        p.durationMs = (cfg.durationMs * 0.64f).toInt().coerceAtLeast(340)
        p.baseSizePx = (if (isPurple) 7.4f else 5.5f) * density * cfg.sizeScale
        p.startAngleDeg = Random.nextFloat() * 24f - 12f
        p.spinDeg = (Random.nextFloat() - 0.5f) * 95f
        p.maxAlpha = (cfg.opacity * 0.94f).coerceAtMost(1f)

        postInvalidateOnAnimation()
    }

    fun clearAllEffects() {
        for (b in avatarPool) b.active = false
        for (p in particlePool) p.active = false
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
                lastTrailTimeMs[pointerId] = SystemClock.uptimeMillis()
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

        // 1. 绘制周围散开与拖尾的小贴纸粒子（可露丽小蛋糕 / 胖紫星 / 丁香紫兔 / 爱心）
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
            val cx = p.startX + p.targetDx * moveProgress
            val cy = p.startY + p.targetDy * moveProgress

            val scale = if (t < 0.18f) {
                0.35f + (t / 0.18f) * 0.75f
            } else {
                1.10f * (1f - ((t - 0.18f) / 0.82f) * 0.75f)
            }
            val alphaFactor = if (t < 0.38f) 1f else (1f - (t - 0.38f) / 0.62f)
            val alphaInt = (p.maxAlpha * alphaFactor * 255f).toInt().coerceIn(0, 255)
            if (alphaInt <= 2) continue

            val rot = p.startAngleDeg + p.spinDeg * moveProgress
            drawStickerParticle(canvas, p.shape, p.color, cx, cy, p.baseSizePx * scale, rot, alphaInt, highContrast, isPurple)
        }

        // 2. 绘制主角（Q 版露思手账贴纸 或 粉色小兔子）
        for (b in avatarPool) {
            if (!b.active) continue
            val elapsed = now - b.startTimeMs
            if (elapsed >= b.durationMs) {
                b.active = false
                continue
            }
            hasActiveAnimation = true
            val t = (elapsed.toFloat() / b.durationMs.toFloat()).coerceIn(0f, 1f)

            if (t < 0.46f) {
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
        crayonOutline: Boolean
    ) {
        if (radiusPx <= 1f) return

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotationDeg * 0.5f)
        canvas.scale(radiusPx, radiusPx)

        when (shape) {
            SHAPE_CANELE -> {
                // 🍒 可露丽小蛋糕手账贴纸（自带白色贴纸边 + 焦糖棕蛋糕 + 笑脸 + 顶部红樱桃）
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
                // 🐰 丁香紫迷你小兔头手账贴纸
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
}
