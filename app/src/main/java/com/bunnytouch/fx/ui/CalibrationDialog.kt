package com.bunnytouch.fx.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.touch.CoordinateMapper
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 华为平板 2 步点击傻瓜式自动校准全屏弹窗：
 * 必须在小兔子特效服务已运行（即 Shizuku getevent 正在采集中）时打开。
 * 用户依次点击左上角靶点 ① 与右下角靶点 ②，自动对比系统标准触摸坐标与 getevent 原始坐标，
 * 一键推导出当前平板的最优轴向参数（swapXY / invertX / invertY）。
 */
class CalibrationDialog(
    context: Context,
    private val onCalibrated: () -> Unit
) : Dialog(context, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {

    private val collectedPairs = mutableListOf<CoordinateMapper.CalibrationPair>()
    private var stepIndex = 0
    private var waitingSample = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        setContentView(CalibrationCanvasView(context))
    }

    private inner class CalibrationCanvasView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint().apply {
            color = Color.argb(215, 42, 22, 30)
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f * density
            color = 0xFFFF7EA5.toInt()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFFB6C8.toInt()
        }
        private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 18f * density
            isFakeBoldText = true
        }
        private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFFD9E5.toInt()
            textAlign = Paint.Align.CENTER
            textSize = 14f * density
        }

        private fun currentTargetCenter(): Pair<Float, Float> {
            val w = width.coerceAtLeast(1).toFloat()
            val h = height.coerceAtLeast(1).toFloat()
            return if (stepIndex == 0) {
                (w * 0.22f) to (h * 0.25f)
            } else {
                (w * 0.78f) to (h * 0.75f)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

            val cx = width / 2f
            val cy = height / 2f
            val title = if (stepIndex == 0) {
                "第 1 / 2 步：请精准点击【左上角粉色靶心 ①】"
            } else {
                "第 2 / 2 步：请精准点击【右下角粉色靶心 ②】"
            }
            canvas.drawText(title, cx, cy - 12f * density, whitePaint)
            canvas.drawText(
                "将自动对比系统触控与 getevent 原始坐标，修正华为平板横竖屏轴向",
                cx,
                cy + 18f * density,
                subTextPaint
            )
            canvas.drawText("（按返回键可随时取消）", cx, cy + 44f * density, subTextPaint)

            val (tx, ty) = currentTargetCenter()
            val outerR = 34f * density
            val innerR = 13f * density

            ringPaint.color = Color.WHITE
            ringPaint.strokeWidth = 6f * density
            canvas.drawCircle(tx, ty, outerR, ringPaint)

            ringPaint.color = 0xFFFF7EA5.toInt()
            ringPaint.strokeWidth = 3.5f * density
            canvas.drawCircle(tx, ty, outerR, ringPaint)

            dotPaint.color = 0xFFFF7EA5.toInt()
            canvas.drawCircle(tx, ty, innerR, dotPaint)

            whitePaint.textSize = 15f * density
            canvas.drawText(if (stepIndex == 0) "1" else "2", tx, ty + 5.5f * density, whitePaint)
            whitePaint.textSize = 18f * density
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_DOWN || waitingSample) {
                return true
            }
            val (tx, ty) = currentTargetCenter()
            val distToTarget = hypot(event.x - tx, event.y - ty)
            if (distToTarget > 85f * density) {
                Toast.makeText(context, "请点击粉色圆圈靶心位置哦 🎯", Toast.LENGTH_SHORT).show()
                return true
            }

            val expectedScreenX = event.rawX
            val expectedScreenY = event.rawY
            val tapTimestamp = SystemClock.uptimeMillis()
            waitingSample = true

            // 延迟 55ms 等待 Shizuku getevent 跨进程采样到达
            postDelayed({
                waitingSample = false
                val rawSample = BunnyPrefs.latestRawDownSample
                if (rawSample == null || abs(rawSample.timestampMs - tapTimestamp) > 800L) {
                    Toast.makeText(
                        context,
                        "未收到 Shizuku 底层触控数据，请确认特效开关处于开启状态",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@postDelayed
                }

                collectedPairs.add(
                    CoordinateMapper.CalibrationPair(
                        rawNormX = rawSample.normX,
                        rawNormY = rawSample.normY,
                        rawWidth = rawSample.rawWidth,
                        rawHeight = rawSample.rawHeight,
                        expectedScreenX = expectedScreenX,
                        expectedScreenY = expectedScreenY
                    )
                )

                if (stepIndex == 0) {
                    stepIndex = 1
                    invalidate()
                } else {
                    finishCalibration()
                }
            }, 55L)

            return true
        }
    }

    private fun finishCalibration() {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0

        var realW = context.resources.displayMetrics.widthPixels
        var realH = context.resources.displayMetrics.heightPixels
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            realW = bounds.width()
            realH = bounds.height()
        } else if (display != null) {
            val out = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(out)
            realW = out.widthPixels
            realH = out.heightPixels
        }

        val oldSettings = BunnyPrefs.load(context)
        val solved = CoordinateMapper.solveBestCalibration(
            samples = collectedPairs,
            screenWidth = realW,
            screenHeight = realH,
            displayRotation = rotation,
            autoAlignAspect = oldSettings.autoAlignAspect
        )

        val updated = oldSettings.copy(
            swapXY = solved.swapXY,
            invertX = solved.invertX,
            invertY = solved.invertY
        )
        BunnyPrefs.save(context, updated)
        onCalibrated()
        Toast.makeText(
            context,
            "校准完成！小兔子现已精准对齐指尖 🐰✨",
            Toast.LENGTH_LONG
        ).show()
        dismiss()
    }
}
