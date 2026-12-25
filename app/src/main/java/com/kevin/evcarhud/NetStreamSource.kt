package com.kevin.evcarhud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val NTAG = "NetStream"
private const val CONNECT_MS = 5000
private const val READ_MS = 5000

// Camera hành trình qua Wi‑Fi. Không cần thư viện ngoài.
//  - rtsp://…  : RTSP, RTP qua TCP (interleaved), H.264 hoặc H.265, giải mã phần cứng bằng MediaCodec.
//                Hỗ trợ đăng nhập Basic/Digest qua rtsp://user:pass@host/…
//  - http://…  : luồng MJPEG (multipart), kiểu "live view" của nhiều camera chip Novatek (cổng 8192).
// Socket được gắn vào mạng Wi‑Fi (Wi‑Fi camera không có Internet nên Android hay đẩy kết nối sang 4G).
// Giống CameraSource: luôn giữ khung mới nhất, khung cũ bị bỏ khi suy luận chậm hơn camera.
// Để hình trễ ít nhất: luồng đọc mạng chỉ nhận gói và đưa vào bộ giải mã, luồng riêng lấy khung ngay khi giải mã xong
// (dồn nhiều khung thì chỉ chép khung mới nhất), và tự xin lại luồng khi hình bị dồn bên camera.
class NetStreamSource(
    private val context: Context,
    private val url: String,
    private val alive: () -> Boolean
) : FrameSource {
    private val lock = Object()
    private val back = YuvFrame()
    private var ready = false
    @Volatile private var closed = false
    @Volatile private var error: Throwable? = null
    private var reader: Thread? = null
    private var socket: Socket? = null
    @Volatile private var rtsp: Rtsp? = null
    private var decoder: LiveDecoder? = null
    private val clock = LiveClock()
    @Volatile private var lowDelay = true     // false khi luồng có khung B: phải để bộ giải mã sắp xếp lại
    private var wifiLocks: List<WifiManager.WifiLock> = emptyList()

    override var frameUs = 33_333L
        private set
    private var lastPts = -1L
    @Volatile private var mai70: Thread? = null      // luồng giữ đăng ký với cam 70mai
    val is70mai get() = mai70 != null
    @Volatile private var mai70Error: String? = null

    private fun live() = !closed && alive()

    override fun open() {
        val u = try { URI(url) } catch (e: Throwable) { throw IllegalStateException("Địa chỉ luồng không hợp lệ: $url") }
        val scheme = u.scheme?.lowercase()
        if (scheme != "rtsp" && scheme != "http") throw IllegalStateException("Chỉ hỗ trợ rtsp:// hoặc http:// (MJPEG)")
        val host = u.host ?: throw IllegalStateException("Thiếu địa chỉ IP camera trong $url")
        val port = if (u.port > 0) u.port else if (scheme == "rtsp") 554 else 80
        lockWifi()
        if (scheme == "rtsp") {
            if (Cam70.isPath(u.path)) registerCam70(host)
            rtsp = openRtsp(u, host, port)
            reader = Thread({ guard { rtspLoop(u, host, port) } }, "rtsp-src").also { it.start() }
        } else {
            val s = connect(host, port)
            val input = BufferedInputStream(s.getInputStream(), 64 * 1024)
            val out = s.getOutputStream()
            val path = (u.rawPath ?: "/").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
            out.write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: keep-alive\r\n\r\n".toByteArray())
            out.flush()
            val status = readLine(input) ?: throw IllegalStateException("Camera không trả lời")
            if (!status.contains(" 200")) throw IllegalStateException("Camera trả về: $status")
            while (true) { val l = readLine(input) ?: break; if (l.isEmpty()) break }
            reader = Thread({ guard { mjpeg(input) } }, "mjpeg-src").also { it.start() }
        }
    }

    // Cam 70mai phải đăng ký trước rồi mới xin hình (Cam70.kt)
    private fun registerCam70(host: String) {
        val l = Cam70.link(context, host) ?: return   // chưa vào Wi‑Fi cam: để bước kết nối nói rõ lý do
        val e = Cam70.register(l)
        DashcamLog.add("đăng ký 70mai với IP ${l.ip}: ${e ?: "cam đã nhận"}")
        mai70Error = e
        if (e != null) return                         // cam khác cũng có thể dùng đường dẫn này: cứ thử xin hình
        udpHosts.add(host)
        mai70 = Cam70.keep(l) { live() }
    }

    // Nhiều cam (SigmaStar, 70mai…) chỉ phát RTP qua UDP. Cam nào đã biết thì vào thẳng UDP, khỏi chờ TCP hết giờ mỗi lần mở lại.
    private fun openRtsp(u: URI, host: String, port: Int): Rtsp {
        fun start(udp: Boolean): Rtsp {
            val s = connect(host, port)
            val x = Rtsp(u, BufferedInputStream(s.getInputStream(), 64 * 1024), s.getOutputStream(), udp)
            try { x.handshake() } catch (e: Throwable) {   // lỗi đăng nhập / sai đường dẫn báo ngay khi mở
                x.close()
                try { s.close() } catch (_: Throwable) {}
                throw e
            }
            return x
        }
        val udpFirst = host in udpHosts
        val x = try { start(udpFirst) } catch (e: SetupFailed) {
            DashcamLog.add("SETUP ${if (udpFirst) "UDP" else "TCP"} không được (${e.message}), thử ${if (udpFirst) "TCP" else "UDP"}")
            try { start(!udpFirst) } catch (_: SetupFailed) { throw IllegalStateException("Camera không nhận lệnh SETUP (cả TCP lẫn UDP)") }
        }
        if (x.udp) udpHosts.add(host) else udpHosts.remove(host)
        return x
    }

    private fun rtspLoop(u: URI, host: String, port: Int) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        val backlog = BacklogGuard()
        while (live()) {
            val x = rtsp ?: return
            x.stream(backlog)
            if (!live()) return
            DashcamLog.add("hình dồn ${clock.lagUs / 1000} ms bên camera, xin lại luồng")
            x.bye(); x.close()
            try { socket?.close() } catch (_: Throwable) {}
            rtsp = openRtsp(u, host, port)
            clock.restart()
        }
    }

    // Wi‑Fi tiết kiệm pin gom gói theo nhịp 100-300 ms rồi mới nhận: tắt chế độ đó trong lúc xem cam
    @Suppress("DEPRECATION")
    private fun lockWifi() {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        wifiLocks = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF).mapNotNull { m ->
            try { wm.createWifiLock(m, "LANE:cam$m").apply { setReferenceCounted(false); acquire() } }
            catch (e: Throwable) { Log.w(NTAG, "WifiLock $m", e); null }
        }
    }

    // Ưu tiên Wi‑Fi cam do app tự nối (DashcamScan.kt), không có thì Wi‑Fi máy đang nối
    // Thử lần lượt từng mạng có thể tới cam (máy có thể đang có nhiều Wi‑Fi: cam, Android Auto…)
    private fun connect(host: String, port: Int): Socket {
        val nets = DashcamWifi.candidates(context, host)
        val errors = ArrayList<Throwable>()
        for (n in nets) {
            val s = Socket()
            try {
                n?.bindSocket(s)
                s.connect(InetSocketAddress(host, port), if (nets.size > 1) 2500 else CONNECT_MS)
            } catch (e: Throwable) {
                DashcamLog.add("không tới được $host:$port qua $n: ${e.javaClass.simpleName} ${e.message}")
                errors += e
                try { s.close() } catch (_: Throwable) {}
                continue
            }
            s.soTimeout = READ_MS
            s.tcpNoDelay = true
            socket = s
            if (closed) { s.close(); throw IllegalStateException("Đã dừng camera") }
            boundNet = n
            DashcamLog.add("đã kết nối $host:$port qua $n")
            return s
        }
        throw IllegalStateException(DashcamWifi.whyUnreachable(host, DashcamWifi.wifiIps(context), errors))
    }

    @Volatile private var boundNet: Network? = null

    private class SetupFailed(msg: String) : Exception(msg)

    private companion object {
        val udpHosts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    }

    private fun guard(body: () -> Unit) {
        try { body() } catch (e: Throwable) {
            if (!closed) {
                Log.e(NTAG, "luồng lỗi", e)
                synchronized(lock) { error = if (e is java.net.SocketTimeoutException) IllegalStateException("Camera Wi‑Fi không gửi hình") else e; lock.notifyAll() }
            }
        }
    }

    private fun publish(ptsUs: Long, rxMs: Long, lagMs: Long) {
        // gọi trong synchronized(lock) sau khi đã ghi back
        if (lastPts >= 0) {
            val d = ptsUs - lastPts
            if (d in 5_000L..200_000L) frameUs = (frameUs * 9 + d) / 10
        }
        lastPts = ptsUs
        back.ptsUs = ptsUs
        back.rxMs = rxMs
        back.lagMs = lagMs
        ready = true
        lock.notifyAll()
    }

    override fun nextFrame(minPtsUs: Long, dst: YuvFrame): Boolean {
        return synchronized(lock) {
            while (!ready) {
                error?.let { throw it }
                if (!live()) return false
                lock.wait(100)
            }
            ready = false
            dst.copyFromSwap(back)
            true
        }
    }

    override fun release() {
        closed = true
        mai70?.interrupt()
        synchronized(lock) { lock.notifyAll() }
        try { rtsp?.bye() } catch (_: Throwable) {}
        try { socket?.close() } catch (_: Throwable) {}
        try { rtsp?.close() } catch (_: Throwable) {}
        try { reader?.join(2000) } catch (_: Throwable) {}
        decoder?.close()
        for (l in wifiLocks) try { l.release() } catch (_: Throwable) {}
        wifiLocks = emptyList()
        decoder = null; socket = null; reader = null; rtsp = null
    }

    // ---------------- MJPEG ----------------

    private fun mjpeg(input: InputStream) {
        val jpg = ByteArrayOutputStream(256 * 1024)
        val opts = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var px = IntArray(0)
        val t0 = System.nanoTime()
        var prev = -1
        var inJpeg = false
        while (live()) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("Camera đóng luồng")
            if (!inJpeg) {
                if (prev == 0xFF && b == 0xD8) { inJpeg = true; jpg.reset(); jpg.write(0xFF); jpg.write(0xD8) }
            } else {
                jpg.write(b)
                if (prev == 0xFF && b == 0xD9) {
                    inJpeg = false
                    prev = -1
                    if (input.available() > jpg.size()) continue   // đã có sẵn ảnh mới hơn: bỏ ảnh này cho kịp
                    val rx = SystemClock.elapsedRealtime()
                    val data = jpg.toByteArray()
                    val bmp = try { BitmapFactory.decodeByteArray(data, 0, data.size, opts) } catch (_: Throwable) { null }
                    if (bmp != null) {
                        opts.inBitmap = bmp
                        val w = bmp.width and 1.inv()
                        val h = bmp.height and 1.inv()
                        if (px.size != w * h) px = IntArray(w * h)
                        bmp.getPixels(px, 0, w, 0, 0, w, h)
                        synchronized(lock) {
                            if (closed) return
                            rgbToYuv(px, w, h, back)
                            publish((System.nanoTime() - t0) / 1000L, rx, 0L)
                        }
                    }
                }
            }
            prev = b
        }
    }

    // ARGB -> YUV420 phẳng (BT.709 dải giới hạn, khớp DisplayConverter); chroma lấy điểm góc trên trái mỗi ô 2x2
    private fun rgbToYuv(px: IntArray, w: Int, h: Int, f: YuvFrame) {
        val cw = w / 2
        val ch = h / 2
        if (f.yArr.size != w * h) f.yArr = ByteArray(w * h)
        if (f.uArr.size != cw * ch) { f.uArr = ByteArray(cw * ch); f.vArr = ByteArray(cw * ch) }
        f.w = w; f.h = h; f.yRow = w; f.uvRow = cw; f.uvPix = 1
        val yA = f.yArr; val uA = f.uArr; val vA = f.vArr
        for (y in 0 until h) {
            val row = y * w
            val crow = (y shr 1) * cw
            for (x in 0 until w) {
                val c = px[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                yA[row + x] = (16 + ((47 * r + 157 * g + 16 * b) shr 8)).toByte()
                if ((x or y) and 1 == 0) {
                    val i = crow + (x shr 1)
                    uA[i] = (128 + ((-26 * r - 87 * g + 112 * b) shr 8)).toByte()
                    vA[i] = (128 + ((112 * r - 102 * g - 10 * b) shr 8)).toByte()
                }
            }
        }
    }

    // ---------------- RTSP ----------------

    private inner class Rtsp(private val u: URI, private val input: BufferedInputStream, private val out: OutputStream,
                             val udp: Boolean) {
        private var rtpSock: DatagramSocket? = null
        private var rtcpSock: DatagramSocket? = null
        private val base = URI(u.scheme, null, u.host, u.port, u.path, u.query, null).toString()
        private val user = u.userInfo?.substringBefore(':')
        private val pass = u.userInfo?.substringAfter(':', "")
        private var cseq = 0
        private var session: String? = null
        private var timeoutS = 60
        private var authHeader: ((String, String) -> String)? = null
        private var h265 = false
        private var pt = -1
        private val params = ArrayList<ByteArray>()   // VPS/SPS/PPS lấy từ SDP

        private inner class Resp(val code: Int, val headers: Map<String, String>, val body: String)

        // Báo camera ngừng phát: không báo thì nhiều cam giữ phiên cũ tới hết giờ, mở lại bị từ chối hoặc phải chia băng thông
        fun bye() {
            val id = session ?: return
            session = null
            try {
                val sb = "TEARDOWN $base RTSP/1.0\r\nCSeq: ${++cseq}\r\nSession: $id\r\n" +
                        (authHeader?.let { "Authorization: ${it("TEARDOWN", base)}\r\n" } ?: "") + "\r\n"
                out.write(sb.toByteArray()); out.flush()
            } catch (_: Throwable) {}
        }

        fun close() {
            try { rtpSock?.close() } catch (_: Throwable) {}
            try { rtcpSock?.close() } catch (_: Throwable) {}
        }

        private fun request(method: String, uri: String, extra: String = ""): Resp {
            var r = try { send(method, uri, extra) } catch (e: SocketTimeoutException) {
                if (method == "SETUP") throw SetupFailed("không trả lời")
                throw IllegalStateException(mai70Error?.let { "Camera 70mai chưa nhận đăng ký ($it). Tắt mở lại Wi-Fi của camera." }
                    ?: "Camera không trả lời lệnh $method (luồng có thể bị khoá hoặc sai đường dẫn)")
            }
            if (r.code == 401 && user != null && authHeader == null) {
                val wa = r.headers["www-authenticate"] ?: throw IllegalStateException("Camera đòi đăng nhập")
                authHeader = makeAuth(wa)
                r = send(method, uri, extra)
            }
            if (r.code == 401) throw IllegalStateException("Sai tài khoản/mật khẩu camera (thêm rtsp://user:pass@… vào địa chỉ)")
            if (r.code != 200) {
                if (method == "SETUP") throw SetupFailed("mã ${r.code}")
                throw IllegalStateException("$method lỗi ${r.code}")
            }
            return r
        }

        private fun send(method: String, uri: String, extra: String): Resp {
            val sb = StringBuilder()
            sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
            sb.append("CSeq: ").append(++cseq).append("\r\n")
            sb.append("User-Agent: EVCarHUD\r\n")
            session?.let { sb.append("Session: ").append(it).append("\r\n") }
            authHeader?.let { sb.append("Authorization: ").append(it(method, uri)).append("\r\n") }
            sb.append(extra)
            sb.append("\r\n")
            out.write(sb.toString().toByteArray())
            out.flush()
            while (true) {
                // Bỏ qua gói RTP lọt vào giữa (sau PLAY)
                input.mark(1)
                val first = input.read()
                if (first < 0) throw IllegalStateException("Camera đóng kết nối")
                if (first == '$'.code) { skipInterleaved(); continue }
                input.reset()
                return readResponse()
            }
        }

        private fun readResponse(): Resp {
            val status = readLine(input) ?: throw IllegalStateException("Camera đóng kết nối")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val hs = HashMap<String, String>()
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) hs[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val n = hs["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(n)
            readFully(input, body, 0, n)
            return Resp(code, hs, String(body))
        }

        private fun skipInterleaved() {
            input.read()
            val len = (input.read() shl 8) or input.read()
            var left = len
            while (left > 0) { val k = input.skip(left.toLong()).toInt(); if (k <= 0) break; left -= k }
        }

        private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun makeAuth(wa: String): (String, String) -> String {
            val p = pass ?: ""
            if (wa.startsWith("Basic", ignoreCase = true)) {
                val tok = Base64.encodeToString("$user:$p".toByteArray(), Base64.NO_WRAP)
                return { _, _ -> "Basic $tok" }
            }
            fun field(k: String) = Regex("$k=\"([^\"]*)\"").find(wa)?.groupValues?.get(1) ?: ""
            val realm = field("realm")
            val nonce = field("nonce")
            val ha1 = md5("$user:$realm:$p")
            return { m, uri ->
                val resp = md5("$ha1:$nonce:${md5("$m:$uri")}")
                "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$resp\""
            }
        }

        fun handshake() {
            if (mai70 != null) request("OPTIONS", base)   // cùng thứ tự lệnh với bản 0.1.237
            val d = request("DESCRIBE", base, "Accept: application/sdp\r\n")
            val contentBase = d.headers["content-base"] ?: d.headers["content-location"] ?: base
            // Chỉ lấy phần m=video của SDP
            var inVideo = false
            var control: String? = null
            for (raw in d.body.lines()) {
                val l = raw.trim()
                if (l.startsWith("m=")) {
                    inVideo = l.startsWith("m=video")
                    if (inVideo) pt = l.split(' ').getOrNull(3)?.toIntOrNull() ?: -1
                    continue
                }
                if (!inVideo) continue
                when {
                    l.startsWith("a=rtpmap:") -> {
                        val enc = l.substringAfter(' ').uppercase()
                        if (enc.startsWith("H265") || enc.startsWith("HEVC")) h265 = true
                        else if (!enc.startsWith("H264")) throw IllegalStateException("Camera gửi $enc, chỉ hỗ trợ H.264/H.265")
                    }
                    l.startsWith("a=control:") -> control = l.substringAfter("a=control:").trim()
                    l.startsWith("a=fmtp:") -> {
                        for (kv in l.substringAfter(' ').split(';')) {
                            val k = kv.substringBefore('=').trim()
                            val v = kv.substringAfter('=', "").trim()
                            when (k) {
                                "sprop-parameter-sets" -> v.split(',').forEach { addParam(it) }
                                "sprop-vps", "sprop-sps", "sprop-pps" -> addParam(v)
                            }
                        }
                    }
                }
            }
            if (pt < 0) throw IllegalStateException("Luồng không có hình (SDP không có m=video)")
            val ctl = control
            val track = when {
                ctl == null || ctl == "*" -> contentBase
                ctl.startsWith("rtsp://", ignoreCase = true) -> ctl
                else -> contentBase.trimEnd('/') + "/" + ctl
            }
            val transport = if (udp) {
                openUdp()
                "Transport: ${if (mai70 != null) "RTP/AVP/UDP" else "RTP/AVP"};unicast;client_port=${rtpSock!!.localPort}-${rtpSock!!.localPort + 1}\r\n"
            } else "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n"
            val s = request("SETUP", track, transport)
            val sh = s.headers["session"] ?: throw IllegalStateException("Camera không trả Session")
            session = sh.substringBefore(';').trim()
            Regex("timeout=(\\d+)").find(sh)?.groupValues?.get(1)?.toIntOrNull()?.let { timeoutS = it.coerceIn(10, 120) }
            request("PLAY", contentBase, "Range: npt=0.000-\r\n")
            DashcamLog.add("RTSP ${if (h265) "H.265" else "H.264"} pt=$pt track=$track ${if (udp) "UDP" else "TCP"}")
        }

        // Cặp cổng UDP chẵn/lẻ cho RTP/RTCP, gắn vào Wi‑Fi cam
        private fun openUdp() {
            val net = boundNet
            repeat(10) {
                val a = DatagramSocket(null)
                try {
                    a.reuseAddress = true
                    a.bind(InetSocketAddress(0))
                    if (a.localPort % 2 != 0) { a.close(); return@repeat }
                    val b = DatagramSocket(null)
                    try { b.bind(InetSocketAddress(a.localPort + 1)) } catch (_: Throwable) { b.close(); a.close(); return@repeat }
                    net?.let { n -> try { n.bindSocket(a); n.bindSocket(b) } catch (e: Throwable) { Log.w(NTAG, "UDP không gắn được Wi‑Fi", e) } }
                    a.receiveBufferSize = 1 shl 20
                    a.soTimeout = READ_MS
                    rtpSock = a; rtcpSock = b
                    return
                } catch (e: Throwable) { try { a.close() } catch (_: Throwable) {} }
            }
            val a = DatagramSocket()
            net?.let { n -> try { n.bindSocket(a) } catch (_: Throwable) {} }
            a.receiveBufferSize = 1 shl 20
            a.soTimeout = READ_MS
            rtpSock = a
        }

        // Nhận RTP qua UDP; kết nối RTSP chỉ để giữ phiên
        private fun streamUdp(rtp: RtpAssembler) {
            val sock = rtpSock ?: throw IllegalStateException("Thiếu cổng UDP")
            val buf = ByteArray(65536)
            val dp = DatagramPacket(buf, buf.size)
            var lastKeep = System.currentTimeMillis()
            while (live()) {
                val now = System.currentTimeMillis()
                if (now - lastKeep > timeoutS * 500L) {
                    lastKeep = now
                    val sb = "GET_PARAMETER $base RTSP/1.0\r\nCSeq: ${++cseq}\r\nSession: $session\r\n" +
                            (authHeader?.let { "Authorization: ${it("GET_PARAMETER", base)}\r\n" } ?: "") + "\r\n"
                    out.write(sb.toByteArray()); out.flush()
                    // đọc bỏ trả lời giữ phiên cho khỏi đầy bộ đệm
                    try { while (input.available() > 0) input.skip(input.available().toLong()) } catch (_: Throwable) {}
                }
                dp.setLength(buf.size)
                sock.receive(dp)
                rtp.packet(buf, dp.length)
            }
        }

        private fun addParam(b64: String) {
            if (b64.isEmpty()) return
            try { params.add(Base64.decode(b64, Base64.DEFAULT)) } catch (_: Throwable) {}
        }

        private var gotKey = false

        // Trả về khi luồng dừng, hoặc khi hình dồn quá lâu và cần xin lại luồng (chỉ TCP: UDP không dồn gói, trễ thì mất luôn)
        fun stream(backlog: BacklogGuard) {
            var restart = false
            lateinit var rtp: RtpAssembler
            rtp = RtpAssembler(h265, pt, lowDelay) { data, key, ts ->
                feed(rtp, data, key, ts)
                if (!udp && backlog.shouldRestart(clock.lagUs, SystemClock.elapsedRealtime())) restart = true
            }
            for (p in params) rtp.parameter(p)
            if (udp) { streamUdp(rtp); return }
            var lastKeep = System.currentTimeMillis()
            val hdr = ByteArray(3)
            var pkt = ByteArray(65536)
            while (live() && !restart) {
                // Giữ phiên: nhiều camera ngắt nếu không có yêu cầu nào trong khoảng timeout
                val now = System.currentTimeMillis()
                if (now - lastKeep > timeoutS * 500L) {
                    lastKeep = now
                    val sb = "GET_PARAMETER $base RTSP/1.0\r\nCSeq: ${++cseq}\r\nSession: $session\r\n" +
                            (authHeader?.let { "Authorization: ${it("GET_PARAMETER", base)}\r\n" } ?: "") + "\r\n"
                    out.write(sb.toByteArray()); out.flush()
                }
                val first = input.read()
                if (first < 0) throw IllegalStateException("Camera đóng luồng")
                if (first != '$'.code) {
                    // Trả lời RTSP (giữ phiên) xen giữa: đọc bỏ
                    if (first == 'R'.code) { readLine(input); while (true) { val l = readLine(input) ?: break; if (l.isEmpty()) break } }
                    continue
                }
                readFully(input, hdr, 0, 3)
                val ch = hdr[0].toInt() and 0xFF
                val len = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                if (pkt.size < len) pkt = ByteArray(len)
                readFully(input, pkt, 0, len)
                if (ch == 0) rtp.packet(pkt, len)   // kênh 1 = RTCP
            }
        }

        private fun feed(rtp: RtpAssembler, data: ByteArray, key: Boolean, ts: Long) {
            val rx = SystemClock.elapsedRealtime()
            clock.frame(ts, System.nanoTime() / 1000L)
            if (lowDelay && !h265 && !rtp.lowDelay) {
                DashcamLog.add("luồng có khung B, để bộ giải mã sắp xếp lại thứ tự")
                lowDelay = false
                decoder?.close(); decoder = null
                gotKey = false
            }
            if (!gotKey && !key) return          // chờ khung khoá đầu tiên
            val d = decoder ?: newDecoder(rtp)?.also { decoder = it } ?: return
            gotKey = true
            d.feed(data, key, clock.ptsUs, rx, clock.lagUs / 1000L)
            lostPackets = rtp.lost
        }

        private fun newDecoder(rtp: RtpAssembler): LiveDecoder? {
            val s = rtp.sps ?: return null
            val pp = rtp.pps ?: return null
            val v = rtp.vps
            if (h265 && v == null) return null
            return LiveDecoder(h265, if (h265) listOf(annexB(v!!, s, pp)) else listOf(annexB(s), annexB(pp)))
        }

        private fun annexB(vararg ns: ByteArray): ByteBuffer {
            val o = ByteArrayOutputStream()
            for (n in ns) { o.write(byteArrayOf(0, 0, 0, 1)); o.write(n) }
            return ByteBuffer.wrap(o.toByteArray())
        }
    }

    // Số gói bị mất và số khung phải bỏ vì bộ giải mã đầy, cho dòng nhật ký
    @Volatile private var lostPackets = 0L
    @Volatile private var droppedFrames = 0
    fun health() = "${if (rtsp?.udp == true) "UDP" else "TCP"}, mất $lostPackets gói, bỏ $droppedFrames khung"

    // ---------------- Giải mã ----------------

    // Luồng mạng gọi feed(); luồng "cam-out" đứng chờ sẵn ở đầu ra nên khung vừa giải mã xong là có ngay.
    // Trước đây chỉ nhìn đầu ra khi có gói mạng mới tới, khung nào cũng phải chờ thêm tới khung kế tiếp.
    private inner class LiveDecoder(h265: Boolean, csd: List<ByteBuffer>) {
        private val codec: MediaCodec
        private val times = ConcurrentHashMap<Long, LongArray>()   // pts -> (lúc nhận, trễ mạng)
        @Volatile private var stop = false
        private val out: Thread

        init {
            val mime = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            // Khoá riêng của hãng chip có thể làm vài máy từ chối cấu hình: hỏng thì mở lại bằng cấu hình thường
            codec = try { start(mime, csd, fast = true) } catch (e: Throwable) {
                DashcamLog.add("giải mã trễ thấp không được (${e.message}), dùng cấu hình thường")
                start(mime, csd, fast = false)
            }
            DashcamLog.add("bộ giải mã ${codec.name}")
            out = Thread({ guard { drain() } }, "cam-out").also { it.start() }
        }

        private fun start(mime: String, csd: List<ByteBuffer>, fast: Boolean): MediaCodec {
            val fmt = MediaFormat.createVideoFormat(mime, 1920, 1080)
            csd.forEachIndexed { i, b -> fmt.setByteBuffer("csd-$i", b.duplicate()) }
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)   // trả khung ngay, không giữ lại
            if (fast) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)                        // thời gian thực
                fmt.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)         // Snapdragon
                fmt.setInteger("vdec-lowlatency", 1)                               // MediaTek
            }
            val c = MediaCodec.createDecoderByType(mime)
            try { c.configure(fmt, null, null, 0); c.start() } catch (e: Throwable) { c.release(); throw e }
            return c
        }

        fun feed(data: ByteArray, key: Boolean, pts: Long, rxMs: Long, lagMs: Long) {
            val ii = codec.dequeueInputBuffer(50_000)
            if (ii < 0) { droppedFrames++; return }      // bộ giải mã đầy: bỏ khung (luồng trực tiếp, ưu tiên độ trễ thấp)
            val buf = codec.getInputBuffer(ii)
            if (buf == null || data.size > buf.capacity()) { codec.queueInputBuffer(ii, 0, 0, pts, 0); droppedFrames++; return }
            buf.clear()
            buf.put(data)
            if (times.size > 64) times.clear()           // khung hỏng không ra hình thì mốc giờ của nó bị bỏ lại
            times[pts] = longArrayOf(rxMs, lagMs)
            codec.queueInputBuffer(ii, 0, data.size, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }

        private fun drain() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            var info = MediaCodec.BufferInfo()
            var peek = MediaCodec.BufferInfo()
            while (!stop && !closed) {
                var oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi < 0) continue
                // Đã có khung mới hơn: trả khung cũ ngay, khỏi tốn công chép
                while (true) {
                    val n = codec.dequeueOutputBuffer(peek, 0)
                    if (n < 0) break
                    times.remove(info.presentationTimeUs)
                    codec.releaseOutputBuffer(oi, false)
                    oi = n
                    val t = info; info = peek; peek = t
                }
                try { if (info.size > 0) copy(oi, info.presentationTimeUs) } finally { codec.releaseOutputBuffer(oi, false) }
            }
        }

        private fun copy(oi: Int, pts: Long) {
            val at = times.remove(pts)
            val img = codec.getOutputImage(oi) ?: return
            try {
                if (img.format == ImageFormat.YUV_420_888) synchronized(lock) {
                    if (!closed) {
                        val pl = img.planes
                        back.w = img.width
                        back.h = img.height
                        back.yArr = grab(pl[0].buffer, back.yArr)
                        back.uArr = grab(pl[1].buffer, back.uArr)
                        back.vArr = grab(pl[2].buffer, back.vArr)
                        back.yRow = pl[0].rowStride
                        back.uvRow = pl[1].rowStride
                        back.uvPix = pl[1].pixelStride
                        publish(pts, at?.get(0) ?: SystemClock.elapsedRealtime(), at?.get(1) ?: 0L)
                    }
                }
            } finally { img.close() }
        }

        private fun grab(b: ByteBuffer, old: ByteArray): ByteArray {
            val n = b.remaining()
            val arr = if (old.size == n) old else ByteArray(n)
            b.get(arr, 0, n)
            return arr
        }

        fun close() {
            stop = true
            try { out.join(1000) } catch (_: Throwable) {}
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
        }
    }
}

