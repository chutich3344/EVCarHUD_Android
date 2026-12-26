package com.kevin.evcarhud

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.util.Log
import java.net.DatagramSocket
import java.net.InetAddress

// Phần mạng của BoxLink trên máy thật
class BoxNet(private val ctx: Context) {
    // Không có mạng nào cùng dải (điện thoại đang phát hotspot) thì để hệ thống tự chọn đường
    @Suppress("DEPRECATION")
    fun paths(to: InetAddress): List<(DatagramSocket) -> Unit> = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.filter { n -> cm.getLinkProperties(n)?.linkAddresses?.any { sameNet(it.address.address, to.address, it.prefixLength) } == true }
            .map { n -> { s: DatagramSocket -> n.bindSocket(s) } }
    } catch (e: Throwable) { Log.w("BoxLink", "không đọc được danh sách mạng", e); emptyList() }

    // Android mặc định bỏ gói gửi chung trên Wi‑Fi để đỡ pin; box tìm điện thoại bằng đúng loại gói này
    private var lock: WifiManager.MulticastLock? = null
    fun hear(on: Boolean) {
        try {
            if (on) {
                val l = lock ?: (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("lane-box")
                    .also { it.setReferenceCounted(false); lock = it }
                l.acquire()
            } else lock?.release()
        } catch (e: Throwable) { Log.w("BoxLink", "không giữ được khoá nghe Wi‑Fi", e) }
    }
}

internal fun sameNet(a: ByteArray, b: ByteArray, bits: Int): Boolean {
    if (a.size != b.size || bits !in 1..a.size * 8) return false
    for (i in 0 until bits) if ((a[i / 8].toInt() xor b[i / 8].toInt()) shr (7 - i % 8) and 1 != 0) return false
    return true
}
