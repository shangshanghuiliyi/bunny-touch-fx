package com.bunnytouch.fx.shizuku;

/**
 * 异步无阻塞（oneway）触控回调接口：由运行在 Shizuku (shell/UID 2000) 进程中的
 * TouchMonitorUserService 解析 getevent 后实时回调至主进程悬浮窗绘制特效。
 */
oneway interface ITouchEventListener {
    /**
     * 当检测到触控屏或手写笔事件时回调
     * @param action   0 = DOWN（新手指按下，触发小兔子+星心爆发）
     *                 1 = MOVE（手指滑动，触发星心跟手拖尾）
     *                 2 = UP  （手指抬起）
     * @param slot     多指触控槽位 ID（手写笔/单指设备固定为 100+deviceIndex）
     * @param rawX     getevent 上报的硬件原始 X 坐标
     * @param rawY     getevent 上报的硬件原始 Y 坐标
     * @param minX     该输入设备 X 轴最小值
     * @param maxX     该输入设备 X 轴最大值
     * @param minY     该输入设备 Y 轴最小值
     * @param maxY     该输入设备 Y 轴最大值
     */
    void onRawTouchEvent(
        int action,
        int slot,
        int rawX,
        int rawY,
        int minX,
        int maxX,
        int minY,
        int maxY
    );

    /**
     * 上报自动识别到的触控/手写笔设备摘要信息（方便 UI 展示与排查机型问题）
     */
    void onDeviceDetected(String summary);

    /**
     * 上报异常信息（如未识别到触控节点或权限异常）
     */
    void onError(String message);
}
