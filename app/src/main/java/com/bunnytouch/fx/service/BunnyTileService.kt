package com.bunnytouch.fx.service

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.ui.MainActivity
import rikka.shizuku.Shizuku

/**
 * 华为平板 HarmonyOS 4.x 右上角下拉控制中心快捷磁贴：
 * 玩游戏或开腾讯会议时无需切回桌面，下拉即可一键开启/关闭粉色小兔子点击特效。
 */
class BunnyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisualState()
    }

    override fun onClick() {
        super.onClick()
        if (BunnyPrefs.isServiceRunning) {
            BunnyOverlayService.stop(this)
            updateTileState(running = false)
            return
        }

        // 若尚未授予悬浮窗或 Shizuku 权限，自动拉起主界面引导用户一键授权
        val overlayOk = Settings.canDrawOverlays(this)
        val shizukuOk = try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (!overlayOk || !shizukuOk) {
            Toast.makeText(this, "请先完成悬浮窗与 Shizuku 授权", Toast.LENGTH_SHORT).show()
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    200,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
            return
        }

        BunnyOverlayService.start(this)
        updateTileState(running = true)
    }

    private fun syncTileVisualState() {
        updateTileState(BunnyPrefs.isServiceRunning)
    }

    private fun updateTileState(running: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running && BunnyPrefs.isPrivacyPaused) {
            "RosyClick(暂停)"
        } else {
            "冰南&RosyClick"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) {
                if (BunnyPrefs.isPrivacyPaused) "防窥暂停中" else "运行中"
            } else {
                "已关闭"
            }
        }
        tile.updateTile()
    }
}
