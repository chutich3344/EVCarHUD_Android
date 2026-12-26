package com.kevin.evcarhud

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val DTAG = "Dashcam"

// Nhật ký kết nối cam (giữ 200 dòng gần nhất), người dùng sao chép gửi cho nhà phát triển
object DashcamLog {
    private val lines = ArrayDeque<String>()
    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    @Synchronized fun add(s: String) {
        Log.i(DTAG, s)
        lines.addLast(fmt.format(java.util.Date()) + " " + s)
        while (lines.size > 200) lines.removeFirst()
        try { file?.let { if (it.length() > 300_000L) it.renameTo(java.io.File(it.path + ".cu")); it.appendText(lines.last() + "\n") } } catch (_: Throwable) {}
    }
    // Ghi cả ra tệp: app bị đóng giữa chừng thì lần sau gửi nhật ký vẫn còn
    private var file: java.io.File? = null
    @Synchronized fun keepIn(ctx: Context) {
        if (file != null) return
        file = java.io.File(ctx.filesDir, "camlog.txt")
        add("---- mở app ${java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.US).format(java.util.Date())}")
    }
    @Synchronized fun text(): String = lines.joinToString("\n")

    // Mô tả các mạng máy đang có: loại, internet, IP
    fun networks(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        cm.allNetworks.joinToString("; ") { n -> describe(cm, n) } + " | mặc định=" + cm.activeNetwork
    } catch (e: Throwable) { "lỗi đọc mạng: ${e.message}" }

    fun describe(cm: ConnectivityManager, n: Network?): String {
        if (n == null) return "null(Android tự chọn)"
        val c = cm.getNetworkCapabilities(n)
        val kind = when {
            c == null -> "?"
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G"
            c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "khác"
        }
        val inet = if (c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) "+net" else "-net"
        val ip = cm.getLinkProperties(n)?.linkAddresses?.mapNotNull { (it.address as? Inet4Address)?.hostAddress }?.joinToString(",")
        return "$n:$kind$inet[$ip]"
    }
}

// Nối Wi‑Fi của camera hành trình ngay trong app (WifiNetworkSpecifier, Android 10+).
// Mạng này chỉ app dùng, mạng mặc định của máy vẫn là 4G nên HERE / thời tiết vẫn chạy.
// Giữ callback suốt lúc app sống: bỏ callback là Android ngắt Wi‑Fi cam.
object DashcamWifi {
    const val DEFAULT_PASS = "12345678"   // mật khẩu mặc định của phần lớn cam hành trình
    @Volatile var network: Network? = null
        private set
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile var before: () -> Unit = {}     // việc cần làm nốt trên Wi‑Fi chính trước khi vào cam
    @Volatile private var denyUntil = 0L      // vừa bị từ chối: 30 giây sau mới tự hỏi lại, khỏi hiện hộp thoại liên tục

    private val HINTS = listOf("70mai", "cardv", "dvr", "dash", "cam", "novatek", "viofo", "vietmap", "ddpai",
        "xiaomi", "mi_", "nice", "road", "car", "wifi_", "hd_", "fhd", "4k")

    fun looksLikeCam(ssid: String): Boolean { val s = ssid.lowercase(); return HINTS.any { s.contains(it) } }

    // Wi‑Fi quanh xe, tên giống cam xếp trước. Cần quyền vị trí (Android bắt buộc khi quét Wi‑Fi).
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun nearby(ctx: Context): List<String> {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try { wm.startScan() } catch (_: Throwable) {}
        val list = try { wm.scanResults } catch (_: Throwable) { emptyList() }
        return list.mapNotNull { r -> r.SSID?.trim('"')?.takeIf { it.isNotBlank() } }.distinct()
            .sortedWith(compareBy<String>({ !looksLikeCam(it) }, { it.lowercase() }))
    }

