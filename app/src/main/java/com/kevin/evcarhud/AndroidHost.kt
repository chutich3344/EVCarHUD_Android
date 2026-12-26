package com.kevin.evcarhud

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

// Phần Android của giao diện: quyền, Wi-Fi cam, chọn video, đọc ảnh cảnh báo
internal class AndroidHost(private val ctx: Context, private val r: Runner, private val ask: (Array<String>) -> Unit) : LaneHost {
    private val prefs = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var answer: ((Boolean) -> Unit)? = null
    @Volatile private var job = 0            // tăng lên là bỏ lần nối / dò đang chạy

    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    private val cam get() = granted(Manifest.permission.CAMERA)

    init { DashcamLog.keepIn(ctx) }

    override val version: String = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { null } ?: ""
    // Máy cập nhật từ bản cũ đã cấp quyền camera rồi thì không bắt xem lại ba bước
    override var helloDone: Boolean
        get() = prefs.getBoolean("helloDone", false) || cam
        set(v) { prefs.edit().putBoolean("helloDone", v).apply() }
    override val camPass get() = prefs.getString("camPass", null) ?: DashcamWifi.DEFAULT_PASS
    override val lastCam get() = prefs.getString("camSsid", null)

    override fun askPermission(done: (Boolean) -> Unit) {
        asked = true
        val need = ArrayList<String>()
        need += Manifest.permission.CAMERA; need += Manifest.permission.ACCESS_FINE_LOCATION; need += Manifest.permission.ACCESS_COARSE_LOCATION
        if (lanAsk) need += LAN                                            // camera Wi-Fi, box
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.NEARBY_WIFI_DEVICES     // nối thẳng với box
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS         // thông báo "LANE đang chạy"
        need.removeAll { granted(it) }
        if (need.isEmpty()) { onAnswer(); done(cam); return }
        answer = done
        ask(need.toTypedArray())
    }
    fun onAnswer() {
        if (r.gps.hasPermission()) r.gps.start()
        refreshLan()
        val a = answer; answer = null
        a?.invoke(cam)
    }

    // Android 17 chặn mạng nội bộ (camera Wi-Fi, box) tới khi người dùng cho phép: nối ra thì hết giờ, box cũng không nối vào được
    override var lanBlocked by mutableStateOf(!lanOk())
        private set
    private var asked = false         // mỗi lần mở app hỏi gộp một lượt các quyền còn thiếu
    // Chỉ app nhắm Android 17 mới phải xin; nhắm thấp hơn thì Android tự cho
    private val lanAsk get() = Build.VERSION.SDK_INT >= 37 && ctx.applicationInfo.targetSdkVersion >= 37
    private fun lanOk() = !lanAsk || granted(LAN)
    fun refreshLan() {
        val was = lanBlocked
        lanBlocked = !lanOk()
        if (was && !lanBlocked) { r.box.stop(); r.box.start() }     // mở lại cổng chờ box sau khi được phép
    }
    private fun askLan(done: () -> Unit) { answer = { done() }; ask(arrayOf(LAN)) }
    // Bấm nút trên màn báo: đã từ chối hẳn thì Android không hỏi nữa, mở trang quyền của LANE
    override fun fixLan() = askLan {
        if (!lanBlocked) { if (!r.running) startCamera() }
        else if ((ctx as? Activity)?.shouldShowRequestPermissionRationale(LAN) == false)
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
    }

    // Camera Wi-Fi không cần quyền CAMERA; điện thoại và USB (Android 9+) thì cần
    override fun startCamera() {
        if (!asked || !cam && r.camKind != CamKind.WIFI) askPermission { openCamera() } else openCamera()
    }
    private fun openCamera() {
        if (r.camKind != CamKind.WIFI && !cam) r.status = "Chưa cấp quyền camera"
        else if (r.videoOn) r.backToCamera() else r.startCamera()
    }

