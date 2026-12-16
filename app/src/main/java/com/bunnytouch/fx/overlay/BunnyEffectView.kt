package com.bunnytouch.fx.overlay

import android.annotation.SuppressLint
import android.content.Context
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
import com.bunnytouch.fx.config.EffectSettings
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * 纯 Canvas 矢量绘制的高帧率（60fps/120fps 自适应）粉色小兔子 + 星星爱心粒子特效视图。
 *
 * 既可作为全屏 `TYPE_APPLICATION_OVERLAY` 穿透悬浮窗使用，
 * 也可直接嵌入主界面的“点这里测试特效”预览框（开启 `interactivePreview = true`）免权限实时体验。
 *
 * 性能优化：
 * - 对象池复用（BunnyNode 池 + ParticleNode 池），连续音游多指连点零 GC 内存抖动；
 * - 所有矢量 `Path` 与 `Paint` 均在初始化阶段预构建，`onDraw` 内零对象分配；
 * - 无活跃动画时自动休眠停止帧刷新，空闲状态 0% CPU 占用。
 */
class BunnyEffectView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val MAX_BUNNIES = 64
        private const val MAX_PARTICLES = 320

        // 粒子形状枚举
        private const val SHAPE_HEART = 0
        private const val SHAPE_STAR_4 = 1
        private const val SHAPE_STAR_5 = 2

        // 视觉配色规范
        private const val COLOR_BUNNY_FILL = 0xFFFFB6C8.toInt()     // 马卡龙粉主色
        private const val COLOR_BUNNY_STROKE = 0xFFFF7EA5.toInt()   // 莓果粉描边
        private const val COLOR_INNER_EAR = 0xFFFFD9E3.toInt()      // 内耳淡粉
        private const val COLOR_BLUSH = 0xFFFF8FAB.toInt()          // 腮红粉
        private const val COLOR_NOSE = 0xFFFF6B98.toInt()           // 小鼻头粉
        private const val COLOR_EYE_MOUTH = 0xFF3D232A.toInt()      // 深可可棕圆豆豆眼与 ω 小嘴

        private val PARTICLE_COLORS = intArrayOf(
            0xFFFF7EA5.toInt(), // 甜心粉
            0xFFFF9EBB.toInt(), // 樱花粉
            0xFFFFD43B.toInt(), // 暖金星光黄
            0xFFFFE373.toInt(), // 奶油淡黄
            0xFFFFB6C8.toInt(), // 马卡龙粉
            0xFFFFC2D4.toInt()  // 蜜桃粉
        )
    }

    private class BunnyNode {
        var active = false
        var startX = 0f
        var startY = 0f
        var startTimeMs = 0L
        var durationMs = 720
        var baseRadiusPx = 42f
        var maxAlpha = 0.94f
        var tiltDeg = 0f
        var floatDistancePx = 36f
    }

    private class ParticleNode {
        var active = false
        var shape = SHAPE_HEART
        var color = COLOR_BUNNY_STROKE
        var startX = 0f
        var startY = 0f
        var targetDx = 0f
        var targetDy = 0f
        var startTimeMs = 0L
        var durationMs = 680
        var baseSizePx = 14f
        var startAngleDeg = 0f
        var spinDeg = 90f
        var maxAlpha = 0.94f
    }

    private val density = resources.displayMetrics.density
    private val overshoot = OvershootInterpolator(2.55f)
    private val windowLocation = IntArray(2)

    private val bunnyPool = Array(MAX_BUNNIES) { BunnyNode() }
    private var bunnyCursor = 0

    private val particlePool = Array(MAX_PARTICLES) { ParticleNode() }
    private var particleCursor = 0

    // 记录每个触控槽位上次生成滑动拖尾的位置与时间
    private val lastTrailX = FloatArray(128) { Float.NaN }
    private val lastTrailY = FloatArray(128) { Float.NaN }
    private val lastTrailTimeMs = LongArray(128)

    @Volatile
    var effectSettings: EffectSettings = EffectSettings()

    /**
     * 是否作为主界面“点这里测试特效”交互预览区直接响应触摸
     */
    var interactivePreview: Boolean = false

    /**
     * 预览区点击回调（可选，方便 UI 提示用户已触发多指预览）
     */
    var onPreviewTapListener: (() -> Unit)? = null

    // ==================== 预构建矢量路径（基于单位半径 R = 100 的局部坐标系） ====================
    private val leftEarOuterPath = Path()
    private val rightEarOuterPath = Path()
    private val leftEarInnerPath = Path()
    private val rightEarInnerPath = Path()
    private val headRect = RectF(-76f, -46f, 76f, 74f)
    private val mouthPath = Path()
    private val heartUnitPath = Path()
    private val star4UnitPath = Path()
    private val star5UnitPath = Path()

    // ==================== 预构建画笔（onDraw 零分配） ====================
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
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
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    init {
        buildUnitVectorPaths()
    }

    private fun buildUnitVectorPaths() {
        // 圆润 Q 萌左兔耳（微向外歪）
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

        // 圆润 Q 萌右兔耳（微向外歪）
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

        // 可爱的 “ω” 形小嘴巴
        mouthPath.apply {
            reset()
            moveTo(-17f, 25f)
            quadTo(-9f, 38f, 0f, 26f)
            quadTo(9f, 38f, 17f, 25f)
        }

        // 单位爱心路径（半径约 1.0）
        heartUnitPath.apply {
            reset()
            moveTo(0f, 0.88f)
            cubicTo(-1.12f, 0.18f, -1.05f, -0.78f, -0.48f, -0.82f)
            cubicTo(-0.18f, -0.84f, 0f, -0.56f, 0f, -0.38f)
            cubicTo(0f, -0.56f, 0.18f, -0.84f, 0.48f, -0.82f)
            cubicTo(1.05f, -0.78f, 1.12f, 0.18f, 0f, 0.88f)
            close()
        }

        // 单位四角星光（Bling 闪星）路径
        star4UnitPath.apply {
            reset()
            moveTo(0f, -1.05f)
            quadTo(0.16f, -0.16f, 1.05f, 0f)
            quadTo(0.16f, 0.16f, 0f, 1.05f)
            quadTo(-0.16f, 0.16f, -1.05f, 0f)
            quadTo(-0.16f, -0.16f, 0f, -1.05f)
            close()
        }

        // 单位圆润五角星路径
        star5UnitPath.apply {
            reset()
            val outerR = 1.0f
            val innerR = 0.46f
            var angle = -Math.PI / 2.0
            val step = Math.PI / 5.0
            for (i in 0 until 10) {
                val r = if (i % 2 == 0) outerR else innerR
                val px = (cos(angle) * r).toFloat()
                val py = (sin(angle) * r).toFloat()
                if (i == 0) moveTo(px, py) else lineTo(px, py)
                angle += step
            }
            close()
        }
    }

    /**
     * 在屏幕绝对物理坐标 `(screenX, screenY)` 触发一次小兔子点击特效（供全屏悬浮窗调用）。
     * 自动减去悬浮窗在屏幕上的真实起始偏移，避免刘海/状态栏导致 1~2mm 坐标偏差。
     */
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

    /**
     * 在屏幕绝对物理坐标 `(screenX, screenY)` 处理手指滑动拖尾（供全屏悬浮窗调用）。
     */
    fun triggerMoveAtScreen(slot: Int, screenX: Float, screenY: Float) {
        if (!effectSettings.trailEnabled) return
        getLocationOnScreen(windowLocation)
        val localX = screenX - windowLocation[0]
        val localY = screenY - windowLocation[1]
        triggerMoveLocal(slot, localX, localY)
    }

    /**
     * 手指抬起时清理该槽位的滑动轨迹锚点
     */
    fun triggerUp(slot: Int) {
        val clampedSlot = slot.coerceIn(0, lastTrailX.lastIndex)
        lastTrailX[clampedSlot] = Float.NaN
        lastTrailY[clampedSlot] = Float.NaN
    }

    /**
     * 在当前 View 内部坐标 `(localX, localY)` 触发一次完整的小兔子 + 星星爱心爆发动画
     */
    fun triggerTapLocal(localX: Float, localY: Float) {
        val cfg = effectSettings
        val now = SystemClock.uptimeMillis()
        val baseBunnyRadius = 25f * density * cfg.sizeScale

        // 1. 从对象池分配一个小兔子实例
        val bunny = bunnyPool[bunnyCursor]
        bunnyCursor = (bunnyCursor + 1) % MAX_BUNNIES
        bunny.active = true
        bunny.startX = localX
        bunny.startY = localY
        bunny.startTimeMs = now
        bunny.durationMs = cfg.durationMs
        bunny.baseRadiusPx = baseBunnyRadius
        bunny.maxAlpha = cfg.opacity
        bunny.tiltDeg = (Random.nextFloat() - 0.5f) * 14f // ±7° 俏皮微歪头
        bunny.floatDistancePx = 20f * density * cfg.sizeScale

        // 2. 在兔头周围生成 7 颗放射状散开的小爱心与小星星粒子
        val particleCount = 7
        val angleStep = (Math.PI * 2.0) / particleCount
        val baseAngleOffset = Random.nextDouble(0.0, Math.PI * 2.0)

        for (i in 0 until particleCount) {
            val jitter = (Random.nextDouble() - 0.5) * 0.42
            val angle = baseAngleOffset + i * angleStep + jitter
            val dist = baseBunnyRadius * (1.45f + Random.nextFloat() * 0.72f)
            val p = nextParticle()
            p.active = true
            p.shape = when (i % 3) {
                0 -> SHAPE_HEART
                1 -> SHAPE_STAR_4
                else -> SHAPE_STAR_5
            }
            p.color = if (p.shape == SHAPE_HEART) {
                if (i % 2 == 0) 0xFFFF7EA5.toInt() else 0xFFFF9BB8.toInt()
            } else {
                if (i % 2 == 0) 0xFFFFD43B.toInt() else 0xFFFFE57F.toInt()
            }
            p.startX = localX + (cos(angle) * baseBunnyRadius * 0.35f).toFloat()
            p.startY = localY + (sin(angle) * baseBunnyRadius * 0.35f).toFloat()
            p.targetDx = (cos(angle) * dist).toFloat()
            p.targetDy = (sin(angle) * dist).toFloat() - 8f * density * cfg.sizeScale
            p.startTimeMs = now
            p.durationMs = (cfg.durationMs * (0.82f + Random.nextFloat() * 0.22f)).toInt()
            p.baseSizePx = (6.8f + Random.nextFloat() * 3.4f) * density * cfg.sizeScale
            p.startAngleDeg = Random.nextFloat() * 40f - 20f
            p.spinDeg = (if (Random.nextBoolean()) 1f else -1f) * (55f + Random.nextFloat() * 75f)
            p.maxAlpha = cfg.opacity
        }

        postInvalidateOnAnimation()
    }

    /**
     * 在手指滑动轨迹上洒出轻盈的小星星与小爱心跟手拖尾
     */
    fun triggerMoveLocal(slot: Int, localX: Float, localY: Float) {
        val cfg = effectSettings
        if (!cfg.trailEnabled) return

        val idx = slot.coerceIn(0, lastTrailX.lastIndex)
        val now = SystemClock.uptimeMillis()
        val prevX = lastTrailX[idx]
        val prevY = lastTrailY[idx]

        if (!prevX.isNaN() && !prevY.isNaN()) {
            val dist = hypot(localX - prevX, localY - prevY)
            val minStepPx = 13f * density
            if (dist < minStepPx && (now - lastTrailTimeMs[idx] < 36L || dist < 5f * density)) {
                return
            }
        }

        lastTrailX[idx] = localX
        lastTrailY[idx] = localY
        lastTrailTimeMs[idx] = now

        val p = nextParticle()
        p.active = true
        p.shape = when (Random.nextInt(3)) {
            0 -> SHAPE_HEART
            1 -> SHAPE_STAR_4
            else -> SHAPE_STAR_5
        }
        p.color = PARTICLE_COLORS[Random.nextInt(PARTICLE_COLORS.size)]
        val spread = 14f * density * cfg.sizeScale
        p.startX = localX + (Random.nextFloat() - 0.5f) * 6f * density
        p.startY = localY + (Random.nextFloat() - 0.5f) * 6f * density
        p.targetDx = (Random.nextFloat() - 0.5f) * spread * 1.6f
        p.targetDy = -spread * (0.5f + Random.nextFloat() * 0.8f)
        p.startTimeMs = now
        p.durationMs = (cfg.durationMs * 0.62f).toInt().coerceAtLeast(320)
        p.baseSizePx = (5.4f + Random.nextFloat() * 2.8f) * density * cfg.sizeScale
        p.startAngleDeg = Random.nextFloat() * 30f - 15f
        p.spinDeg = (Random.nextFloat() - 0.5f) * 140f
        p.maxAlpha = (cfg.opacity * 0.9f).coerceAtMost(1f)

        postInvalidateOnAnimation()
    }

    fun clearAllEffects() {
        for (b in bunnyPool) b.active = false
        for (p in particlePool) p.active = false
        invalidate()
    }

    private fun nextParticle(): ParticleNode {
        val node = particlePool[particleCursor]
        particleCursor = (particleCursor + 1) % MAX_PARTICLES
        return node
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactivePreview) {
            return false
        }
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

        // 1. 先绘制放射与拖尾粒子（位于小兔子下层与周围，层次分明）
        for (p in particlePool) {
            if (!p.active) continue
            val elapsed = now - p.startTimeMs
            if (elapsed >= p.durationMs) {
                p.active = false
                continue
            }
            hasActiveAnimation = true
            val t = (elapsed.toFloat() / p.durationMs.toFloat()).coerceIn(0f, 1f)
            // Ease-out 放射位移曲线：初速度轻快，末端柔和停驻
            val moveProgress = 1f - (1f - t) * (1f - t) * (1f - t)
            val cx = p.startX + p.targetDx * moveProgress
            val cy = p.startY + p.targetDy * moveProgress

            // 前 18% 快速放大，随后逐渐缩小至 0.22f
            val scale = if (t < 0.18f) {
                0.35f + (t / 0.18f) * 0.75f
            } else {
                1.10f * (1f - ((t - 0.18f) / 0.82f) * 0.78f)
            }
            val alphaFactor = if (t < 0.35f) 1f else (1f - (t - 0.35f) / 0.65f)
            val alphaInt = (p.maxAlpha * alphaFactor * 255f).toInt().coerceIn(0, 255)
            if (alphaInt <= 2) continue

            val rot = p.startAngleDeg + p.spinDeg * moveProgress
            drawParticle(canvas, p.shape, p.color, cx, cy, p.baseSizePx * scale, rot, alphaInt, highContrast)
        }

        // 2. 绘制主角：Q 弹粉色小兔子头像 + 指尖精准落点涟漪圈
        for (b in bunnyPool) {
            if (!b.active) continue
            val elapsed = now - b.startTimeMs
            if (elapsed >= b.durationMs) {
                b.active = false
                continue
            }
            hasActiveAnimation = true
            val t = (elapsed.toFloat() / b.durationMs.toFloat()).coerceIn(0f, 1f)

            // (a) 指尖精确点击点涟漪光圈（前 48% 时间显示，方便观众看清精确点击像素点）
            if (t < 0.48f) {
                val rt = t / 0.48f
                val rippleR = b.baseRadiusPx * (0.28f + rt * 0.92f)
                val rippleAlpha = ((1f - rt) * b.maxAlpha * 185f).toInt().coerceIn(0, 255)
                if (highContrast) {
                    ripplePaint.color = Color.argb((rippleAlpha * 0.85f).toInt(), 255, 255, 255)
                    ripplePaint.strokeWidth = 4.2f * density
                    canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
                }
                ripplePaint.color = applyAlpha(COLOR_BUNNY_STROKE, rippleAlpha)
                ripplePaint.strokeWidth = 2.2f * density
                canvas.drawCircle(b.startX, b.startY, rippleR, ripplePaint)
            }

            // (b) “啵”的 Q 弹缩放曲线：OvershootInterpolator 从 0.2f -> ~1.16f -> 回弹 1.0f
            val scale = if (t < 0.44f) {
                val popT = (t / 0.44f).coerceIn(0f, 1f)
                0.20f + 0.80f * overshoot.getInterpolation(popT)
            } else {
                val tailT = (t - 0.44f) / 0.56f
                1.00f - 0.08f * tailT
            }

            // (c) 轻盈上浮与平滑淡出
            val floatProgress = 1f - (1f - t) * (1f - t)
            val cy = b.startY - b.floatDistancePx * floatProgress
            val alphaFactor = if (t < 0.52f) {
                1f
            } else {
                val fadeT = (t - 0.52f) / 0.48f
                (1f - fadeT) * (1f - fadeT)
            }
            val alphaInt = (b.maxAlpha * alphaFactor * 255f).toInt().coerceIn(0, 255)
            if (alphaInt <= 2) continue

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

        if (hasActiveAnimation) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawParticle(
        canvas: Canvas,
        shape: Int,
        color: Int,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        rotationDeg: Float,
        alpha: Int,
        highContrastHalo: Boolean
    ) {
        if (radiusPx <= 0.5f) return
        val unitPath = when (shape) {
            SHAPE_HEART -> heartUnitPath
            SHAPE_STAR_4 -> star4UnitPath
            else -> star5UnitPath
        }

        canvas.save()
        canvas.translate(cx, cy)
        // 四角闪星保持灵动微旋，爱心与五角星跟随旋转
        canvas.rotate(if (shape == SHAPE_HEART) rotationDeg * 0.45f else rotationDeg)
        canvas.scale(radiusPx, radiusPx)

        if (highContrastHalo) {
            haloPaint.color = Color.argb((alpha * 0.85f).toInt().coerceIn(0, 255), 255, 255, 255)
            haloPaint.strokeWidth = (2.2f * density / radiusPx).coerceAtMost(0.45f)
            canvas.drawPath(unitPath, haloPaint)
        }

        fillPaint.color = applyAlpha(color, alpha)
        canvas.drawPath(unitPath, fillPaint)
        canvas.restore()
    }

    /**
     * 在单位坐标系（R = 100）中绘制圆润 Q 萌的马卡龙粉小兔子头像
     */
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

        // 可选：腾讯会议视频流增强——柔白高亮外轮廓（让浅色/复杂背景下的粉色兔头依旧清晰可辨）
        if (highContrastHalo) {
            haloPaint.color = Color.argb((alpha * 0.90f).toInt().coerceIn(0, 255), 255, 255, 255)
            haloPaint.strokeWidth = 15.5f
            canvas.drawPath(leftEarOuterPath, haloPaint)
            canvas.drawPath(rightEarOuterPath, haloPaint)
            canvas.drawOval(headRect, haloPaint)
        }

        // 1. 左右外耳填充 + 莓果粉描边
        fillPaint.color = applyAlpha(COLOR_BUNNY_FILL, alpha)
        strokePaint.color = applyAlpha(COLOR_BUNNY_STROKE, alpha)
        strokePaint.strokeWidth = 7.2f

        canvas.drawPath(leftEarOuterPath, fillPaint)
        canvas.drawPath(leftEarOuterPath, strokePaint)
        canvas.drawPath(rightEarOuterPath, fillPaint)
        canvas.drawPath(rightEarOuterPath, strokePaint)

        // 2. 内耳淡粉填充 (#FFD9E3)
        fillPaint.color = applyAlpha(COLOR_INNER_EAR, alpha)
        canvas.drawPath(leftEarInnerPath, fillPaint)
        canvas.drawPath(rightEarInnerPath, fillPaint)

        // 3. 圆润包子脸兔头填充 (#FFB6C8) + 描边 (#FF7EA5)
        fillPaint.color = applyAlpha(COLOR_BUNNY_FILL, alpha)
        canvas.drawOval(headRect, fillPaint)
        canvas.drawOval(headRect, strokePaint)

        // 4. 粉嫩椭圆腮红 (#FF8FAB)
        val blushAlpha = (alpha * 0.88f).toInt().coerceIn(0, 255)
        fillPaint.color = applyAlpha(COLOR_BLUSH, blushAlpha)
        canvas.drawOval(-56f, 15f, -30f, 33f, fillPaint)
        canvas.drawOval(30f, 15f, 56f, 33f, fillPaint)

        // 5. 深棕圆豆豆眼 (#3D232A) + 灵动白色高光点
        fillPaint.color = applyAlpha(COLOR_EYE_MOUTH, alpha)
        canvas.drawOval(-35f, -6f, -19f, 13f, fillPaint)
        canvas.drawOval(19f, -6f, 35f, 13f, fillPaint)

        fillPaint.color = Color.argb(alpha, 255, 255, 255)
        canvas.drawCircle(-29.5f, -0.5f, 3.3f, fillPaint)
        canvas.drawCircle(24.5f, -0.5f, 3.3f, fillPaint)

        // 6. 迷你粉色小鼻头 + “ω” 形可爱小嘴巴
        fillPaint.color = applyAlpha(COLOR_NOSE, alpha)
        canvas.drawOval(-5.5f, 12f, 5.5f, 19.5f, fillPaint)

        strokePaint.color = applyAlpha(COLOR_EYE_MOUTH, alpha)
        strokePaint.strokeWidth = 5.6f
        canvas.drawPath(mouthPath, strokePaint)

        canvas.restore()
    }

    private fun applyAlpha(rgbColor: Int, alpha: Int): Int {
        return (rgbColor and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)
    }
}
