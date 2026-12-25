package com.kevin.evcarhud

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

// Phần Android của giao diện: quyền, Wi-Fi cam, chọn video, đọc ảnh cảnh báo
internal class AndroidHost(private val ctx: Context, private val r: Runner, private val ask: (Array<String>) -> Unit, private val pick: () -> Unit) : LaneHost {
    private val prefs = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var answer: ((Boolean) -> Unit)? = null
    @Volatile private var job = 0            // tăng lên là bỏ lần nối / dò đang chạy

    private fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    private val cam get() = granted(Manifest.permission.CAMERA)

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
    override fun pickVideo() { r.pauseForPick(); pick() }

    override fun wifiNear() = DashcamWifi.nearby(ctx)
    override fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit) {
        val id = ++job
        prefs.edit().putString("camSsid", ssid).putString("camPass", pass).apply()
        DashcamWifi.connect(ctx, ssid, pass) { n -> main.post { if (id == job) done(n != null) } }
    }
    override fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit) {
        if (lanBlocked) { askLan { if (lanBlocked) done(null) else wifiProbe(say, done) }; return }
        val id = ++job
        val was = r.running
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
    override fun copyCamLog() {
        val txt = "LANE $version nhật ký cam (Android ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MODEL})\n" +
            "URL: ${r.streamUrl}\nTrạng thái: ${r.status}\nQuyền mạng nội bộ: ${if (lanBlocked) "CHƯA CÓ" else "có"} (app nhắm Android ${ctx.applicationInfo.targetSdkVersion})\nBox: ${if (!r.box.on) "tắt" else r.box.error.ifEmpty { if (r.box.connected) "đã nối" else "đang chờ" }}\nMạng lúc này: ${DashcamLog.networks(ctx)}\n" + DashcamLog.text()
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LANE log", txt))
    }
    override fun shareThermal() = r.thermalLog.share(ctx)
    override fun measured() = HudRenderer.calibGround

    @Volatile private var saved: Map<String, AlertClips.Event> = emptyMap()
    override fun events(): List<EventView> {
        val l = r.clips.list()
        saved = l.associateBy { it.dir.name }
        return l.map { e ->
            EventView(e.dir.name, eventName(e.info), whenText(e.dir.name), e.info, Regex("(\\d+) m( |$)").find(e.info)?.let { "Cách ${it.groupValues[1]} m" } ?: "",
                when (e.verdict) { "dung" -> true; "nham" -> false; else -> null })
        }
    }
    override fun thumb(e: EventView): ImageBitmap? = saved[e.id]?.let { r.clips.thumb(it) }?.asImageBitmap()
    override fun shots(e: EventView): List<ImageBitmap> = saved[e.id]?.let { r.clips.shots(it) }?.map { it.asImageBitmap() } ?: emptyList()
    override fun mark(e: EventView, ok: Boolean?) { saved[e.id]?.let { if (ok == null) r.clips.unmark(it) else r.clips.mark(it, ok) } }
}

private const val LAN = "android.permission.ACCESS_LOCAL_NETWORK"

// "20261224_181200" -> "Hôm nay 18:12"
internal fun whenText(name: String, now: Calendar = Calendar.getInstance()): String {
    val d = try { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(name) } catch (_: Exception) { null } ?: return name
    val c = Calendar.getInstance().apply { time = d }
    val hm = SimpleDateFormat("HH:mm", Locale.US).format(d)
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    val y = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    return when { same(c, now) -> "Hôm nay $hm"; same(c, y) -> "Hôm qua $hm"; else -> SimpleDateFormat("dd/MM", Locale.US).format(d) + " " + hm }
}
