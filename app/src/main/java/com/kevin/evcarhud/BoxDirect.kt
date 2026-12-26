package com.kevin.evcarhud

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.security.SecureRandom

// Đường nối thẳng điện thoại với box bằng Wi‑Fi Direct. Điện thoại ở Wi‑Fi của cam, box vẫn ở Wi‑Fi có internet của nó:
// đường này chỉ chở dữ liệu LANE, không chia sẻ 5G. Cần vì máy thử (OPPO) chỉ giữ được một Wi‑Fi.
// Điện thoại lập nhóm (địa chỉ 192.168.49.1), box vào bằng tên và mật khẩu nhóm rồi nối cổng 47620 như cũ, vẫn phải đúng mã ghép.
// Tên và mật khẩu nhóm là ngẫu nhiên, chỉ đưa cho box đã nhập đúng mã (BoxLink, mục "direct"), lúc hai máy còn chung một Wi‑Fi.
class BoxDirect(private val ctx: Context, private val prefs: SharedPreferences, private val want: () -> Boolean) {
    var up by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var saved by mutableStateOf(prefs.getBoolean("directOk", false))      // box đã báo nhớ tên và mật khẩu nhóm
        private set

    private val main = Handler(Looper.getMainLooper())
    private val mgr by lazy { ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager }
    private var ch: WifiP2pManager.Channel? = null
    private var ticking = false
    private var busy = false
    private var waitTill = 0L

    @get:Synchronized private val name: String
        get() = prefs.getString("directName", null) ?: ("DIRECT-LN-LANE" + random(4)).also { prefs.edit().putString("directName", it).putString("directPass", random(20)).apply() }
    fun offer(): JSONObject { val n = name; return JSONObject().put("ssid", n).put("pass", prefs.getString("directPass", "")).put("ip", OWNER) }
    fun boxSaved() { if (!saved) DashcamLog.add("box đã nhớ đường nối thẳng"); prefs.edit().putBoolean("directOk", true).apply(); saved = true }
    // Đổi mã ghép: box cũ cũng không được vào đường nối thẳng nữa
    @Synchronized fun forget() {
        prefs.edit().remove("directName").remove("directPass").putBoolean("directOk", false).apply()
        saved = false
        main.post { if (up) close() }
    }

    fun allowed() = ctx.checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun start() { main.post { if (!ticking) { ticking = true; tick.run() } } }
    private val tick = object : Runnable {
        override fun run() {
            if (!want()) { if (up) close(); error = ""; ticking = false; return }
            look()
            main.postDelayed(this, TICK_MS)
        }
    }

    // Nhóm của mình còn không, chưa có thì lập. Nhóm của app khác (truyền màn hình, chia sẻ tệp) thì để yên, chờ họ xong.
    @SuppressLint("MissingPermission")
    private fun look() {
        if (!allowed()) { up = false; error = NEED; return }
        val m = mgr ?: run { error = "Máy không có Wi-Fi Direct"; return }
        if (busy) return
        try {
            val c = ch ?: m.initialize(ctx, Looper.getMainLooper()) { ch = null; up = false }.also { ch = it }
            m.requestGroupInfo(c) { g ->
                val mine = g != null && g.isGroupOwner && g.networkName == name
                if (up && !mine) DashcamLog.add("đường nối thẳng cho box bị đóng")
                up = mine
                if (mine) { error = ""; return@requestGroupInfo }
                if (g != null) { error = "App khác đang dùng Wi-Fi Direct"; return@requestGroupInfo }
                if (!busy && want() && android.os.SystemClock.elapsedRealtime() >= waitTill) create(m, c)
            }
        } catch (e: Exception) { fail("${e.javaClass.simpleName} ${e.message ?: ""}") }
    }

    @SuppressLint("MissingPermission")
    private fun create(m: WifiP2pManager, c: WifiP2pManager.Channel) {
        val o = offer()
        busy = true
        main.postDelayed({ busy = false }, 15_000)       // Android không trả lời thì lần sau thử lại
        m.createGroup(c, WifiP2pConfig.Builder().setNetworkName(o.getString("ssid")).setPassphrase(o.getString("pass")).build(), object : WifiP2pManager.ActionListener {
            override fun onSuccess() { busy = false; up = true; error = ""; DashcamLog.add("đã mở đường nối thẳng cho box"); if (!want()) close() }
            override fun onFailure(why: Int) { busy = false; fail(when (why) { WifiP2pManager.P2P_UNSUPPORTED -> "máy không hỗ trợ"; WifiP2pManager.BUSY -> "Wi-Fi đang bận"; else -> "lỗi $why" }) }
        })
    }
    private fun fail(why: String) {
        up = false
        error = "Chưa mở được đường nối thẳng cho box"
        waitTill = android.os.SystemClock.elapsedRealtime() + 15_000
        DashcamLog.add("không mở được đường nối thẳng: $why")
    }
    private fun close() {
        up = false
        val c = ch ?: return
        try { mgr?.removeGroup(c, null) } catch (_: Exception) {}
    }

    companion object {
        const val OWNER = "192.168.49.1"        // Android luôn cho máy lập nhóm địa chỉ này
        const val NEED = "Cho phép LANE tìm thiết bị ở gần để nối box"
        private const val TICK_MS = 5000L
        private fun random(n: Int): String { val r = SecureRandom(); val a = "abcdefghijkmnpqrstuvwxyz23456789"; return String(CharArray(n) { a[r.nextInt(a.length)] }) }
    }
}
