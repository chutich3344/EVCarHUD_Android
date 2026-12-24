package com.kevin.evcarhud

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

private const val LTAG = "Gps"

// Tốc độ GPS của điện thoại: chỉ để tính cảnh báo va chạm, tìm vùng capo và chọn nhịp AI. Không tra tên đường, không gửi vị trí đi đâu.
class LocationFallback(ctx: Context) : LocationListener {
    private val context = ctx.applicationContext
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    @Volatile private var loc: Location? = null
    @Volatile private var locAt = 0L
    private var started = false

    fun hasPermission() =
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (started || !hasPermission()) return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            started = true
        } catch (e: Throwable) {
            Log.w(LTAG, "không bật được GPS", e)
        }
    }

    fun stop() {
        if (!started) return
        try { lm.removeUpdates(this) } catch (_: Throwable) {}
        started = false
    }

    // Chất lượng GPS cho icon trên HUD: 0 = tốt, 1 = yếu (fix cũ > 3 s hoặc sai số > 25 m), 2 = mất (không có fix 10 s)
    fun quality(): Int {
        val l = loc ?: return 2
        val age = SystemClock.elapsedRealtime() - locAt
        if (age > 10_000L) return 2
        if (age > 3000L || !l.hasAccuracy() || l.accuracy > 25f) return 1
        return 0
    }

    // Tốc độ GPS (km/h); null nếu chưa có fix hoặc dữ liệu cũ hơn 3 s
    fun speedKmh(): Float? {
        val l = loc ?: return null
        if (SystemClock.elapsedRealtime() - locAt > 3000L || !l.hasSpeed()) return null
        return l.speed * 3.6f
    }

    fun statusText(): String {
        if (!hasPermission()) return "GPS: chưa cấp quyền vị trí"
        if (loc == null || SystemClock.elapsedRealtime() - locAt > 5000L) return "GPS: đang chờ định vị"
        val sp = speedKmh()?.let { "%.0f km/h".format(it) } ?: "--"
        val acc = loc?.takeIf { it.hasAccuracy() }?.let { " · sai số ~%.0f m".format(it.accuracy) } ?: ""
        return "GPS: $sp$acc"
    }

    override fun onLocationChanged(l: Location) {
        loc = l
        locAt = SystemClock.elapsedRealtime()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