    // Tên Wi‑Fi máy đang nối trong Cài đặt Android (cần quyền vị trí, không có thì null)
    @Suppress("DEPRECATION")
    fun systemSsid(ctx: Context): String? = try {
        (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.trim('"')
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    } catch (_: Throwable) { null }

    // Nối Wi‑Fi cam. onResult chạy trên luồng của ConnectivityManager: null = không nối được / người dùng huỷ.
    fun connect(ctx: Context, ssid: String, pass: String, onResult: (Network?) -> Unit) {
        val conc = if (android.os.Build.VERSION.SDK_INT >= 31) try {
            (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isStaConcurrencyForLocalOnlyConnectionsSupported
        } catch (_: Throwable) { null } else null
        DashcamLog.add("nối '$ssid', Wi‑Fi hệ thống='${systemSsid(ctx)}', hỗ trợ 2 Wi‑Fi=$conc, mạng: ${DashcamLog.networks(ctx)}")
        if (systemSsid(ctx) == ssid) {
            DashcamLog.add("máy đã nối sẵn cam trong Cài đặt, dùng luôn")
            release(ctx)
            current(ctx)?.let { onResult(it); return }
        }
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
        release(ctx)
        val req = try {
            val spec = WifiNetworkSpecifier.Builder().setSsid(ssid)
                .apply { if (pass.length >= 8) setWpa2Passphrase(pass) }.build()
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()
        } catch (e: Throwable) { Log.w(DTAG, "specifier", e); onResult(null); return }
        var done = false
        val had = otherWifi(ctx, null)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                DashcamLog.add("Wi‑Fi cam riêng của app đã có: $n")
                network = n
                if (had) judge(ctx, n)
                if (!done) { done = true; onResult(n) }
            }
            override fun onUnavailable() { DashcamLog.add("Android không nối được Wi‑Fi cam (huỷ / sai mật khẩu / hết giờ)"); denyUntil = SystemClock.elapsedRealtime() + 30_000L; if (!done) { done = true; onResult(null) } }
            override fun onLost(n: Network) { DashcamLog.add("mất Wi‑Fi cam $n"); if (network == n) network = null }
        }
        callback = cb
        try { cm.requestNetwork(req, cb, 60_000) } catch (e: Throwable) {
            Log.w(DTAG, "requestNetwork", e); callback = null; if (!done) { done = true; onResult(null) }
        }
    }

