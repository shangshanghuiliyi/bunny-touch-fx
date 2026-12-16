package com.bunnytouch.fx.touch

import android.view.Surface

/**
 * 坐标变换微调参数（支持华为 MatePad 原生横屏/竖屏自动适配 + 手动/一键自动校准）
 */
data class CalibrationParams(
    val autoAlignAspect: Boolean = true,
    val swapXY: Boolean = false,
    val invertX: Boolean = false,
    val invertY: Boolean = false
)

/**
 * 换算后的当前屏幕像素坐标
 */
data class ScreenPoint(
    val x: Float,
    val y: Float
)

/**
 * 华为平板 HarmonyOS 4.x 触控原始坐标 -> 屏幕真实像素坐标精准换算器
 *
 * ===================== 坐标换算原理详细说明 =====================
 * 1. 【硬件原始归一化】：
 *    `getevent` 输出的 `(rawX, rawY)` 始终固定在触控芯片的物理坐标系 `[minX..maxX, minY..maxY]`，
 *    不会随平板旋转而改变。我们先将其归一化到 `[0.0, 1.0]` 区间 `(nx, ny)`。
 *
 * 2. 【华为平板原生横屏 vs 触控芯片贴装方向自动对齐 (autoAlignAspect)】：
 *    普通手机的 `Display.rotation == ROTATION_0` 均为竖屏（宽 < 高）；
 *    但许多华为 MatePad 的 `ROTATION_0` 是原生横屏（例如自然分辨率 2560x1600，宽 > 高），
 *    而部分批次触控 IC 的 X 轴却对应短边（例如 maxX=1599, maxY=2559，宽 < 高），即硬件存在 90° 贴装偏转。
 *    - 我们先根据当前 `screenWidth, screenHeight` 和 `rotation` 反推出设备在 `ROTATION_0` 下的自然分辨率
 *      `(naturalWidth, naturalHeight)`；
 *    - 若 `autoAlignAspect == true` 且自然屏幕宽高大小关系与触控芯片 `(rawSpanX, rawSpanY)` 相反，
 *      则自动对触控归一化坐标执行一次 90° 对齐变换 `(nx, ny) -> (1 - ny, nx)`（同时可叠加用户的校准开关）。
 *
 * 3. 【根据 Display.rotation 旋转到当前屏幕方向】：
 *    Android 定义 `ROTATION_90` 为设备相对 `ROTATION_0` **逆时针旋转 90°**：
 *    - `ROTATION_0`   (0°)  : `rotX = natX`,       `rotY = natY`
 *    - `ROTATION_90`  (90°) : 原右上角 `(1, 0)` 变为新左上角 `(0, 0)` -> `rotX = natY`,       `rotY = 1 - natX`
 *    - `ROTATION_180` (180°): 原右下角 `(1, 1)` 变为新左上角 `(0, 0)` -> `rotX = 1 - natX`,   `rotY = 1 - natY`
 *    - `ROTATION_270` (270°): 原左下角 `(0, 1)` 变为新左上角 `(0, 0)` -> `rotX = 1 - natY`,   `rotY = natX`
 *
 * 4. 【像素缩放】：
 *    最终乘以当前方向下的屏幕真实物理像素 `(screenWidth, screenHeight)` 得到 `(screenX, screenY)`。
 * ===============================================================
 */
object CoordinateMapper {