    override fun wifiNear() = DashcamWifi.nearby(ctx)
    override fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit) {
        val id = ++job
        prefs.edit().putString("camSsid", ssid).putString("camPass", pass).apply()
        DashcamWifi.connect(ctx, ssid, pass) { n -> main.post { if (id == job) done(n != null) } }
    }
    override fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit) {
        if (lanBlocked) { askLan { if (lanBlocked) done(null) else wifiProbe(say, done) }; return }
        val id = ++job
        val was = r.running && r.camKind == CamKind.WIFI      // đang dùng camera điện thoại thì cứ để chạy, khỏi chờ tắt
        if (was) r.stop()                    // cam thường chỉ cho 1 máy xem: dừng luồng đang chạy để dò
        Thread {
            if (was) SystemClock.sleep(1500)
            val url = DashcamProbe.find(ctx, DashcamWifi.network, { id == job }) { m -> DashcamLog.add(m); main.post { if (id == job) say(m) } }
            main.post {
                if (id == job) done(url)
                if (url == null && was && !r.running) r.startCamera()     // không tìm thấy hoặc đã huỷ: mở lại nguồn cũ
            }
        }.start()
    }
    override fun wifiCancel() { job++ }
    // Đã từng nối cam, hoặc điện thoại đang ở cùng mạng với cam
    override fun camReady() = lastCam != null || Cam70.hostOf(r.streamUrl)?.let { h -> DashcamWifi.wifiIps(ctx).any { DashcamWifi.sameNet(it, h) } } == true

    // Đọc lại mỗi vài giây là đủ, hỏi Android ở mỗi lần vẽ thì nặng
    override var camHogsWifi by mutableStateOf(false)
        private set
    private val look = object : Runnable { override fun run() { camHogsWifi = r.camKind == CamKind.WIFI && DashcamWifi.hogs(ctx); main.postDelayed(this, 3000) } }
    fun watchWifi(on: Boolean) { main.removeCallbacks(look); if (on) main.post(look) }
    override fun openWifi() = ctx.startActivity(if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS))
    override fun allowNear() {
        if (Build.VERSION.SDK_INT < 33) { askPermission {}; return }
        answer = { if (!r.direct.allowed() && (ctx as? Activity)?.shouldShowRequestPermissionRationale(Manifest.permission.NEARBY_WIFI_DEVICES) == false)
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))) }
        ask(arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES))
    }

    private var packing = false
    override fun sendLog() {
        if (packing) return
        packing = true
        val head = logHead()
        Thread {
            val f = try { LogShare.zip(ctx, head) } catch (e: Throwable) { Log.w("LogShare", "gom nhật ký lỗi", e); null }
            main.post {
                packing = false
                if (f == null || !LogShare.send(ctx, f)) Toast.makeText(ctx, "Chưa gửi được nhật ký", Toast.LENGTH_LONG).show()
            }
        }.start()
    }
    private fun logHead() = buildString {
        appendLine("LANE $version, Android ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Nguồn hình: ${r.camKind.label}, ${r.streamUrl.replace(Regex("//[^/@]*@"), "//")}")
        appendLine("Trạng thái: ${r.status}")
        appendLine("Nhiệt độ: ${r.thermalLine.ifEmpty { "chưa đo" }}")
        appendLine(r.gps.statusText())
        appendLine("comma.ai: ${r.commaError.ifEmpty { r.commaOnWhat.ifEmpty { "chưa chạy" } }}. YOLOX: ${r.yoloError.ifEmpty { "chạy" }}")
        appendLine("Căn camera: chân trời ${r.horizon}, che capo ${r.hoodCut}, góc nhìn ${r.hfov}, cao ${r.camH} m")
        appendLine("Mạng nội bộ: ${if (lanBlocked) "CHƯA ĐƯỢC PHÉP" else "được phép"}")
        appendLine("Box: ${if (!r.box.on) "tắt" else r.box.error.ifEmpty { if (r.box.connected) "đã nối" else "đang chờ" }}")
        appendLine("Nối thẳng với box: ${if (r.direct.up) "đang mở" else r.direct.error.ifEmpty { "đóng" }}, box ${if (r.direct.saved) "đã nhớ" else "chưa nhớ"}, quyền ${if (r.direct.allowed()) "có" else "THIẾU"}")
        appendLine("Hai Wi-Fi cùng lúc: ${DashcamWifi.claims(ctx)}. Wi-Fi chính đang ở cam: ${if (camHogsWifi) "có" else "không"}")
        appendLine("Mạng lúc này: ${DashcamLog.networks(ctx)}")
        if (r.lastExit.isNotEmpty()) appendLine("Lần thoát trước: ${r.lastExit}")
    }
    override fun measured() = HudRenderer.calibGround
}

private const val LAN = "android.permission.ACCESS_LOCAL_NETWORK"