    // Gọi từ luồng nền khi mở nguồn Wi‑Fi: chưa nối mà đã lưu tên Wi‑Fi cam thì tự nối lại, chờ tối đa 20 s
    fun ensure(ctx: Context, url: String) {
        if (network != null || SystemClock.elapsedRealtime() < denyUntil) return
        val p = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE)
        val ssid = p.getString("camSsid", null) ?: return
        // Máy đã tự nối Wi‑Fi cam trong Cài đặt Android thì dùng luôn: xin thêm mạng riêng sẽ chiếm suất
        // "Wi‑Fi phụ" mà Android Auto không dây đang dùng, làm rớt Android Auto
        if (systemSsid(ctx) == ssid) { DashcamLog.add("tự nối lại: máy đã nối '$ssid' trong Cài đặt"); return }
        // Không đọc được tên Wi‑Fi (Vị trí đang tắt) nhưng máy đã ở cùng dải IP với cam: xin mạng riêng lúc này sẽ làm rớt chính Wi‑Fi đó
        val host = try { java.net.URI(url).host } catch (_: Throwable) { null }
        if (host != null && systemSsid(ctx) == null && wifiIps(ctx).any { sameNet(it, host) }) { DashcamLog.add("máy đang cùng mạng với $host, dùng luôn"); return }
        if (systemSsid(ctx) != null) before()
        if (network != null) return
        DashcamLog.add("tự nối lại Wi‑Fi cam '$ssid'")
        val pass = p.getString("camPass", DEFAULT_PASS) ?: DEFAULT_PASS
        val latch = CountDownLatch(1)
        connect(ctx, ssid, pass) { latch.countDown() }
        try { latch.await(20, TimeUnit.SECONDS) } catch (_: Throwable) {}
    }

    // Chờ máy vào cùng mạng với cam (người lái vừa bật Wi‑Fi cam, hoặc Android nối chậm). Vào được là đi tiếp ngay.
    fun waitNear(ctx: Context, url: String, maxMs: Long, alive: () -> Boolean) {
        val host = Cam70.hostOf(url) ?: return
        if (!host.startsWith("192.168.")) return
        val t0 = SystemClock.elapsedRealtime()
        while (alive() && SystemClock.elapsedRealtime() - t0 < maxMs) {
            if (wifiIps(ctx).any { sameNet(it, host) }) break
            SystemClock.sleep(150)
        }
        val ms = SystemClock.elapsedRealtime() - t0
        if (ms > 300) DashcamLog.add("chờ Wi‑Fi cam $ms ms")
    }

    // Máy đang dùng Wi‑Fi chính để vào cam: box và hotspot bị rớt. Đổi Wi‑Fi chính sang hotspot thì app tự nối cam bằng đường riêng (ensure).
    // Đã thử và thấy máy chỉ giữ được một Wi‑Fi thì đường riêng cũng làm rớt hotspot, nên cũng tính.
    fun hogs(ctx: Context) = if (network != null) splitFails(ctx) else systemSsid(ctx)?.let { it == saved(ctx) || looksLikeCam(it) } == true

    // Không tin lời Android báo "không hỗ trợ": cứ thử thật, rồi nhớ kết quả của lần thử
    fun splitFails(ctx: Context) = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).getInt("wifiSplit", 0) == 2
    fun claims(ctx: Context): String {
        val w = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        fun ask(sdk: Int, f: () -> Boolean) = if (android.os.Build.VERSION.SDK_INT < sdk) "?" else try { if (f()) "có" else "không" } catch (_: Throwable) { "?" }
        return "cam riêng ${ask(31) { w.isStaConcurrencyForLocalOnlyConnectionsSupported }}, hai Wi-Fi internet ${ask(33) { w.isStaConcurrencyForMultiInternetSupported }}, " +
            "vừa Wi-Fi vừa điểm phát ${ask(30) { w.isStaApConcurrencySupported }}. Thử thật: ${when (ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).getInt("wifiSplit", 0)) { 1 -> "giữ được cả hai"; 2 -> "rớt Wi-Fi chính"; else -> "chưa thử" }}"
    }
    private fun otherWifi(ctx: Context, mine: Network?): Boolean = try {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.allNetworks.any { it != mine && cm.getNetworkCapabilities(it)?.let { c -> c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true }
    } catch (_: Throwable) { false }
    // Có Wi‑Fi chính trước khi nối cam: vài giây sau xem nó còn không
    private fun judge(ctx: Context, mine: Network) = Thread({
        SystemClock.sleep(6000)
        if (network != mine) return@Thread
        val ok = otherWifi(ctx, mine)
        ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).edit().putInt("wifiSplit", if (ok) 1 else 2).apply()
        DashcamLog.add(if (ok) "giữ được cả Wi‑Fi chính và Wi‑Fi cam" else "nối cam xong thì Wi‑Fi chính rớt: máy chỉ giữ một Wi‑Fi")
    }, "wifi-judge").start()
    private fun saved(ctx: Context) = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).getString("camSsid", null)

    // Đã có hình qua Wi‑Fi người dùng tự nối: nhớ tên cam, để lần sau app tự nối riêng mà không chiếm Wi‑Fi của máy
    fun remember(ctx: Context) {
        if (network != null) return
        val s = systemSsid(ctx) ?: return
        if (s == saved(ctx) || !looksLikeCam(s)) return
        ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).edit().putString("camSsid", s).putString("camPass", DEFAULT_PASS).apply()
        DashcamLog.add("nhớ Wi‑Fi cam '$s'")
    }

    fun release(ctx: Context) {
        val cb = callback ?: return
        callback = null
        network = null
        try { ctx.applicationContext.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Throwable) {}
    }

    // Mạng Wi‑Fi để gắn socket: mạng cam app tự nối, không có thì Wi‑Fi máy đang nối
    // Các mạng có thể tới được camera [host], thử lần lượt: mạng app tự nối, Wi‑Fi cùng dải IP với cam,
    // Wi‑Fi khác, cuối cùng null = để Android tự chọn. (Có máy có nhiều mạng Wi‑Fi cùng lúc: Android Auto, cam…)
    fun candidates(ctx: Context, host: String): List<Network?> {
        val out = ArrayList<Network?>()
        network?.let { out += it }
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val prefix = host.substringBeforeLast('.') + "."
            @Suppress("DEPRECATION")
            val wifi = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            val same = wifi.filter { n ->
                cm.getLinkProperties(n)?.linkAddresses?.any { (it.address as? Inet4Address)?.hostAddress?.startsWith(prefix) == true } == true
            }
            out += same
            out += wifi
        } catch (_: Throwable) {}
        out += null
        val r = out.distinct()
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            DashcamLog.add("mạng thử tới $host: " + r.joinToString(" > ") { DashcamLog.describe(cm, it) })
        } catch (_: Throwable) {}
        return r
    }

    fun sameNet(ip: String, host: String) = ip.substringBeforeLast('.') == host.substringBeforeLast('.')

    // Địa chỉ của máy trên các Wi‑Fi đang nối
    fun wifiIps(ctx: Context): List<String> = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .flatMap { n -> cm.getLinkProperties(n)?.linkAddresses?.mapNotNull { (it.address as? Inet4Address)?.hostAddress } ?: emptyList() }
    } catch (_: Throwable) { emptyList() }

    // Vì sao không tới được cam, nói bằng câu người lái làm theo được. [errors] là lỗi của từng mạng đã thử.
    fun whyUnreachable(host: String, ips: List<String>, errors: List<Throwable>): String {
        val text = errors.joinToString(" ") { "${it.message} ${it.cause?.message}" }
        return when {
            ips.isEmpty() -> "Điện thoại chưa vào Wi-Fi của camera."
            ips.none { sameNet(it, host) } -> "Wi-Fi đang nối (${ips.first()}) không phải của camera $host. Chọn lại Wi-Fi camera, hoặc vào Cài đặt để dò lại."
            "EPERM" in text || "EACCES" in text -> "Android đang chặn LANE dùng Wi-Fi. Vào thông tin ứng dụng LANE, cho phép dùng Wi-Fi và mạng."
            "ECONNREFUSED" in text -> "Camera có trả lời nhưng chưa mở hình. Tắt hẳn app 70mai rồi chờ vài giây."
            else -> "Đã vào Wi-Fi camera nhưng camera $host không trả lời. Tắt VPN và app 70mai, hoặc tắt mở lại Wi-Fi của camera."
        }
    }

    fun current(ctx: Context): Network? = network ?: try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    } catch (_: Throwable) { null }
}