    fun mapToScreen(
        rawX: Int,
        rawY: Int,
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int,
        screenWidth: Int,
        screenHeight: Int,
        displayRotation: Int,
        calibration: CalibrationParams = CalibrationParams()
    ): ScreenPoint {
        val spanX = (maxX - minX).coerceAtLeast(1).toFloat()
        val spanY = (maxY - minY).coerceAtLeast(1).toFloat()

        // 第一步：归一化到 [0, 1]
        var nx = ((rawX - minX).toFloat() / spanX).coerceIn(0f, 1f)
        var ny = ((rawY - minY).toFloat() / spanY).coerceIn(0f, 1f)

        // 第二步：确定设备在 ROTATION_0 下的自然物理宽高
        val isRotated90Or270 =
            displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
        val naturalWidth = if (isRotated90Or270) screenHeight else screenWidth
        val naturalHeight = if (isRotated90Or270) screenWidth else screenHeight

        // 若开启自动宽高比对齐，检测触控芯片长短边是否与屏幕自然方向长短边呈 90° 错位
        if (calibration.autoAlignAspect && naturalWidth != naturalHeight && spanX != spanY) {
            val naturalIsLandscape = naturalWidth > naturalHeight
            val sensorIsLandscape = spanX > spanY
            if (naturalIsLandscape != sensorIsLandscape) {
                val alignedX = 1f - ny
                val alignedY = nx
                nx = alignedX
                ny = alignedY
            }
        }

        // 第三步：应用用户自定义或“2 步自动校准”求出的轴向修正（共可表达全部 8 种二维正交对称变换）
        if (calibration.swapXY) {
            val tmp = nx
            nx = ny
            ny = tmp
        }
        if (calibration.invertX) {
            nx = 1f - nx
        }
        if (calibration.invertY) {
            ny = 1f - ny
        }

        // 第四步：从 ROTATION_0 自然方向投影到平板当前的横竖屏方向
        val rotNormX: Float
        val rotNormY: Float
        when (displayRotation) {
            Surface.ROTATION_90 -> {
                rotNormX = ny
                rotNormY = 1f - nx
            }
            Surface.ROTATION_180 -> {
                rotNormX = 1f - nx
                rotNormY = 1f - ny
            }
            Surface.ROTATION_270 -> {
                rotNormX = 1f - ny
                rotNormY = nx
            }
            else -> { // Surface.ROTATION_0
                rotNormX = nx
                rotNormY = ny
            }
        }

        return ScreenPoint(
            x = (rotNormX * screenWidth).coerceIn(0f, screenWidth.toFloat()),
            y = (rotNormY * screenHeight).coerceIn(0f, screenHeight.toFloat())
        )
    }

    /**
     * “2 步傻瓜式自动校准”求解器：
     * 用户在屏幕上依次点击两个不同对角位置（例如左上靶点与右下靶点），
     * 我们同时记录 Android 系统标准 `MotionEvent(rawX, rawY)` 与 Shizuku `getevent` 的归一化采样，
     * 穷举全部 8 种对称组合 `(swapXY × invertX × invertY)`，选出像素误差最小的一组最优校准参数！
     */
    fun solveBestCalibration(
        samples: List<CalibrationPair>,
        screenWidth: Int,
        screenHeight: Int,
        displayRotation: Int,
        autoAlignAspect: Boolean = true
    ): CalibrationParams {
        if (samples.isEmpty()) return CalibrationParams(autoAlignAspect = autoAlignAspect)

        var bestParams = CalibrationParams(autoAlignAspect = autoAlignAspect)
        var bestError = Float.MAX_VALUE

        for (swap in listOf(false, true)) {
            for (invX in listOf(false, true)) {
                for (invY in listOf(false, true)) {
                    val candidate = CalibrationParams(
                        autoAlignAspect = autoAlignAspect,
                        swapXY = swap,
                        invertX = invX,
                        invertY = invY
                    )
                    var totalErr = 0f
                    for (s in samples) {
                        val exactMapped = mapNormalizedSample(
                            normX = s.rawNormX,
                            normY = s.rawNormY,
                            rawWidth = s.rawWidth,
                            rawHeight = s.rawHeight,
                            screenWidth = screenWidth,
                            screenHeight = screenHeight,
                            displayRotation = displayRotation,
                            calibration = candidate
                        )
                        val dx = exactMapped.x - s.expectedScreenX
                        val dy = exactMapped.y - s.expectedScreenY
                        totalErr += dx * dx + dy * dy
                    }
                    if (totalErr < bestError) {
                        bestError = totalErr
                        bestParams = candidate
                    }
                }
            }
        }
        return bestParams
    }

    private fun mapNormalizedSample(
        normX: Float,
        normY: Float,
        rawWidth: Int,
        rawHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        displayRotation: Int,
        calibration: CalibrationParams
    ): ScreenPoint {
        val maxX = rawWidth.coerceAtLeast(1)
        val maxY = rawHeight.coerceAtLeast(1)
        return mapToScreen(
            rawX = (normX * maxX).toInt(),
            rawY = (normY * maxY).toInt(),
            minX = 0,
            maxX = maxX,
            minY = 0,
            maxY = maxY,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            displayRotation = displayRotation,
            calibration = calibration
        )
    }

    data class CalibrationPair(
        val rawNormX: Float,
        val rawNormY: Float,
        val rawWidth: Int,
        val rawHeight: Int,
        val expectedScreenX: Float,
        val expectedScreenY: Float
    )
}
