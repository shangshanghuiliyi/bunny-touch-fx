@echo off
chcp 65001 >nul
title 华为平板一键激活 Shizuku（官方安全命令 · 免安装零残留）
color 0F

cd /d "%~dp0"
set "ADB=%~dp0adb_bin\adb.exe"

echo ============================================================
echo        冰南^&RosyClick · 华为平板一键激活 Shizuku 工具
echo ============================================================
echo.
echo [安全说明]
echo   本工具仅调用 Google 官方 adb.exe 执行 Shizuku 官方启动脚本，
echo   不修改电脑任何系统文件或注册表，不 Root 平板、不触碰个人数据，
echo   关闭窗口后自动清理后台进程，安全零残留。
echo.
echo [连接前请确认平板已完成以下 3 步]
echo   1. 平板已安装 Shizuku，并且至少点开过一次 Shizuku 首页；
echo   2. 平板【设置 - 系统和更新 - 开发人员选项】中已开启：
echo      - [仅充电模式下允许 ADB 调试]
echo      - [USB 调试]
echo   3. 已用数据线将华为平板连接到本电脑（平板弹窗点“仅充电”）。
echo.

:CHECK_DEVICE
echo ------------------------------------------------------------
echo 正在检测已连接的华为平板...
"%ADB%" start-server >nul 2>&1

set "DEV_STATE=NONE"
for /f "skip=1 tokens=1,2" %%a in ('"%ADB%" devices') do (
    if "%%b"=="device" set "DEV_STATE=READY"
    if "%%b"=="unauthorized" set "DEV_STATE=UNAUTH"
)

if "%DEV_STATE%"=="UNAUTH" (
    echo.
    echo [等待确认] 已检测到平板！请看华为平板屏幕：
    echo            勾选【始终允许使用这台计算机进行调试】并点击【确定】！
    echo.
    pause
    goto CHECK_DEVICE
)

if "%DEV_STATE%"=="NONE" (
    echo.
    echo [未检测到平板] 请检查以下 3 点后按任意键重试：
    echo   1. 确认数据线支持数据传输（部分劣质纯充电线无法连电脑）；
    echo   2. 确认平板【开发人员选项】已打开“USB 调试”和“仅充电模式下允许 ADB 调试”；
    echo   3. 重新拔插一次数据线，平板弹窗选“仅充电”或“传输文件”。
    echo.
    pause
    goto CHECK_DEVICE
)

echo [检测成功] 已安全连接到平板！正在执行 Shizuku 官方启动命令...
echo.
"%ADB%" shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh > "%TEMP%\shizuku_start_out.txt" 2>&1
type "%TEMP%\shizuku_start_out.txt"

findstr /i "No such file" "%TEMP%\shizuku_start_out.txt" >nul 2>&1
if %errorlevel%==0 (
    echo.
    echo [温馨提示] 尚未生成 Shizuku 启动脚本！
    echo            请先在平板桌面上【点开一次 Shizuku 软件】，
    echo            停留在首页 2 秒，然后回到电脑按任意键重试。
    echo.
    pause
    goto CHECK_DEVICE
)

echo.
echo ============================================================
echo   如果上方最后出现 "info: shizuku_starter exit with 0"
echo   说明 Shizuku 已经激活成功！
echo.
echo   接下来你可以：
echo   1. 直接拔掉数据线（只要平板不重启，可一直正常使用）；
echo   2. 在平板上打开【冰南^&RosyClick】授权 Shizuku 并开启紫韵露思特效！
echo ============================================================
echo.

del /f /q "%TEMP%\shizuku_start_out.txt" >nul 2>&1
"%ADB%" kill-server >nul 2>&1
echo 已自动关闭电脑端 adb 后台进程（零残留），按任意键退出本窗口...
pause >nul