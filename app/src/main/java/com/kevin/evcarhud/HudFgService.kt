package com.kevin.evcarhud

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

// Giữ camera + GPS chạy khi màn hình điện thoại tắt hoặc đang mở app khác
class HudFgService : Service() {
    companion object {
        // Chỉ gọi lại khi app đang hiện trên màn hình điện thoại: gọi từ nền thì Android hạ loại dịch vụ, mất quyền camera
        fun startIfVisible(ctx: Context) {
            val i = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(i)
            if (i.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) start(ctx)
        }
        fun start(ctx: Context) { try { ContextCompat.startForegroundService(ctx, Intent(ctx, HudFgService::class.java)) } catch (_: Throwable) {} }
        fun stop(ctx: Context) { try { ctx.stopService(Intent(ctx, HudFgService::class.java)) } catch (_: Throwable) {} }
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("car", "LANE chạy nền", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "car").setSmallIcon(R.drawable.lane_notify)
            .setContentTitle("LANE đang quét đường").setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 30)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try { startForeground(7, n, type) } catch (_: Throwable) {
            try { startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) } catch (_: Throwable) { stopSelf() }
        }
        return START_NOT_STICKY
    }
}
