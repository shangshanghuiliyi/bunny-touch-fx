package com.bunnytouch.fx.touch

/**
 * 识别到的底层触控设备节点描述
 *
 * @param path         设备节点路径，例如 "/dev/input/event4"
 * @param name         内核驱动上报的设备名，例如 "thp_input"、"huawei,stylus"、"virtio_input_multi_touch_1"
 * @param minX         X 轴硬件上报最小值（通常为 0）
 * @param maxX         X 轴硬件上报最大值（例如 2559 或 15999）
 * @param minY         Y 轴硬件上报最小值（通常为 0）
 * @param maxY         Y 轴硬件上报最大值（例如 1599 或 25599）
 * @param isMultiTouch true = 标准多点触控协议 (ABS_MT_POSITION_X/Y)；
 *                     false = 单指/手写笔/模拟器鼠标绝对坐标协议 (ABS_X/Y + BTN_TOUCH/BTN_LEFT)
 */
data class InputDeviceSpec(
    val path: String,
    val name: String,
    val minX: Int,
    val maxX: Int,
    val minY: Int,
    val maxY: Int,
    val isMultiTouch: Boolean
) {
    val spanX: Int get() = (maxX - minX).coerceAtLeast(1)
    val spanY: Int get() = (maxY - minY).coerceAtLeast(1)
}

/**
 * 解析后的单次底层触控动作
 */
data class ParsedTouchEvent(
    val action: Int, // ACTION_DOWN = 0, ACTION_MOVE = 1, ACTION_UP = 2
    val slot: Int,
    val rawX: Int,
    val rawY: Int
) {
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_MOVE = 1
        const val ACTION_UP = 2
    }
}

/**
 * Linux Input Subsystem (getevent -p & getevent) 解析器
 *
 * 设计亮点：
 * 1. 同时兼容十六进制原始输出 (`getevent -p` / `getevent`) 与符号名输出 (`getevent -lp` / `getevent -l`)，
 *    避免不同鸿蒙/Android ROM 的 toybox 版本差异。
 * 2. 完整实现 Linux Multi-Touch Protocol B 槽位状态机：
 *    - 默认 currentSlot = 0（解决单指连续点击时内核省略 `ABS_MT_SLOT 0` 导致漏触发的经典 Bug）；
 *    - 保留各槽位上次的 X/Y 寄存器值（解决连续点击同一 X 或同一 Y 时内核去重不重复上报该轴导致的漏触发）；
 *    - 使用 `.toLong(16).toInt()` 安全解析 `ffffffff` (-1)，避免 `Int.parseInt` 32 位有符号溢出崩溃。
 * 3. 额外兼容华为 M-Pencil 手写笔与电脑安卓模拟器的单点绝对坐标设备 (`ABS_X` + `ABS_Y` + `BTN_TOUCH`/`BTN_LEFT`)，
 *    同时通过按键/属性校验自动排除重力感应器、陀螺仪等干扰节点。
 */
object GetEventParser {

    // Linux input-event-codes.h 标准常量
    const val EV_SYN = 0x0000
    const val EV_KEY = 0x0001
    const val EV_ABS = 0x0003

    const val SYN_REPORT = 0x0000
    const val SYN_MT_REPORT = 0x0002

    const val BTN_LEFT = 0x0110
    const val BTN_TOOL_PEN = 0x0140
    const val BTN_TOUCH = 0x014a

    const val ABS_X = 0x0000
    const val ABS_Y = 0x0001
    const val ABS_MT_SLOT = 0x002f
    const val ABS_MT_POSITION_X = 0x0035
    const val ABS_MT_POSITION_Y = 0x0036
    const val ABS_MT_TRACKING_ID = 0x0039

