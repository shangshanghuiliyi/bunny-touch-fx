package com.bunnytouch.fx.shizuku

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import com.bunnytouch.fx.touch.DeviceTouchStreamTracker
import com.bunnytouch.fx.touch.GetEventParser
import com.bunnytouch.fx.touch.InputDeviceSpec
import com.bunnytouch.fx.touch.ParsedTouchEvent
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * 运行在 Shizuku 特权进程（UID 2000 shell 或 UID 0 root）中的 UserService。
 *
 * 职责：
 * 1. 执行 `getevent -p` 自动识别所有多指触摸屏与手写笔 `/dev/input/eventX` 节点及坐标范围；
 * 2. 为每个有效触控节点启动独立的 `getevent /dev/input/eventX` 监听进程（不监听重力/陀螺仪节点，极低功耗）；
 * 3. 解析出手指按下 (DOWN)、移动 (MOVE，按 60Hz 节流降低跨进程开销) 与抬起 (UP)，通过 oneway AIDL 实时推送；
 * 4. 停止特效或销毁服务时，立即 `destroy()` / `destroyForcibly()` 所有后台 `getevent` 进程，做到零残留。
 */
@Keep
class TouchMonitorUserService : ITouchMonitorService.Stub {

    companion object {
        private const val TAG = "BunnyTouchUserService"
        // 滑动拖尾跨进程节流间隔（约 66fps，保证丝滑跟手同时避免 240Hz/360Hz 触控屏刷爆 Binder）
        private const val MOVE_THROTTLE_MS = 15L
    }

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    private val running = AtomicBoolean(false)
    private val activeProcesses = CopyOnWriteArrayList<Process>()
    private val workerThreads = CopyOnWriteArrayList<Thread>()

    @Volatile
    private var devicesSummary: String = "尚未探测"

    override fun startMonitoring(listener: ITouchEventListener?) {
        stopMonitoringInternal()
        if (listener == null) return

        running.set(true)
        val bootstrapThread = Thread({
            try {
                val probeText = runProbeCommand()
                val devices = GetEventParser.parseDevices(probeText)
                if (devices.isEmpty()) {
                    devicesSummary = "未识别到可用触控节点"
                    safeNotifyError(
                        listener,
                        "getevent -p 未找到包含 ABS_MT_POSITION_X/Y 或触控笔的 /dev/input/eventX 节点"
                    )
                    return@Thread
                }

                devicesSummary = devices.joinToString(" | ") { dev ->
                    val tag = if (dev.isMultiTouch) "多指触屏" else "手写笔/指针"
                    "${dev.path.substringAfterLast('/')}($tag ${dev.name}: ${dev.spanX}x${dev.spanY})"
                }
                safeNotifyDevices(listener, devicesSummary)

                devices.forEachIndexed { index, device ->
                    if (!running.get()) return@forEachIndexed
                    val readerThread = Thread(
                        { monitorSingleDevice(device, 100 + index, listener) },
                        "getevent-${device.path.substringAfterLast('/')}"
                    ).apply {
                        isDaemon = true
                        start()
                    }
                    workerThreads.add(readerThread)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start getevent monitoring", t)
                safeNotifyError(listener, "启动 getevent 失败: ${t.message}")
            }
        }, "getevent-probe")
        bootstrapThread.isDaemon = true
        workerThreads.add(bootstrapThread)
        bootstrapThread.start()
    }

    private fun runProbeCommand(): String {
        val proc = ProcessBuilder("getevent", "-p")
            .redirectErrorStream(true)
            .start()
        return try {
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            text
        } finally {
            runCatching { proc.destroy() }
        }
    }

    private fun monitorSingleDevice(
        device: InputDeviceSpec,
        singlePointerSlotId: Int,
        listener: ITouchEventListener
    ) {
        var process: Process? = null
        try {
            process = ProcessBuilder("getevent", device.path)
                .redirectErrorStream(true)
                .start()
            activeProcesses.add(process)

            val tracker = DeviceTouchStreamTracker(device, singlePointerSlotId)
            val lastMoveSentAt = LongArray(128)

            BufferedReader(InputStreamReader(process.inputStream), 1024).use { reader ->
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    if (!running.get()) break

                    val events = tracker.processLine(line)
                    if (events.isEmpty()) continue

                    val now = SystemClock.uptimeMillis()
                    for (ev in events) {
                        if (ev.action == ParsedTouchEvent.ACTION_MOVE) {
                            val slotIdx = ev.slot.coerceIn(0, lastMoveSentAt.lastIndex)
                            if (now - lastMoveSentAt[slotIdx] < MOVE_THROTTLE_MS) {
                                continue
                            }
                            lastMoveSentAt[slotIdx] = now
                        }
                        try {
                            listener.onRawTouchEvent(
                                ev.action,
                                ev.slot,
                                ev.rawX,
                                ev.rawY,
                                device.minX,
                                device.maxX,
                                device.minY,
                                device.maxY
                            )
                        } catch (_: Throwable) {
                            // 主进程如果已断开，立即终止底层进程防止残留
                            stopMonitoringInternal()
                            return
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.w(TAG, "getevent stream ended for ${device.path}: ${t.message}")
            }
        } finally {
            if (process != null) {
                activeProcesses.remove(process)
                destroyProcessQuietly(process)
            }
        }
    }

    override fun stopMonitoring() {
        stopMonitoringInternal()
    }

    override fun getDetectedDevicesSummary(): String = devicesSummary

    override fun destroy() {
        stopMonitoringInternal()
        exitProcess(0)
    }

    private fun stopMonitoringInternal() {
        running.set(false)
        for (proc in activeProcesses) {
            destroyProcessQuietly(proc)
        }
        activeProcesses.clear()

        for (thread in workerThreads) {
            runCatching { thread.interrupt() }
        }
        workerThreads.clear()
    }

    private fun destroyProcessQuietly(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.outputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.destroy() }
        runCatching {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    private fun safeNotifyDevices(listener: ITouchEventListener, summary: String) {
        runCatching { listener.onDeviceDetected(summary) }
    }

    private fun safeNotifyError(listener: ITouchEventListener, msg: String) {
        runCatching { listener.onError(msg) }
    }
}
