package com.kevin.evcarhud

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

private const val BTAG = "BoxLink"

// Gửi kết quả LANE sang box (EVLauncher, LaneLink.java) qua mạng Wi‑Fi chung. Điện thoại chờ, box nối tới.
// 1. Box nối TCP. Điện thoại gửi "LANE1" + 16 byte ngẫu nhiên. Box trả HMAC-SHA256(mã ghép, "box" + ngẫu nhiên).
// 2. Đúng mã: 'O' + HMAC(mã ghép, "phone" + ngẫu nhiên). Sai: 'N'. Sai nhiều lần: 'W' (chờ một phút).
// 3. Điện thoại gửi [loại 1 byte][độ dài 4 byte][nội dung]: 'S' = JSON trạng thái (5 lần/giây), 'P' = ảnh JPEG đã vẽ HUD.
// Trạng thái có thêm mục "direct" {ssid, pass, ip}: đường nối thẳng (BoxDirect.kt). Box nhớ xong thì gửi 'D', điện thoại thôi gửi lại.
// 4. Box gửi 'P' = xin một ảnh (chỉ khi ô LANE đang mở, mỗi lần một ảnh nên không dồn trễ), 'A' = còn sống.
// paths: các mạng của điện thoại cùng dải địa chỉ với box (điện thoại có thể đang giữ Wi‑Fi xe, Wi‑Fi camera và 5G cùng lúc).
// hear: giữ cho Android đừng lọc bỏ lời gọi chung của box trong lúc đang chờ.
class BoxLink(private val prefs: SharedPreferences, private val port: Int = PORT,
              private val paths: (InetAddress) -> List<(DatagramSocket) -> Unit> = { emptyList() },
              private val hear: (Boolean) -> Unit = {}) {
    companion object {
        const val PORT = 47620
        val HELLO = "LANE1".toByteArray()
        private const val STATE_MS = 200L
        private const val STALE_MS = 1500L      // không có khung mới lâu hơn mức này: báo đang dừng, không gửi số cũ
        private const val PICTURE_MS = 80L      // tối đa ~12 ảnh/giây cho mát máy
        private const val TRIES = 5
        private const val LOCK_MS = 60_000L

        fun proof(code: String, who: String, nonce: ByteArray): ByteArray {
            val m = Mac.getInstance("HmacSHA256")
            m.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
            m.update(who.toByteArray())
            return m.doFinal(nonce)
        }
        private fun newCode() = "%06d".format(java.util.Locale.US, SecureRandom().nextInt(1_000_000))
    }

    class State(val dist: Float, val say: String, val level: Int, val scan: Boolean, val limit: Int, val at: Long = SystemClock.elapsedRealtime())

    var on by mutableStateOf(prefs.getBoolean("boxOn", true))
        private set
    var code by mutableStateOf(prefs.getString("boxCode", null) ?: newCode().also { prefs.edit().putString("boxCode", it).apply() })
        private set
    var connected by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var dropped by mutableStateOf(false)      // đã từng nối trong lần mở app này rồi mất
        private set
    // Vì sao đang không quét (camera tắt, máy nóng...): box hiện đúng câu này
    @Volatile var idleNote: () -> String = { "" }
    var offer: () -> JSONObject? = { null }        // đường nối thẳng đưa cho box đã đúng mã
    var onSaved: () -> Unit = {}
    var onNewCode: () -> Unit = {}
    @Volatile private var told = false
    @Volatile var peer = ""                        // địa chỉ của box đang nối
        private set
    // Ô LANE trên box đang mở: camera điện thoại cần đổi ảnh dày hơn
    val watching: Boolean get() = connected && SystemClock.elapsedRealtime() - askedAt < 2000L

    @Volatile private var state: State? = null
    @Volatile private var askedAt = -10_000L
    @Volatile private var server: ServerSocket? = null
    @Volatile private var finder: DatagramSocket? = null
    @Volatile private var client: Socket? = null
    private val lock = Object()
    private var want = false             // box đang chờ một ảnh
    private var pending = false          // buf đang giữ một ảnh chưa gửi
    private var urgent = false           // mức cảnh báo vừa đổi: gửi ngay, không chờ nhịp
    private var shotAt = 0L
    private var buf: Bitmap? = null
    private var pic: Picture? = null
    private var fails = 0
    private var lockUntil = 0L

    fun switch(v: Boolean) { on = v; prefs.edit().putBoolean("boxOn", v).apply(); if (v) start() else { stop(); dropped = false } }
    // Đổi mã: box đang nối phải nhập mã mới
    fun changeCode() { code = newCode(); prefs.edit().putString("boxCode", code).apply(); onNewCode(); closeClient() }

    @Synchronized fun start() {
        if (!on || server != null) return
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            s.bind(InetSocketAddress(port), 2)
        } catch (e: Exception) { try { s.close() } catch (_: Exception) {}; error = "Không mở được cổng $port"; Log.w(BTAG, error, e); return }
        error = ""
        server = s
        hear(true)
        Thread({
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                Thread({ greet(s, c) }, "box-hello").start()
            }
        }, "box-server").start()
        // Trả lời box khi nó hỏi "LANE?" trên mạng chung (lúc điện thoại không phải là điểm phát)
        Thread({
            try {
                // Tắt rồi bật lại nhanh: ổ nghe cũ có thể chưa nhả cổng. Bỏ cuộc ở đây thì box không bao giờ tìm thấy điện thoại nữa.
                var free: DatagramSocket? = null
                while (free == null && !s.isClosed) free = try { DatagramSocket(port) } catch (_: java.net.BindException) { Thread.sleep(100); null }
                (free ?: return@Thread).use { u ->
                    synchronized(this) { if (s.isClosed) return@use; finder = u }
                    val p = DatagramPacket(ByteArray(32), 32)
                    while (!s.isClosed) {
                        p.length = 32
                        u.receive(p)
                        if (String(p.data, 0, p.length) == "LANE?") answer(p)
                    }
                }
            } catch (e: Exception) { if (!s.isClosed) Log.w(BTAG, "không nghe được lời tìm", e) }
        }, "box-find").start()
    }

    // Trả lời qua đúng mạng của box. Hai Wi‑Fi trùng dải địa chỉ thì trả lời qua cả hai.
    // Lỗi gửi (mạng vừa đổi) chỉ bỏ câu trả lời này: box hỏi lại sau, không được làm chết luồng nghe.
    private fun answer(q: DatagramPacket) {
        val who = q.address
        if (who.hostAddress != asked) { asked = who.hostAddress; DashcamLog.add("box hỏi từ $asked") }
        for (way in paths(who).ifEmpty { listOf<(DatagramSocket) -> Unit>({}) })
            try { DatagramSocket().use { way(it); it.send(DatagramPacket("LANE!".toByteArray(), 5, q.socketAddress)) } }
            catch (e: Exception) { DashcamLog.add("không trả lời được box $asked: ${e.message}") }
    }
    private var asked: String? = null

    @Synchronized fun stop() {
        if (server != null) hear(false)
        try { server?.close() } catch (_: Exception) {}
        server = null
        finder?.close()
        finder = null
        closeClient()
    }

    private fun closeClient() { try { client?.close() } catch (_: Exception) {} }

    // Luồng hiển thị gọi mỗi khung. Chỉ chép ảnh khi box đang xin và ảnh trước đã gửi xong.
    fun push(st: State, bmp: Bitmap, hud: Picture?) {
        val old = state
        state = st
        if (!connected) return
        synchronized(lock) {
            if (old == null || old.level != st.level || old.scan != st.scan) { urgent = true; lock.notifyAll() }
            if (!want || pending || st.at - shotAt < PICTURE_MS) return
            var b = buf
            if (b == null || b.width != bmp.width || b.height != bmp.height)
                b = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888).also { buf = it }
            Canvas(b!!).drawBitmap(bmp, 0f, 0f, null)
            pic = hud
            shotAt = st.at
            want = false
            pending = true
            lock.notifyAll()
        }
    }

    private fun greet(s: ServerSocket, c: Socket) {
        try {
            c.tcpNoDelay = true
            c.soTimeout = 4000
            val out = DataOutputStream(c.getOutputStream())
            val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
            out.write(HELLO); out.write(nonce); out.flush()
            val input = DataInputStream(c.getInputStream())
            val got = ByteArray(32)
            input.readFully(got)
            val key = code
            val ok = synchronized(this) {
                val now = SystemClock.elapsedRealtime()
                if (now < lockUntil) { out.write('W'.code); out.flush(); c.close(); return }
                MessageDigest.isEqual(got, proof(key, "box", nonce)).also {
                    if (it) fails = 0 else if (++fails >= TRIES) { fails = 0; lockUntil = now + LOCK_MS }
                }
            }
            if (!ok) { DashcamLog.add("box nhập sai mã ghép"); out.write('N'.code); out.flush(); c.close(); return }
            out.write('O'.code); out.write(proof(key, "phone", nonce)); out.flush()
            serve(s, c, input, out)
        } catch (e: Exception) {
            Log.d(BTAG, "ngắt: ${e.message}")
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    private fun serve(s: ServerSocket, c: Socket, input: DataInputStream, out: DataOutputStream) {
        // Box nối lại thì thay kết nối cũ
        synchronized(this) {
            if (s.isClosed) return
            closeClient()
            client = c
            told = false; peer = c.inetAddress?.hostAddress ?: ""
            connected = true; dropped = false
            DashcamLog.add("box đã nối từ ${c.inetAddress?.hostAddress}")
        }
        synchronized(lock) { want = false }
        Thread({
            try {
                while (true) {
                    val b = input.read()
                    if (b < 0) break
                    if (b == 'P'.code) { askedAt = SystemClock.elapsedRealtime(); synchronized(lock) { want = true } }
                    if (b == 'D'.code && client === c) { told = true; onSaved() }
                }
            } catch (_: Exception) {}
            try { c.close() } catch (_: Exception) {}
            synchronized(lock) { lock.notifyAll() }
        }, "box-read").start()
        val jpeg = ByteArrayOutputStream(128 * 1024)
        try {
            var next = 0L
            while (!c.isClosed && client === c) {
                val now = SystemClock.elapsedRealtime()
                val shoot: Boolean
                synchronized(lock) {
                    if (!pending && !urgent && now < next) lock.wait(next - now)
                    shoot = pending
                    urgent = false
                }
                val t = SystemClock.elapsedRealtime()
                // Trạng thái luôn đi trước ảnh, để số và cảnh báo không phải chờ ảnh
                send(out, 'S', stateJson(t).toByteArray())
                next = t + STATE_MS
                if (shoot) {
                    val b = buf!!
                    try {
                        pic?.let { Canvas(b).drawPicture(it) }
                        jpeg.reset()
                        b.compress(Bitmap.CompressFormat.JPEG, 65, jpeg)
                    } finally { synchronized(lock) { pending = false; pic = null } }
                    send(out, 'P', jpeg.toByteArray())
                }
            }
        } finally {
            synchronized(this) { if (client === c) { client = null; connected = false; dropped = on; DashcamLog.add("box ngắt") } }
        }
    }

    private fun stateJson(now: Long): String {
        val s = state
        val o = JSONObject()
        if (!told) offer()?.let { o.put("direct", it) }
        if (s == null || now - s.at > STALE_MS) return o.put("run", false).put("say", idleNote()).toString()
        o.put("run", true).put("scan", s.scan).put("level", s.level).put("say", s.say).put("limit", s.limit)
        if (!s.dist.isNaN()) o.put("dist", (s.dist * 10).toInt() / 10.0)
        return o.toString()
    }

    private fun send(out: DataOutputStream, type: Char, body: ByteArray) {
        out.write(type.code)
        out.writeInt(body.size)
        out.write(body)
        out.flush()
    }
}