private fun readLine(input: InputStream): String? {
    val sb = StringBuilder()
    while (true) {
        val c = input.read()
        if (c < 0) return if (sb.isEmpty()) null else sb.toString()
        if (c == '\n'.code) return sb.toString().trimEnd('\r')
        sb.append(c.toChar())
        if (sb.length > 8192) return sb.toString()
    }
}

private fun readFully(input: InputStream, b: ByteArray, off: Int, n: Int) {
    var got = 0
    while (got < n) {
        val k = input.read(b, off + got, n - got)
        if (k < 0) throw IllegalStateException("Camera đóng luồng")
        got += k
    }
}

// Hoán đổi bộ đệm giữa hai YuvFrame (không sao chép dữ liệu)
internal fun YuvFrame.copyFromSwap(o: YuvFrame) {
    val w0 = w; w = o.w; o.w = w0
    val h0 = h; h = o.h; o.h = h0
    val y0 = yArr; yArr = o.yArr; o.yArr = y0
    val u0 = uArr; uArr = o.uArr; o.uArr = u0
    val v0 = vArr; vArr = o.vArr; o.vArr = v0
    val yr = yRow; yRow = o.yRow; o.yRow = yr
    val ur = uvRow; uvRow = o.uvRow; o.uvRow = ur
    val up = uvPix; uvPix = o.uvPix; o.uvPix = up
    val pt = ptsUs; ptsUs = o.ptsUs; o.ptsUs = pt
    val rx = rxMs; rxMs = o.rxMs; o.rxMs = rx
    val lg = lagMs; lagMs = o.lagMs; o.lagMs = lg
}
