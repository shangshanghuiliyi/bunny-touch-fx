package com.bunnytouch.fx

import android.view.Surface
import com.bunnytouch.fx.touch.CalibrationParams
import com.bunnytouch.fx.touch.CoordinateMapper
import com.bunnytouch.fx.touch.DeviceTouchStreamTracker
import com.bunnytouch.fx.touch.GetEventParser
import com.bunnytouch.fx.touch.InputDeviceSpec
import com.bunnytouch.fx.touch.ParsedTouchEvent
import com.bunnytouch.fx.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchEngineUnitTest {

    @Test
    fun testParseHuaweiMatePadDevicesWithStylusAndFilterSensors() {
        val sampleProbe = """
            add device 1: /dev/input/event0
              name:     "hisi_pmic_pwrkey"
              events:
                KEY (0001): 0074
            add device 2: /dev/input/event2
              name:     "accelerometer_sensor"
              events:
                ABS (0003): 0000  : value 0, min -32768, max 32767, fuzz 0, flat 0, resolution 0
                            0001  : value 0, min -32768, max 32767, fuzz 0, flat 0, resolution 0
                            0002  : value 0, min -32768, max 32767, fuzz 0, flat 0, resolution 0
            add device 3: /dev/input/event4
              name:     "thp_input"
              events:
                KEY (0001): 014a
                ABS (0003): 002f  : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                            0035  : value 0, min 0, max 2559, fuzz 0, flat 0, resolution 0
                            0036  : value 0, min 0, max 1599, fuzz 0, flat 0, resolution 0
                            0039  : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_DIRECT
            add device 4: /dev/input/event5
              name:     "huawei,stylus"
              events:
                KEY (0001): 0140  014a
                ABS (0003): 0000  : value 0, min 0, max 25599, fuzz 0, flat 0, resolution 0
                            0001  : value 0, min 0, max 15999, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_DIRECT
            add device 5: /dev/input/event6
              name:     "Huawei Magnetic Keyboard Touchpad"
              events:
                KEY (0001): 0110
                ABS (0003): 0035  : value 0, min 0, max 1200, fuzz 0, flat 0, resolution 0
                            0036  : value 0, min 0, max 800, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_POINTER
        """.trimIndent()

        val devices = GetEventParser.parseDevices(sampleProbe)
        assertEquals(2, devices.size)

        val finger = devices[0]
        assertEquals("/dev/input/event4", finger.path)
        assertTrue(finger.isMultiTouch)
        assertEquals(0, finger.minX)
        assertEquals(2559, finger.maxX)
        assertEquals(0, finger.minY)
        assertEquals(1599, finger.maxY)

        val stylus = devices[1]
        assertEquals("/dev/input/event5", stylus.path)
        assertFalse(stylus.isMultiTouch)
        assertEquals(25599, stylus.maxX)
        assertEquals(15999, stylus.maxY)
    }

    @Test
    fun testMultiTouchSlotZeroRetentionAndTwoFingerInterleavedTaps() {
        val spec = InputDeviceSpec(
            path = "/dev/input/event4",
            name = "thp_input",
            minX = 0,
            maxX = 2559,
            minY = 0,
            maxY = 1599,
            isMultiTouch = true
        )
        val tracker = DeviceTouchStreamTracker(spec)

        // 第一指在默认 Slot 0 按下（内核不显式发送 ABS_MT_SLOT 0）
        assertTrue(tracker.processLine("0003 0039 00000065").isEmpty()) // TRACKING_ID = 101
        assertTrue(tracker.processLine("0003 0035 00000500").isEmpty()) // X = 0x500 (1280)
        assertTrue(tracker.processLine("0003 0036 00000320").isEmpty()) // Y = 0x320 (800)
        val down1 = tracker.processLine("0000 0000 00000000")
        assertEquals(1, down1.size)
        assertEquals(ParsedTouchEvent.ACTION_DOWN, down1[0].action)
        assertEquals(0, down1[0].slot)
        assertEquals(0x500, down1[0].rawX)
        assertEquals(0x320, down1[0].rawY)

        // 第二指在 Slot 1 同时按下，而第一指滑动
        tracker.processLine("0003 0035 00000520") // Slot 0 X 更新 -> MOVE
        tracker.processLine("0003 002f 00000001") // 切换到 Slot 1
        tracker.processLine("0003 0039 00000066") // TRACKING_ID = 102
        tracker.processLine("0003 0035 00000100") // X = 256
        tracker.processLine("0003 0036 00000200") // Y = 512
        val multiFrame = tracker.processLine("0000 0000 00000000")
        assertEquals(2, multiFrame.size)
        assertEquals(ParsedTouchEvent.ACTION_MOVE, multiFrame[0].action)
        assertEquals(0, multiFrame[0].slot)
        assertEquals(ParsedTouchEvent.ACTION_DOWN, multiFrame[1].action)
        assertEquals(1, multiFrame[1].slot)
        assertEquals(0x100, multiFrame[1].rawX)

        // 两指抬起（测试 ffffffff = -1 不会触发 32 位整数溢出）
        tracker.processLine("0003 0039 ffffffff") // Slot 1 抬起
        tracker.processLine("0003 002f 00000000") // 切回 Slot 0
        tracker.processLine("0003 0039 ffffffff") // Slot 0 抬起
        val upFrame = tracker.processLine("0000 0000 00000000")
        assertEquals(2, upFrame.size)
        assertEquals(ParsedTouchEvent.ACTION_UP, upFrame[0].action)
        assertEquals(ParsedTouchEvent.ACTION_UP, upFrame[1].action)

        // 同一 X 位置快速再次连点（内核省略未变化的 X，仅发 TRACKING_ID 与微调后的 Y）
        tracker.processLine("0003 0039 00000067")
        tracker.processLine("0003 0036 00000322")
        val quickDoubleTap = tracker.processLine("0000 0000 00000000")
        assertEquals(1, quickDoubleTap.size)
        assertEquals(ParsedTouchEvent.ACTION_DOWN, quickDoubleTap[0].action)
        assertEquals(0x520, quickDoubleTap[0].rawX) // 完美保留上次寄存器 X 值
        assertEquals(0x322, quickDoubleTap[0].rawY)
    }

    @Test
    fun testHuaweiMatePadRotationsAndSmartTwoTapCalibration() {
        // 模拟原生横屏华为 MatePad (2560x1600 @ ROTATION_0)
        // 测试 1：ROTATION_0 左上角与右下角
        val p0 = CoordinateMapper.mapToScreen(
            rawX = 640,
            rawY = 400,
            minX = 0,
            maxX = 2560,
            minY = 0,
            maxY = 1600,
            screenWidth = 2560,
            screenHeight = 1600,
            displayRotation = Surface.ROTATION_0
        )
        assertEquals(640f, p0.x, 1f)
        assertEquals(400f, p0.y, 1f)

        // 测试 2：竖屏握持 ROTATION_90 (逆时针旋转 90°，此时屏幕宽高变为 1600x2560)
        // 原右上角 (rawX=2560, rawY=0) 旋转后应当成为新左上角 (0, 0)
        val p90 = CoordinateMapper.mapToScreen(
            rawX = 2560,
            rawY = 0,
            minX = 0,
            maxX = 2560,
            minY = 0,
            maxY = 1600,
            screenWidth = 1600,
            screenHeight = 2560,
            displayRotation = Surface.ROTATION_90
        )
        assertEquals(0f, p90.x, 1f)
        assertEquals(0f, p90.y, 1f)

        // 测试 3：模拟某特殊平板触控芯片 X 与 Y 均反向贴装，验证“2步点击自动校准”能否精准反推
        val actualWeirdHardware = CalibrationParams(
            autoAlignAspect = true,
            swapXY = false,
            invertX = true,
            invertY = true
        )
        val tap1Screen = CoordinateMapper.mapToScreen(
            rawX = 2000,
            rawY = 1200,
            minX = 0,
            maxX = 2560,
            minY = 0,
            maxY = 1600,
            screenWidth = 2560,
            screenHeight = 1600,
            displayRotation = Surface.ROTATION_0,
            calibration = actualWeirdHardware
        )
        val tap2Screen = CoordinateMapper.mapToScreen(
            rawX = 400,
            rawY = 300,
            minX = 0,
            maxX = 2560,
            minY = 0,
            maxY = 1600,
            screenWidth = 2560,
            screenHeight = 1600,
            displayRotation = Surface.ROTATION_0,
            calibration = actualWeirdHardware
        )

        val solved = CoordinateMapper.solveBestCalibration(
            samples = listOf(
                CoordinateMapper.CalibrationPair(
                    rawNormX = 2000f / 2560f,
                    rawNormY = 1200f / 1600f,
                    rawWidth = 2560,
                    rawHeight = 1600,
                    expectedScreenX = tap1Screen.x,
                    expectedScreenY = tap1Screen.y
                ),
                CoordinateMapper.CalibrationPair(
                    rawNormX = 400f / 2560f,
                    rawNormY = 300f / 1600f,
                    rawWidth = 2560,
                    rawHeight = 1600,
                    expectedScreenX = tap2Screen.x,
                    expectedScreenY = tap2Screen.y
                )
            ),
            screenWidth = 2560,
            screenHeight = 1600,
            displayRotation = Surface.ROTATION_0
        )

        assertEquals(actualWeirdHardware, solved)
    }

    @Test
    fun testPersonalizedUpdateMessageCopywriting() {
        val msg = UpdateManager.buildPersonalizedMessage("新增了超可爱的蝴蝶结与樱花拖尾~")
        assertEquals(
            "亲爱的冰南南南南，您的专属点击特效软件收到了一条新更新，更新内容为：新增了超可爱的蝴蝶结与樱花拖尾~",
            msg
        )
    }
}
