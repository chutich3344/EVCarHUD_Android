package com.kevin.evcarhud

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).filter { !granted(it) }
        if (need.isEmpty()) { onAnswer(); done(cam); return }
        answer = done
        ask(need.toTypedArray())
    }
    fun onAnswer() {
        if (r.gps.hasPermission()) r.gps.start()
        val a = answer; answer = null
        a?.invoke(cam)
    }

    // Camera Wi-Fi không cần quyền CAMERA; điện thoại và USB (Android 9+) thì cần
    override fun startCamera() {
        if (r.camKind == CamKind.WIFI || cam) { if (r.videoOn) r.backToCamera() else r.startCamera() }
        else askPermission { ok -> if (ok) r.startCamera() else r.status = "Chưa cấp quyền camera" }
    }
    override fun pickVideo() { r.pauseForPick(); pick() }

    override fun wifiNear() = DashcamWifi.nearby(ctx)
    override fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit) {
        val id = ++job
        prefs.edit().putString("camSsid", ssid).putString("camPass", pass).apply()
        DashcamWifi.connect(ctx, ssid, pass) { n -> main.post { if (id == job) done(n != null) } }
    }
    override fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit) {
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
        val txt = "LANE nhật ký cam (Android ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MODEL})\n" +
            "URL: ${r.streamUrl}\nTrạng thái: ${r.status}\nMạng lúc này: ${DashcamLog.networks(ctx)}\n" + DashcamLog.text()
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

// "20261224_181200" -> "Hôm nay 18:12"
internal fun whenText(name: String, now: Calendar = Calendar.getInstance()): String {
    val d = try { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(name) } catch (_: Exception) { null } ?: return name
    val c = Calendar.getInstance().apply { time = d }
    val hm = SimpleDateFormat("HH:mm", Locale.US).format(d)
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    val y = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    return when { same(c, now) -> "Hôm nay $hm"; same(c, y) -> "Hôm qua $hm"; else -> SimpleDateFormat("dd/MM", Locale.US).format(d) + " " + hm }
}
