package com.kevin.evcarhud

import android.net.ConnectivityManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

// Cam 70mai giả: chỉ trả lời RTSP khi đã đăng ký qua HTTP, hết 6 giây không đăng ký lại thì ngừng gửi hình.
// Luật này lấy từ ghi chú và nhật ký xe thật của app EVCarHUD 0.1.237.
private class FakeCam70 {
    val http = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val rtsp = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val seen = CopyOnWriteArrayList<String>()
    val registers = CopyOnWriteArrayList<String>()
    @Volatile var regAt = 0L
    @Volatile var sent = 0
    @Volatile var open = true
    @Volatile var refuse = false       // cam từ chối đăng ký
    private fun ok() = System.currentTimeMillis() - regAt < 6000

    init {
        thread(isDaemon = true) { while (open) try { http.accept().use { web(it) } } catch (_: Exception) {} }
        thread(isDaemon = true) { while (open) try { val s = rtsp.accept(); thread(isDaemon = true) { try { serve(s) } catch (_: Exception) {} } } catch (_: Exception) {} }
    }

    private fun head(s: Socket): String {
        val b = StringBuilder()
        while (!b.endsWith("\r\n\r\n")) { val c = s.getInputStream().read(); if (c < 0) return ""; b.append(c.toChar()) }
        return b.toString()
    }

    private fun web(s: Socket) {
        val q = head(s).lineSequence().first()
        if (refuse) { s.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
        Regex("client\\.cgi\\?&-operation=register&-ip=([\\d.]+) ").find(q)?.let { registers += it.groupValues[1]; regAt = System.currentTimeMillis() }
        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
    }

    private fun serve(s: Socket) {
        var port = 0
        while (open) {
            val h = head(s); if (h.isEmpty()) return
            val m = h.substringBefore(' '); seen += m
            if (!ok()) continue                      // chưa đăng ký: im lặng như cam thật
            val cs = Regex("CSeq: (\\d+)").find(h)!!.groupValues[1]
            var more = ""; var body = ""
            when (m) {
                "DESCRIBE" -> { body = "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n"; more = "Content-Length: ${body.length}\r\n" }
                "SETUP" -> { port = Regex("client_port=(\\d+)").find(h)?.groupValues?.get(1)?.toInt() ?: 0; seen += if (port > 0) "UDP" else "TCP"; more = "Session: 7;timeout=60\r\n" }
            }
            s.getOutputStream().write("RTSP/1.0 200 OK\r\nCSeq: $cs\r\n$more\r\n$body".toByteArray())
            if (m == "PLAY") thread(isDaemon = true) {
                val u = DatagramSocket(); var n = 0
                while (open && !s.isClosed) {
                    if (ok()) {
                        val p = ByteArray(40); p[0] = 0x80.toByte(); p[1] = (96 or 128).toByte(); n++
                        p[2] = (n shr 8).toByte(); p[3] = n.toByte(); p[12] = 0x41
                        u.send(DatagramPacket(p, p.size, InetAddress.getByName("127.0.0.1"), port)); sent++
                    }
                    Thread.sleep(33)
                }
            }
        }
    }
    fun close() { open = false; http.close(); rtsp.close() }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class Cam70Test {
    private lateinit var cam: FakeCam70
    @Before fun up() { cam = FakeCam70(); Cam70.httpPort = cam.http.localPort; Cam70.enabled = true
        // Mạng Wi‑Fi giả của Robolectric không mở được HTTP: bỏ đi để đi thẳng qua mạng của máy build
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)).clearAllNetworks()
    }
    @After fun down() { cam.close(); Cam70.httpPort = 80; Cam70.enabled = true }
    private fun source(alive: () -> Boolean = { true }) =
        NetStreamSource(RuntimeEnvironment.getApplication(), "rtsp://127.0.0.1:${cam.rtsp.localPort}/livestream/12", alive)

    @Test fun registersFirstThenKeepsTheStreamAlive() {
        val end = System.currentTimeMillis() + 13_000   // dài hơn 6 s hết đăng ký + 5 s chờ gói
        val s = source { System.currentTimeMillis() < end }
        try {
            try { s.open() } catch (e: IllegalStateException) { throw AssertionError("${e.message}\n${DashcamLog.text()}", e) }
            assertEquals(listOf("OPTIONS", "DESCRIBE", "SETUP", "UDP", "PLAY"), cam.seen.toList())
            assertEquals("127.0.0.1", cam.registers.first())
            s.nextFrame(0, YuvFrame())               // mất hình giữa chừng thì hàm này báo lỗi
            assertTrue("đăng ký ${cam.registers.size} lần", cam.registers.size in 4..6)
            assertTrue("gửi ${cam.sent} gói", cam.sent > 250)
        } finally { s.release() }
    }

    // Bản trước không đăng ký: ra đúng câu lỗi người dùng gặp trên xe
    @Test fun withoutRegisterTheCameraStaysSilent() {
        Cam70.enabled = false
        val s = source()
        try { s.open(); fail("phải lỗi") } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.startsWith("Camera không trả lời lệnh DESCRIBE"))
        } finally { s.release() }
    }

    @Test fun refusedRegisterIsNamedInTheError() {
        cam.refuse = true       // đóng cổng thì đôi khi vẫn lọt một kết nối, bài kiểm lúc đạt lúc không
        val s = source()
        try { s.open(); fail("phải lỗi") } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.startsWith("Camera 70mai chưa nhận đăng ký"))
        } finally { s.release() }
    }

    // Đổi sang cam 70mai: nhận ra ngay, không dò từng cổng và không mở thử
    @Test fun quickFindSkipsTheLongScan() {
        val app = RuntimeEnvironment.getApplication()
        val t0 = System.currentTimeMillis()
        val url = DashcamProbe.quick70(app, null, listOf("127.0.0.1"), cam.rtsp.localPort)
        val ms = System.currentTimeMillis() - t0
        assertEquals("rtsp://127.0.0.1:${cam.rtsp.localPort}/livestream/12", url)
        assertEquals(listOf("DESCRIBE"), cam.seen.toList())
        assertTrue("$ms ms", ms < 1500)
    }

    // 0.1.237: 561 px ở khung ngang 1280
    @Test fun fovMatchesTheOldApp() {
        assertEquals(561.0, 640 / kotlin.math.tan(Math.toRadians(Cam70.HFOV / 2.0)), 2.0)
    }

    // Cam đăng ký qua http:// nên app phải được phép dùng HTTP thường, thiếu là Android chặn
    @Test fun plainHttpIsAllowed() {
        val m = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map { java.io.File(it) }.first { it.exists() }.readText()
        assertTrue(m.contains("android:usesCleartextTraffic=\"true\""))
    }
}