// Dò luồng video của cam: thử các IP / cổng / đường dẫn hay gặp (70mai, Novatek CarDV, SigmaStar, HiSilicon…),
// đường nào camera trả lời thì mở thử bằng NetStreamSource, ra được 1 khung hình mới nhận.
object DashcamProbe {
    private val HOSTS = listOf("192.168.0.1", "192.168.1.254", "192.168.169.1", "192.168.1.1",
        "192.168.42.1", "192.168.25.1", "192.168.10.1", "192.168.100.1", "192.168.8.1")
    private val RTSP_PATHS = listOf("/livestream/12", "/livestream/11", "/xxx.mov", "/live", "/live/main",
        "/stream1", "/live/ch00_0", "/av0_0", "/ch0", "/11", "/12", "/1", "/h264", "/")
    private val RTSP_PORTS = intArrayOf(554, 8554)
    private val HTTP = listOf(8192 to "/", 8080 to "/?action=stream", 80 to "/?action=stream",
        8081 to "/", 80 to "/stream", 80 to "/live", 8080 to "/")

    fun find(ctx: Context, given: Network?, alive: () -> Boolean, progress: (String) -> Unit): String? {
        val all = hosts(ctx, given)
        quick70(ctx, given, all.take(2))?.let { return it }
        for (h in all) {
            if (!alive()) return null
            progress("Đang dò $h…")
            // Chọn mạng tới được cam (máy có thể có vài Wi‑Fi cùng lúc, mạng đầu tiên chưa chắc là Wi‑Fi cam)
            val nets = (listOf(given) + DashcamWifi.candidates(ctx, h)).distinct()
            val net = nets.firstOrNull { n -> (RTSP_PORTS.toList() + HTTP.map { it.first }).distinct().any { portOpen(n, h, it) } }
                ?: continue
            val ports = HashMap<Int, Boolean>()
            fun isOpen(port: Int) = ports.getOrPut(port) { portOpen(net, h, port) }
            if (RTSP_PORTS.none { isOpen(it) } && HTTP.none { isOpen(it.first) }) continue
            // Cam chip Novatek chỉ phát luồng khi bật "live view" qua lệnh HTTP
            if (isOpen(80)) httpPing(net, "http://$h/?custom=1&cmd=2015&par=1")
            for (port in RTSP_PORTS) {
                if (!isOpen(port)) continue
                for (p in RTSP_PATHS) {
                    if (!alive()) return null
                    val url = if (port == 554) "rtsp://$h$p" else "rtsp://$h:$port$p"
                    if (Cam70.isPath(p)) Cam70.ipOn(net, h)?.let { Cam70.register(Cam70.Link(net, h, it)) }
                    if (!describeOk(net, h, port, p)) continue
                    progress("Mở thử $url…")
                    if (frameOk(ctx, url)) return url
                }
            }
            for ((port, p) in HTTP) {
                if (!alive()) return null
                if (!isOpen(port)) continue
                val url = if (port == 80) "http://$h$p" else "http://$h:$port$p"
                if (!mjpegOk(net, url)) continue
                progress("Mở thử $url…")
                if (frameOk(ctx, url)) return url
            }
        }
        return null
    }

