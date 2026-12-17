@echo off
title 华为平板一键激活 Shizuku (官方安全版)
color 0F

cd /d "%~dp0"
set "ADB=%~dp0adb_bin\adb.exe"

echo ============================================================
echo        冰南^&RosyClick · 华为平板一键激活 Shizuku 工具
echo ============================================================
echo.
echo [安全说明]
echo   本工具仅调用 Google 官方 adb.exe 执行 Shizuku 官方启动程序，
echo   不改电脑注册表、不装驱动、不 Root 平板、不触碰个人数据，
echo   关闭窗口后自动退出电脑端 adb 后台进程，安全零残留。
echo.
echo [连接前请确认平板已完成]
echo   1. 平板已安装 Shizuku 软件；
echo   2. 平板【设置 - 系统和更新 - 开发人员选项】已打开：
echo      - 仅充电模式下允许 ADB 调试
echo      - USB 调试
echo   3. 用数据线连好电脑，平板弹窗选“仅充电”。
echo.

:CHECK_DEVICE
echo ------------------------------------------------------------
echo 正在检测已连接的设备...
"%ADB%" start-server >nul 2>&1

set "DEV_STATE=NONE"
for /f "skip=1 tokens=1,2" %%a in ('"%ADB%" devices') do (
    if "%%b"=="device" set "DEV_STATE=READY"
    if "%%b"=="unauthorized" set "DEV_STATE=UNAUTH"
)

if "%DEV_STATE%"=="UNAUTH" goto STATE_UNAUTH
if "%DEV_STATE%"=="NONE" goto STATE_NONE
goto STATE_READY

:STATE_UNAUTH
echo.
echo [等待确认] 已检测到设备！请看平板/手机屏幕：
echo            勾选【始终允许使用这台计算机进行调试】并点击【确定】！
echo.
pause
goto CHECK_DEVICE

:STATE_NONE
echo.
echo [未检测到设备] 请检查以下 3 点后按任意键重试：
echo   1. 确认数据线支持数据传输（请尽量使用原装充电线）；
echo   2. 确认【开发人员选项】已打开 USB 调试 和 仅充电模式下允许 ADB 调试；
echo   3. 重新拔插一次数据线，屏幕弹窗点“仅充电”或“传输文件”。
echo.
pause
goto CHECK_DEVICE

:STATE_READY
echo [检测成功] 已安全连接到设备！正在定位并启动 Shizuku 官方服务...
echo.
"%ADB%" shell "P=$(pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | cut -d: -f2); if [ x$P = x ]; then echo SHIZUKU_NOT_INSTALLED; exit 2; fi; D=$(dirname $P); BIN=$(ls $D/lib/*/libshizuku.so 2>/dev/null | head -n 1); if [ x$BIN != x ]; then $BIN; elif [ -f /sdcard/Android/data/moe.shizuku.privileged.api/start.sh ]; then sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh; else echo SHIZUKU_OPEN_APP_FIRST; exit 3; fi" > "%TEMP%\shizuku_start_out.txt" 2>&1
set "RUN_CODE=%errorlevel%"
type "%TEMP%\shizuku_start_out.txt"

findstr /i "SHIZUKU_NOT_INSTALLED" "%TEMP%\shizuku_start_out.txt" >nul 2>&1
if %errorlevel%==0 goto ERR_NOT_INSTALLED

findstr /i "SHIZUKU_OPEN_APP_FIRST" "%TEMP%\shizuku_start_out.txt" >nul 2>&1
if %errorlevel%==0 goto ERR_OPEN_FIRST

if not "%RUN_CODE%"=="0" goto ERR_UNKNOWN

echo.
echo ============================================================
echo   激活成功！Shizuku 已经在后台正常运行啦！
echo.
echo   接下来你可以：
echo   1. 直接拔掉数据线（只要设备不关机重启，一直有效）；
echo   2. 打开【冰南^&RosyClick】授予 Shizuku 权限即可开启紫韵露思特效！
echo ============================================================
goto CLEAN_EXIT

:ERR_NOT_INSTALLED
echo.
echo [提示] 尚未检测到 Shizuku，请先在平板上安装 Shizuku 安装包后再重试！
echo.
pause
goto CHECK_DEVICE

:ERR_OPEN_FIRST
echo.
echo [提示] 请先在平板桌面上点开一次 Shizuku 软件首页，再回到电脑按任意键重试！
echo.
pause
goto CHECK_DEVICE

:ERR_UNKNOWN
echo.
echo [提示] 启动似乎遇到了问题，请检查上方输出信息，或先打开一次 Shizuku 后按任意键重试。
echo.
pause
goto CHECK_DEVICE

:CLEAN_EXIT
del /f /q "%TEMP%\shizuku_start_out.txt" >nul 2>&1
"%ADB%" kill-server >nul 2>&1
echo.
echo 已自动关闭电脑端 adb 后台进程（零残留），按任意键关闭本窗口...
pause >nul