    private val DEVICE_HEADER_REGEX = Regex("""add device \d+:\s*(/dev/input/event\d+)""")
    private val DEVICE_NAME_REGEX = Regex("""name:\s*"([^"]*)"""")
    // 匹配形如：`0035  : value 0, min 0, max 2559` 或 `ABS_MT_POSITION_X : value 0, min 0, max 2559`
    private val ABS_AXIS_REGEX =
        Regex("""^\s*(0035|0036|0000|0001|ABS_MT_POSITION_X|ABS_MT_POSITION_Y|ABS_X|ABS_Y)\s*:\s*value\s*-?\d+,\s*min\s*(-?\d+),\s*max\s*(-?\d+)""")

    /**
     * 解析 `getevent -p`（或 `getevent -lp`）输出，自动筛选所有有效的触摸屏与手写笔输入设备。
     * 注意：自动过滤华为平板磁吸键盘触控板（touchpad / INPUT_PROP_POINTER 且非 DIRECT）以及加速度传感器。
     */
    fun parseDevices(probeOutput: String): List<InputDeviceSpec> {
        val results = mutableListOf<InputDeviceSpec>()

        var currentPath: String? = null
        var currentName = ""
        var mtMinX: Int? = null
        var mtMaxX: Int? = null
        var mtMinY: Int? = null
        var mtMaxY: Int? = null
        var absMinX: Int? = null
        var absMaxX: Int? = null
        var absMinY: Int? = null
        var absMaxY: Int? = null
        var hasDirectProp = false
        var hasPointerProp = false
        var hasTouchOrStylusKey = false

        fun flushCurrent() {
            val path = currentPath ?: return
            val lowerName = currentName.lowercase()
            // 排除键盘触控板（非直接屏幕映射的鼠标板），保留屏幕电容触控、M-Pencil 手写笔和模拟器虚拟触屏
            val isTouchpad = lowerName.contains("touchpad") ||
                (hasPointerProp && !hasDirectProp && lowerName.contains("keyboard"))

            if (!isTouchpad) {
                if (mtMinX != null && mtMaxX != null && mtMinY != null && mtMaxY != null && mtMaxX!! > mtMinX!! && mtMaxY!! > mtMinY!!) {
                    results.add(
                        InputDeviceSpec(
                            path = path,
                            name = currentName.ifBlank { "MultiTouch" },
                            minX = mtMinX!!,
                            maxX = mtMaxX!!,
                            minY = mtMinY!!,
                            maxY = mtMaxY!!,
                            isMultiTouch = true
                        )
                    )
                } else if (
                    absMinX != null && absMaxX != null &&
                    absMinY != null && absMaxY != null &&
                    absMaxX!! > absMinX!! && absMaxY!! > absMinY!! &&
                    (hasTouchOrStylusKey || hasDirectProp)
                ) {
                    // M-Pencil 手写笔或电脑安卓模拟器单指鼠标触控节点
                    results.add(
                        InputDeviceSpec(
                            path = path,
                            name = currentName.ifBlank { "Stylus/Pointer" },
                            minX = absMinX!!,
                            maxX = absMaxX!!,
                            minY = absMinY!!,
                            maxY = absMaxY!!,
                            isMultiTouch = false
                        )
                    )
                }
            }

            currentPath = null
            currentName = ""
            mtMinX = null
            mtMaxX = null
            mtMinY = null
            mtMaxY = null
            absMinX = null
            absMaxX = null
            absMinY = null
            absMaxY = null
            hasDirectProp = false
            hasPointerProp = false
            hasTouchOrStylusKey = false
        }

        for (rawLine in probeOutput.lineSequence()) {
            val line = rawLine.trimEnd()
            val headerMatch = DEVICE_HEADER_REGEX.find(line)
            if (headerMatch != null) {
                flushCurrent()
                currentPath = headerMatch.groupValues[1]
                continue
            }
            if (currentPath == null) continue

            val nameMatch = DEVICE_NAME_REGEX.find(line)
            if (nameMatch != null) {
                currentName = nameMatch.groupValues[1]
                continue
            }

            if (line.contains("INPUT_PROP_DIRECT")) {
                hasDirectProp = true
            }
            if (line.contains("INPUT_PROP_POINTER")) {
                hasPointerProp = true
            }
            if (
                line.contains("014a") || line.contains("BTN_TOUCH") ||
                line.contains("0140") || line.contains("BTN_TOOL_PEN") ||
                line.contains("0110") || line.contains("BTN_LEFT")
            ) {
                hasTouchOrStylusKey = true
            }

            // 有些行可能带有 "ABS (0003): 0035  : value ..." 前缀，先剥离 "ABS (0003):"
            val cleanedForAbs = line.replaceFirst(Regex("""^\s*ABS\s*\([0-9a-fA-F]+\):\s*"""), "")
            val absMatch = ABS_AXIS_REGEX.find(cleanedForAbs)
            if (absMatch != null) {
                val axisCode = absMatch.groupValues[1]
                val minVal = absMatch.groupValues[2].toIntOrNull()
                val maxVal = absMatch.groupValues[3].toIntOrNull()
                if (minVal != null && maxVal != null) {
                    when (axisCode) {
                        "0035", "ABS_MT_POSITION_X" -> {
                            mtMinX = minVal
                            mtMaxX = maxVal
                        }
                        "0036", "ABS_MT_POSITION_Y" -> {
                            mtMinY = minVal
                            mtMaxY = maxVal
                        }
                        "0000", "ABS_X" -> {
                            absMinX = minVal
                            absMaxX = maxVal
                        }
                        "0001", "ABS_Y" -> {
                            absMinY = minVal
                            absMaxY = maxVal
                        }
                    }
                }
            }
        }
        flushCurrent()
        return results
    }
}

/**
 * 单个 `/dev/input/eventX` 设备的实时事件流状态机（非线程共享，每个设备独立持有一个实例）
 */
class DeviceTouchStreamTracker(
    private val device: InputDeviceSpec,
    private val singlePointerSlotId: Int = 100
) {
    private class SlotState(
        var trackingId: Int = -1,
        var active: Boolean = false,
        var hasX: Boolean = false,
        var hasY: Boolean = false,
        var rawX: Int = 0,
        var rawY: Int = 0,
        var pendingDown: Boolean = false,
        var pendingMove: Boolean = false,
        var pendingUp: Boolean = false
    )

    // 支持最多 16 指同时触控（华为平板一般为 10 指，预留充足槽位）
    private val slots = Array(16) { SlotState() }
    private var currentSlot = 0
    private var sawExplicitTrackingId = false

    // 单指 / M-Pencil 手写笔 / Protocol A 辅助状态
    private var singlePressed = false
    private var singleHasX = false
    private var singleHasY = false
    private var singleX = 0
    private var singleY = 0
    private var singlePendingDown = false
    private var singlePendingMove = false
    private var singlePendingUp = false

    // Protocol A 临时帧缓冲（针对无 TRACKING_ID、靠 SYN_MT_REPORT 分隔手指的老协议驱动）
    private var protoAFramePoints = mutableListOf<Pair<Int, Int>>()
    private var protoAPrevCount = 0
    private var protoACurX: Int? = null
    private var protoACurY: Int? = null

    /**
     * 喂入一行 `getevent` 输出（例如 `0003 0039 0000012a` 或 `/dev/input/event4: 0003 0035 000004b0`）。
     * 当遇到 `SYN_REPORT (0000 0000 00000000)` 时，返回本帧产生的所有触控动作列表。
     */
    fun processLine(rawLine: String): List<ParsedTouchEvent> {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return emptyList()

        // 若包含 "/dev/input/eventX: " 或 "[ 1234.567890] " 前缀，提取末尾三个十六进制字段
        val tokens = extractThreeTokens(trimmed) ?: return emptyList()
        val type = parseEventToken(tokens.first) ?: return emptyList()
        val code = parseEventToken(tokens.second) ?: return emptyList()
        val value = parseValueToken(tokens.third) ?: return emptyList()

        return processEvent(type, code, value)
    }

    fun processEvent(type: Int, code: Int, value: Int): List<ParsedTouchEvent> {
        if (device.isMultiTouch) {
            return processMultiTouchEvent(type, code, value)
        } else {
            return processSingleTouchEvent(type, code, value)
        }
    }

    private fun processMultiTouchEvent(type: Int, code: Int, value: Int): List<ParsedTouchEvent> {
        when (type) {
            GetEventParser.EV_ABS -> {
                val slot = slots[currentSlot]
                when (code) {
                    GetEventParser.ABS_MT_SLOT -> {
                        if (value in slots.indices) {
                            currentSlot = value
                        }
                    }
                    GetEventParser.ABS_MT_TRACKING_ID -> {
                        sawExplicitTrackingId = true
                        if (value >= 0) {
                            // TRACKING_ID 从 -1 变为有效 ID（或直接切换为新手指 ID） -> 标记新手指按下
                            if (!slot.active || slot.trackingId != value) {
                                slot.trackingId = value
                                slot.active = true
                                slot.pendingDown = true
                                slot.pendingUp = false
                            }
                        } else {
                            // value == -1 (0xffffffff) -> 手指抬起
                            if (slot.active) {
                                slot.trackingId = -1
                                slot.active = false
                                slot.pendingDown = false
                                slot.pendingMove = false
                                slot.pendingUp = true
                            }
                        }
                    }
                    GetEventParser.ABS_MT_POSITION_X -> {
                        slot.rawX = value
                        slot.hasX = true
                        protoACurX = value
                        if (slot.active && !slot.pendingDown) {
                            slot.pendingMove = true
                        }
                    }
                    GetEventParser.ABS_MT_POSITION_Y -> {
                        slot.rawY = value
                        slot.hasY = true
                        protoACurY = value
                        if (slot.active && !slot.pendingDown) {
                            slot.pendingMove = true
                        }
                    }
                }
            }

            GetEventParser.EV_KEY -> {
                // 针对部分模拟器/驱动不发 TRACKING_ID 而用 BTN_TOUCH 表示按下的兼容分支
                if (!sawExplicitTrackingId && (code == GetEventParser.BTN_TOUCH || code == GetEventParser.BTN_LEFT)) {
                    val slot = slots[currentSlot]
                    if (value == 1 && !slot.active) {
                        slot.active = true
                        slot.pendingDown = true
                        slot.pendingUp = false
                    } else if (value == 0 && slot.active) {
                        slot.active = false
                        slot.pendingDown = false
                        slot.pendingMove = false
                        slot.pendingUp = true
                    }
                }
            }

            GetEventParser.EV_SYN -> {
                if (code == GetEventParser.SYN_MT_REPORT && !sawExplicitTrackingId) {
                    val px = protoACurX
                    val py = protoACurY
                    if (px != null && py != null) {
                        protoAFramePoints.add(px to py)
                    }
                    protoACurX = null
                    protoACurY = null
                } else if (code == GetEventParser.SYN_REPORT) {
                    return flushMultiTouchFrame()
                }
            }
        }
        return emptyList()
    }

    private fun flushMultiTouchFrame(): List<ParsedTouchEvent> {
        // Protocol A 兼容路径（仅在驱动完全未发送 TRACKING_ID 且发送了 SYN_MT_REPORT 时触发）
        if (!sawExplicitTrackingId && (protoAFramePoints.isNotEmpty() || protoAPrevCount > 0)) {
            val out = mutableListOf<ParsedTouchEvent>()
            val curCount = protoAFramePoints.size
            for (i in 0 until curCount) {
                val (x, y) = protoAFramePoints[i]
                val action = if (i >= protoAPrevCount) {
                    ParsedTouchEvent.ACTION_DOWN
                } else {
                    ParsedTouchEvent.ACTION_MOVE
                }
                out.add(ParsedTouchEvent(action, i, x, y))
            }
            for (i in curCount until protoAPrevCount) {
                out.add(ParsedTouchEvent(ParsedTouchEvent.ACTION_UP, i, 0, 0))
            }
            protoAPrevCount = curCount
            protoAFramePoints.clear()
            return out
        }

        // 标准 Multi-Touch Protocol B 路径
        var out: MutableList<ParsedTouchEvent>? = null
        for (idx in slots.indices) {
            val slot = slots[idx]
            if (slot.pendingDown && slot.hasX && slot.hasY) {
                if (out == null) out = mutableListOf()
                out.add(ParsedTouchEvent(ParsedTouchEvent.ACTION_DOWN, idx, slot.rawX, slot.rawY))
                slot.pendingDown = false
                slot.pendingMove = false
            } else if (slot.pendingMove && slot.active && slot.hasX && slot.hasY) {
                if (out == null) out = mutableListOf()
                out.add(ParsedTouchEvent(ParsedTouchEvent.ACTION_MOVE, idx, slot.rawX, slot.rawY))
                slot.pendingMove = false
            }
            if (slot.pendingUp) {
                if (out == null) out = mutableListOf()
                out.add(ParsedTouchEvent(ParsedTouchEvent.ACTION_UP, idx, slot.rawX, slot.rawY))
                slot.pendingUp = false
            }
        }
        return out ?: emptyList()
    }

    private fun processSingleTouchEvent(type: Int, code: Int, value: Int): List<ParsedTouchEvent> {
        when (type) {
            GetEventParser.EV_ABS -> {
                when (code) {
                    GetEventParser.ABS_X -> {
                        singleX = value
                        singleHasX = true
                        if (singlePressed && !singlePendingDown) {
                            singlePendingMove = true
                        }
                    }
                    GetEventParser.ABS_Y -> {
                        singleY = value
                        singleHasY = true
                        if (singlePressed && !singlePendingDown) {
                            singlePendingMove = true
                        }
                    }
                }
            }
            GetEventParser.EV_KEY -> {
                if (code == GetEventParser.BTN_TOUCH || code == GetEventParser.BTN_LEFT) {
                    if (value == 1 && !singlePressed) {
                        singlePressed = true
                        singlePendingDown = true
                        singlePendingUp = false
                    } else if (value == 0 && singlePressed) {
                        singlePressed = false
                        singlePendingDown = false
                        singlePendingMove = false
                        singlePendingUp = true
                    }
                }
            }
            GetEventParser.EV_SYN -> {
                if (code == GetEventParser.SYN_REPORT) {
                    val out = mutableListOf<ParsedTouchEvent>()
                    if (singlePendingDown && singleHasX && singleHasY) {
                        out.add(
                            ParsedTouchEvent(
                                ParsedTouchEvent.ACTION_DOWN,
                                singlePointerSlotId,
                                singleX,
                                singleY
                            )
                        )
                        singlePendingDown = false
                        singlePendingMove = false
                    } else if (singlePendingMove && singlePressed && singleHasX && singleHasY) {
                        out.add(
                            ParsedTouchEvent(
                                ParsedTouchEvent.ACTION_MOVE,
                                singlePointerSlotId,
                                singleX,
                                singleY
                            )
                        )
                        singlePendingMove = false
                    }
                    if (singlePendingUp) {
                        out.add(
                            ParsedTouchEvent(
                                ParsedTouchEvent.ACTION_UP,
                                singlePointerSlotId,
                                singleX,
                                singleY
                            )
                        )
                        singlePendingUp = false
                    }
                    return out
                }
            }
        }
        return emptyList()
    }

    private fun extractThreeTokens(line: String): Triple<String, String, String>? {
        val afterColon = line.substringAfterLast(':', line).trim()
        val afterBracket = afterColon.substringAfterLast(']', afterColon).trim()
        val parts = afterBracket.split(Regex("""\s+"""))
        if (parts.size < 3) return null
        return Triple(parts[0], parts[1], parts[2])
    }

    private fun parseEventToken(token: String): Int? {
        return when (token) {
            "EV_SYN" -> GetEventParser.EV_SYN
            "EV_KEY" -> GetEventParser.EV_KEY
            "EV_ABS" -> GetEventParser.EV_ABS
            "SYN_REPORT" -> GetEventParser.SYN_REPORT
            "SYN_MT_REPORT" -> GetEventParser.SYN_MT_REPORT
            "BTN_TOUCH" -> GetEventParser.BTN_TOUCH
            "BTN_LEFT" -> GetEventParser.BTN_LEFT
            "BTN_TOOL_PEN" -> GetEventParser.BTN_TOOL_PEN
            "ABS_X" -> GetEventParser.ABS_X
            "ABS_Y" -> GetEventParser.ABS_Y
            "ABS_MT_SLOT" -> GetEventParser.ABS_MT_SLOT
            "ABS_MT_POSITION_X" -> GetEventParser.ABS_MT_POSITION_X
            "ABS_MT_POSITION_Y" -> GetEventParser.ABS_MT_POSITION_Y
            "ABS_MT_TRACKING_ID" -> GetEventParser.ABS_MT_TRACKING_ID
            else -> token.toLongOrNull(16)?.toInt()
        }
    }

    private fun parseValueToken(token: String): Int? {
        return when (token) {
            "DOWN" -> 1
            "UP" -> 0
            else -> token.toLongOrNull(16)?.toInt()
        }
    }
}
