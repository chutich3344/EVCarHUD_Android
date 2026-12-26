package com.kevin.evcarhud

import android.content.Context
import android.net.Network
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL

// Cách vào cam 70mai (HiSilicon), lấy đúng theo app EVCarHUD 0.1.237 đang chạy được trên xe (Mai70Cam.kt):
// 1. Đăng ký địa chỉ IP của điện thoại qua HTTP. Chưa đăng ký thì cam nhận kết nối RTSP nhưng im lặng, không trả lời DESCRIBE.
// 2. Đăng ký lại mỗi 3 giây. Khoảng 6 giây không đăng ký lại là cam ngừng gửi hình.
// 3. Nhận hình qua UDP. Qua TCP cam dừng sau khoảng 6 giây.
object Cam70 {
    const val REFRESH_MS = 3000L
    // Tiêu cự 561 px ở khung ngang 1280 (đo từ video 70mai thật ở bản 0.1.237) = góc 97,5°.
    // Để 63° như camera điện thoại thì khoảng cách bị thổi lên gần gấp đôi.
    const val HFOV = 97.5f
    // Cam 70mai ngước lên khoảng 0,22 rad khi gắn trên kính: app 0.1.237 đo điểm xa nhất của đường ở hàng 1087 / 1620. Dùng tới khi đo được số thật.
    const val HORIZON = 1087f / 1620f
    @Volatile internal var httpPort = 80
    @Volatile internal var enabled = true   // chỉ bài kiểm thử tắt, để thấy lại lỗi khi thiếu bước đăng ký

    fun isPath(path: String?) = enabled && path?.startsWith("/livestream/") == true

    fun hostOf(url: String): String? = try { java.net.URI(url.trim()).host } catch (_: Throwable) { null }

    class Link(val net: Network?, val host: String, val ip: String)

    // Mạng cùng dải với cam và IP của máy trên mạng đó
    fun link(ctx: Context, host: String): Link? {
        for (n in DashcamWifi.candidates(ctx, host)) ipOn(n, host)?.let { return Link(n, host, it) }
        return null
    }

    // Hỏi Android sẽ dùng địa chỉ nào để tới cam. connect() của UDP không gửi gói nào ra mạng.
    fun ipOn(net: Network?, host: String): String? = try {
        DatagramSocket(null).use { s ->
            net?.bindSocket(s)
            s.connect(InetSocketAddress(InetAddress.getByName(host), 9))
            s.localAddress?.hostAddress?.takeIf { DashcamWifi.sameNet(it, host) }
        }
    } catch (_: Throwable) { null }

    // null = cam đã nhận, khác null = lý do
    fun register(l: Link): String? = try {
        val u = URL("http://${l.host}:$httpPort/cgi-bin/hisnet/client.cgi?&-operation=register&-ip=${l.ip}")
        val c = (l.net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 3000
        try {
            val code = c.responseCode
            val b = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code != 200) "mã $code" else if ("<html" in b || "<?xml" in b) "không phải cam 70mai" else null
        } finally { c.disconnect() }
    } catch (e: Throwable) { "${e.javaClass.simpleName} ${e.message ?: ""}".trim() }

    // Giữ đăng ký trong lúc xem. Lỗi một lần thì lần sau thử lại, không dừng hình.
    fun keep(l: Link, live: () -> Boolean): Thread = Thread({
        var bad = false
        while (live()) {
            try { Thread.sleep(REFRESH_MS) } catch (_: InterruptedException) { break }
            if (!live()) break
            val e = register(l)
            if (e != null && !bad) DashcamLog.add("làm mới đăng ký 70mai lỗi: $e")
            bad = e != null
        }
    }, "cam70-keep").also { it.isDaemon = true; it.start() }
}