    // Cam 70mai nhận đăng ký và trả lời DESCRIBE thì chắc chắn đúng đường dẫn: khỏi dò cổng khác, khỏi mở thử rồi đóng rồi mở lại
    internal fun quick70(ctx: Context, given: Network?, hosts: List<String>, port: Int = 554): String? {
        val path = "/livestream/12"
        for (h in hosts) for (n in (listOf(given) + DashcamWifi.candidates(ctx, h)).distinct()) {
            val ip = Cam70.ipOn(n, h) ?: continue
            if (Cam70.register(Cam70.Link(n, h, ip)) != null || !describeOk(n, h, port, path)) continue
            return if (port == 554) "rtsp://$h$path" else "rtsp://$h:$port$path"
        }
        return null
    }

    // Cổng mặc định của mạng Wi‑Fi trước, rồi tới các IP hay gặp cùng dải với máy
    private fun hosts(ctx: Context, net: Network?): List<String> {
        val out = ArrayList<String>()
        val prefixes = ArrayList<String>()
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            cm.getLinkProperties(net ?: DashcamWifi.current(ctx) ?: return HOSTS)?.let { lp ->
                for (r in lp.routes) {
                    val g = r.gateway
                    if (g is Inet4Address && !g.isAnyLocalAddress) out += g.hostAddress ?: continue
                }
                for (la in lp.linkAddresses) {
                    val a = la.address
                    if (a is Inet4Address) a.hostAddress?.let { prefixes += it.substringBeforeLast('.') + "." }
                }
            }
        } catch (_: Throwable) {}
        out += if (prefixes.isEmpty() || net == null) HOSTS else HOSTS.filter { h -> prefixes.any { h.startsWith(it) } }
        return out.distinct()
    }

    private fun socket(net: Network?, host: String, port: Int, timeout: Int): Socket {
        val s = Socket()
        try {
            net?.bindSocket(s)
            s.connect(InetSocketAddress(host, port), timeout)
        } catch (e: Throwable) { try { s.close() } catch (_: Throwable) {}; throw e }
        return s
    }

    private fun portOpen(net: Network?, host: String, port: Int): Boolean =
        try { socket(net, host, port, 600).close(); true } catch (_: Throwable) { false }

    private fun line(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 2000) return sb.toString()
            sb.append(c.toChar())
        }
    }

    // RTSP DESCRIBE: 200 + SDP có video mới tính
    private fun describeOk(net: Network?, host: String, port: Int, path: String): Boolean = try {
        socket(net, host, port, 1500).use { s ->
            s.soTimeout = 2500
            val o = s.getOutputStream()
            o.write("DESCRIBE rtsp://$host:$port$path RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\nUser-Agent: EVCarHUD\r\n\r\n".toByteArray())
            o.flush()
            val i = s.getInputStream()
            val status = line(i) ?: ""
            var len = 0
            while (true) {
                val l = line(i) ?: break
                if (l.isEmpty()) break
                if (l.startsWith("Content-Length", true)) len = l.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            val body = ByteArray(len.coerceIn(0, 16_384))
            var n = 0
            while (n < body.size) { val r = i.read(body, n, body.size - n); if (r < 0) break; n += r }
            status.contains(" 200") && String(body, 0, n).contains("m=video")
        }
    } catch (_: Throwable) { false }

    private fun open(net: Network?, url: String): HttpURLConnection {
        val u = URL(url)
        val c = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 2500
        return c
    }

    private fun httpPing(net: Network?, url: String) {
        try { val c = open(net, url); c.responseCode; c.disconnect() } catch (_: Throwable) {}
    }

    private fun mjpegOk(net: Network?, url: String): Boolean = try {
        val c = open(net, url)
        val ok = c.responseCode == 200 && (c.contentType ?: "").lowercase().let { it.startsWith("multipart") || it.contains("jpeg") }
        c.disconnect()
        ok
    } catch (_: Throwable) { false }

    private fun frameOk(ctx: Context, url: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 8000
        val src = NetStreamSource(ctx, url) { SystemClock.elapsedRealtime() < deadline }
        return try { src.open(); src.nextFrame(0, YuvFrame()) } catch (e: Throwable) {
            Log.d(DTAG, "$url: ${e.message}"); false
        } finally { try { src.release() } catch (_: Throwable) {} }
    }
}
