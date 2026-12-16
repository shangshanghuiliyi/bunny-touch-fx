package com.bunnytouch.fx.shizuku;

import com.bunnytouch.fx.shizuku.ITouchEventListener;

/**
 * Shizuku UserService 远程控制接口（运行于特权 shell / root 进程）
 */
interface ITouchMonitorService {
    /**
     * Shizuku Server 约定的销毁事务号（16777114），用于彻底退出特权子进程
     */
    void destroy() = 16777114;

    /**
     * 启动 getevent -p 设备探测与后台 getevent 实时监听
     */
    void startMonitoring(ITouchEventListener listener) = 1;

    /**
     * 立即终止所有后台 getevent 进程并释放线程（零残留）
     */
    void stopMonitoring() = 2;

    /**
     * 获取当前已识别的输入设备信息摘要
     */
    String getDetectedDevicesSummary() = 3;
}
