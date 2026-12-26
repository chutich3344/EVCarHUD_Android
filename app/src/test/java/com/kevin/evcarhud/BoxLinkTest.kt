package com.kevin.evcarhud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Phần gửi sang box: đúng mã mới được nối, không xin thì không gửi ảnh, không gửi số cũ
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BoxLinkTest {
    private val port = ServerSocket(0).use { it.localPort }
    private lateinit var link: BoxLink
    private val open = ArrayList<Socket>()

    @Before fun up() {
        link = BoxLink(RuntimeEnvironment.getApplication().getSharedPreferences("t", Context.MODE_PRIVATE), port)
        link.idleNote = { "Camera trên LANE đang tắt" }
        link.start()
    }
    @After fun down() { open.forEach { it.close() }; link.stop() }

    private fun join(code: String): Pair<Socket, Int> {
        val s = Socket(InetAddress.getLoopbackAddress(), port).also { open.add(it) }
        s.soTimeout = 3000
        val i = DataInputStream(s.getInputStream())
        val hello = ByteArray(5); i.readFully(hello); assertArrayEquals(BoxLink.HELLO, hello)
        val nonce = ByteArray(16); i.readFully(nonce)
        s.getOutputStream().write(BoxLink.proof(code, "box", nonce))
        val r = i.read()
        if (r == 'O'.code) { val back = ByteArray(32); i.readFully(back); assertArrayEquals(BoxLink.proof(code, "phone", nonce), back) }
        return s to r
    }

    // Đường nối thẳng chỉ đưa cho box đúng mã, đưa tới khi box báo đã nhớ
    @Test fun directPathIsOfferedUntilSaved() {
        var saved = 0; var renewed = 0
        link.offer = { org.json.JSONObject().put("ssid", "DIRECT-LN-LANEabcd").put("pass", "matkhau123") }
        link.onSaved = { saved++ }; link.onNewCode = { renewed++ }
        val (s, r) = join(link.code)
        assertEquals('O'.code, r)
        fun direct() = org.json.JSONObject(String(next(s).second)).optJSONObject("direct")
        repeat(2) { assertEquals("DIRECT-LN-LANEabcd", direct()!!.getString("ssid")) }
        s.getOutputStream().write('D'.code)
        var left = 10
        while (direct() != null && left-- > 0) {}
        assertEquals(null, direct())
        assertEquals(1, saved)
        assertTrue(link.peer, link.peer.startsWith("127."))
        link.changeCode()
        assertEquals(1, renewed)
    }

    // Tên nhóm phải đúng khuôn Android bắt buộc, giữ nguyên qua các lần mở app, đổi mã thì đổi theo
    @Test fun directNameIsValidAndStable() {
        val ctx = RuntimeEnvironment.getApplication(); val p = ctx.getSharedPreferences("d", Context.MODE_PRIVATE)
        val d = BoxDirect(ctx, p) { false }
        val a = d.offer()
        assertTrue(Regex("DIRECT-[a-zA-Z0-9]{2}.*").matches(a.getString("ssid")) && a.getString("ssid").length <= 32)
        assertTrue(a.getString("pass").length in 8..63)
        d.boxSaved()
        val e = BoxDirect(ctx, p) { false }
        assertTrue(e.saved); assertEquals(a.toString(), e.offer().toString())
        e.forget()
        assertFalse(e.saved); assertFalse(a.getString("pass") == e.offer().getString("pass"))
    }

    // Cổng nghe đang bị giữ lúc bật: vẫn phải nghe được khi cổng trống
    @Test fun listensOnceThePortIsFree() {
        link.stop()
        Thread.sleep(300)       // ổ nghe đầu tiên nhả cổng hẳn đã
        val busy = java.net.DatagramSocket(port)
        link.start(); Thread.sleep(300); busy.close()
        java.net.DatagramSocket().use { u ->
            u.soTimeout = 300
            val p = java.net.DatagramPacket(ByteArray(16), 16)
            var got = ""
            for (i in 0 until 10) {
                u.send(java.net.DatagramPacket("LANE?".toByteArray(), 5, InetAddress.getLoopbackAddress(), port))
                try { u.receive(p); got = String(p.data, 0, p.length); break } catch (_: java.net.SocketTimeoutException) {}
            }
            assertEquals("LANE!", got)
        }
    }

    private fun next(s: Socket): Pair<Char, ByteArray> {
        val i = DataInputStream(s.getInputStream())
        val t = i.read().toChar()
        return t to ByteArray(i.readInt()).also { i.readFully(it) }
    }

    private fun push(m: Float, level: Int, bmp: Bitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.RED) }) =
        link.push(BoxLink.State(m, "Giữ khoảng cách", level, true, 0), bmp, null)

    @Test fun wrongCodeIsRefusedThenLocked() {
        val bad = if (link.code == "111111") "222222" else "111111"
        repeat(5) { assertEquals('N'.code, join(bad).second) }
        assertEquals("đang khoá thì mã đúng cũng phải chờ", 'W'.code, join(link.code).second)
        assertFalse(link.connected)
    }

    @Test fun pictureOnlyWhenAsked() {
        val (s, r) = join(link.code)
        assertEquals('O'.code, r)
        val first = JSONObject(String(next(s).second))
        assertFalse(first.getBoolean("run"))
        assertEquals("Camera trên LANE đang tắt", first.getString("say"))
        push(18.26f, 1)
        repeat(4) { push(18.26f, 1); assertEquals('S', next(s).first) }
        s.getOutputStream().write('P'.code)
        var pictures = 0; var last = JSONObject()
        repeat(12) {
            push(18.26f, 1)
            val (t, body) = next(s)
            if (t == 'P') { pictures++; val b = BitmapFactory.decodeByteArray(body, 0, body.size); assertEquals(64, b.width); assertTrue(Color.red(b.getPixel(30, 20)) > 200) }
            else last = JSONObject(String(body))
        }
        assertEquals("mỗi lần xin đúng một ảnh", 1, pictures)
        assertEquals(18.2, last.getDouble("dist"), 0.01)
        assertEquals(1, last.getInt("level"))
    }

    @Test fun oldNumbersAreDropped() {
        val (s, _) = join(link.code)
        push(9f, 2)
        android.os.SystemClock.sleep(1600)
        var o = JSONObject()
        repeat(12) { o = JSONObject(String(next(s).second)) }
        assertFalse(o.getBoolean("run"))
        assertFalse(o.has("dist"))
    }

    @Test fun newCodeDropsTheBox() {
        val old = link.code
        val (s, _) = join(old)
        next(s)
        link.changeCode()
        assertTrue(runCatching { repeat(50) { next(s) } }.isFailure)
        if (link.code != old) assertEquals('N'.code, join(old).second)
        assertEquals('O'.code, join(link.code).second)
    }

    private fun ask(): String? = DatagramSocket().use { u ->
        u.soTimeout = 700
        u.send(DatagramPacket("LANE?".toByteArray(), 5, InetAddress.getLoopbackAddress(), port))
        val p = DatagramPacket(ByteArray(16), 16)
        try { u.receive(p); String(p.data, 0, p.length) } catch (_: java.net.SocketTimeoutException) { null }
    }

    // Mạng vừa đổi nên gửi lỗi một lần: lần hỏi sau vẫn phải trả lời
    @Test fun answersAgainAfterFailedSend() {
        link.stop()
        var bad = true
        val held = ArrayList<Boolean>()
        link = BoxLink(RuntimeEnvironment.getApplication().getSharedPreferences("t", Context.MODE_PRIVATE), port,
            { listOf({ _: DatagramSocket -> if (bad) throw java.io.IOException("ENONET") }) }, { held += it })
        link.start(); Thread.sleep(200)
        assertEquals(null, ask())
        bad = false
        assertEquals("LANE!", ask())
        link.stop()
        assertEquals(listOf(true, false), held)
    }

    // Hai Wi-Fi trùng dải: một đường hỏng thì đường kia vẫn trả lời
    @Test fun answersOnEveryMatchingNetwork() {
        link.stop()
        link = BoxLink(RuntimeEnvironment.getApplication().getSharedPreferences("t", Context.MODE_PRIVATE), port,
            { listOf({ _: DatagramSocket -> throw java.io.IOException("ENONET") }, { _: DatagramSocket -> }) })
        link.start(); Thread.sleep(200)
        assertEquals("LANE!", ask())
    }

    @Test fun sameNetwork() {
        fun ip(vararg v: Int) = ByteArray(4) { v[it].toByte() }
        assertTrue(sameNet(ip(192, 168, 43, 7), ip(192, 168, 43, 200), 24))
        assertFalse(sameNet(ip(192, 168, 0, 7), ip(192, 168, 1, 7), 24))
        assertTrue(sameNet(ip(172, 20, 10, 2), ip(172, 20, 10, 14), 28))
        assertFalse(sameNet(ip(172, 20, 10, 2), ip(172, 20, 10, 18), 28))
        assertFalse(sameNet(ByteArray(16), ip(1, 2, 3, 4), 24))
    }
}
