package com.kevin.evcarhud

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import java.util.Locale
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tan

private const val TAG = "ModelInfo"
private const val RETRY_MS = 750L
private const val CAL_NONE = 0      // chân trời chưa đo
private const val CAL_DRIVE = 1     // đo bằng hướng chuyển động khi xe chạy
private const val CAL_HAND = 2      // người lái kéo tay
private const val WIFI_WAIT_MS = 8_000L  // vừa vào Wi‑Fi cam là mở hình ngay, khỏi đợi lượt thử lại
internal const val DW = 1024             // độ rộng ảnh hiển thị (≈ độ rộng thật trên màn hình điện thoại)
private const val REFLECT_CONV_MS = 250L  // chế độ phản chiếu: đổi ảnh camera sang RGB 4 lần/giây
private const val BOX_CONV_MS = 90L       // ô LANE trên box đang xem: ~10 lần/giây
private const val RING = 6              // bitmap xoay vòng: 2 (hàng đợi) + 1 (đang vẽ) + 1 (đang hiện) + 1 (đang dựng) + dư 1
private const val CAL_WIN_MS = 15_000L  // tự hiệu chỉnh: gom hướng chuyển động 15 giây rồi chỉnh một lần
private const val CAL_MIN_N = 30        // tối thiểu số mẫu hợp lệ trong một lượt
private const val CAL_DAMP = 0.8f       // chỉnh 80% độ lệch đo được mỗi lượt (tránh vọt lố)
private const val AUTO_SIGN = 1f        // đổi thành -1f nếu chân trời chạy dạt về một phía
private const val WARMUP = 40           // số lần suy luận đầu không tự chỉnh
private const val AUTO_MIN_SPEED = 5.5f // m/s (~20 km/h): chỉ tự chỉnh khi đủ nhanh (chạy trong phố cũng chỉnh được)
private const val STEP_US = 50_000L     // model được huấn luyện với bước đúng 50 ms (20 Hz)
private const val DIM_STILL_MS = 20_000L  // đứng yên bao lâu thì giảm sáng màn hình
internal const val DIM_BRIGHTNESS = 0.08f  // độ sáng khi giảm (0..1)
private const val SPEED_EMA = 0.9f      // làm mượt tốc độ hiển thị
private const val THERMAL_POLL_MS = 2000L
private const val COOLER_DEW_C = 25f       // sò lạnh: pin dưới mức này dễ đọng hơi nước
private const val STATUS_MS = 500L      // chu kỳ cập nhật dòng trạng thái (đỡ recomposition + log)
private const val RESYNC_NS = 250_000_000L  // trễ quá 250 ms thì đồng bộ lại đồng hồ phát, không "tua nhanh"
private const val STALL_MS = 5000L      // camera không ra khung nào quá 5 s -> coi là treo, tự mở lại
private const val AI_LAG_S = 0.1f
private const val WIFI_CAM_LAG_S = 0.15f   // cam tự mã hoá hình trước khi phát, LANE không đo được phần này
private const val YOLO_ROI_W = 0.8f   // YOLO nhìn dải giữa khung (đường phía trước) rộng 80% chiều ngang; 1f = toàn khung
private const val HOOD_DEFAULT = 0.10f  // mặc định che 10% đáy khung (capo khi đặt máy trên taplo); chọn 5 / 10 / 15% trong Cài đặt
private const val SIGN_KEEP_MS = 180_000L
private const val STREAM_DEFAULT = "rtsp://192.168.0.1:554/livestream/12"  // 70mai (M300/M310…); chip Novatek: rtsp://192.168.1.254/xxx.mov

// Nguồn camera trực tiếp
enum class CamKind(val label: String) {
    PHONE("Điện thoại"),
    USB("USB (OTG)"),
    WIFI("Hành trình Wi‑Fi")
}

// Khung dùng để HIỂN THỊ: có mặt ở mọi khung giải mã (30 fps nếu video 30 fps)
internal class FrameJob(
    val bmp: Bitmap,
    val ptsUs: Long,
    val fSrc: Float,
    val cx: Float,
    val cy: Float,
    val w: Int,
    val h: Int,
    val prepMs: Long,
    val rxMs: Long = 0L,       // camera Wi‑Fi: lúc nhận khung và phần trễ dồn trên mạng (YuvFrame)
    val lagMs: Long = 0L,
    val gpu: Boolean = false   // hình camera đang đi thẳng vào TextureView (GPU), bmp không đổi mỗi khung
)

// Khung dùng để SUY LUẬN: chỉ những khung nằm trên lưới 20 Hz
private val NO_INPUT = ByteArray(0)

internal class InferJob(
    val input: ByteArray,
    val dtUs: Long,
    val ptsUs: Long,
    val fSrc: Float,
    val w: Int,
    val h: Int,
    val yolo: YoloInput?
)

// Kết quả suy luận mới nhất; luồng hiển thị dùng lại cho các khung ở giữa
internal class Latest(
    val out: FloatArray,
    val dets: List<Detection>,
    val speedKmh: Float,
    val npuMs: Long,
    val yoloMs: Long,   // -1 nếu lần này không chạy YOLO
    val n: Int,
    val noAi: Boolean = false   // khung này không có model nào chạy (cả hai tắt hoặc hỏng)
)

class Runner(private val ctx: Context) {
    var status by mutableStateOf("Chọn một video để bắt đầu")
    var frame by mutableStateOf<Bitmap?>(null)
    var running by mutableStateOf(false)
    var hfov by mutableStateOf(63f)       // FOV ngang của camera hành trình (độ)
    private val prefs = ctx.getSharedPreferences("evcarhud", Context.MODE_PRIVATE).also(::tidyPrefs)
    // Chân trời (tỉ lệ từ trên xuống): nhớ giá trị đã tự hiệu chỉnh lần trước để lần sau khởi động đúng ngay
    var horizon by mutableStateOf(prefs.getFloat("horizon", 0.60f))
    var autoCal by mutableStateOf(prefs.getBoolean("autoCal", true))   // tự hiệu chỉnh chân trời và độ lệch ngang, bật mặc định
    var cxShift by mutableStateOf(0f)     // độ lệch ngang của điểm chính (tỉ lệ chiều rộng)
    var yoloOn by mutableStateOf(true)    // nhận diện loại vật thể bằng YOLO
    private var detector: YoloDetector? = null
    var thermalAuto by mutableStateOf(true)  // tự giảm tải khi máy nóng
    // Có gắn sò lạnh (quạt Peltier) sau lưng máy: nhắc khi pin lạnh dễ đọng sương, hoặc vẫn nóng (sò mất nguồn)
    var cooler by mutableStateOf(prefs.getBoolean("cooler", false))
    // Tiết kiệm nhiệt (mặc định bật): chạy mát khi không có sò lạnh. NPU 10 lần/s (15 khi ≥60 km/h, 20 khi có nguy cơ),
    // YOLO 5 lần/s, điện thoại không hiện (đang cắm Android Auto / tắt màn hình) thì chỉ dựng ảnh 5 hình/s
    var ecoMode by mutableStateOf(prefs.getBoolean("ecoMode", true))
    // Tắt comma.ai: chỉ chạy YOLO (mát hơn nhiều), mất dải đường xanh / vạch làn / xe dẫn đầu của model
    var commaOn by mutableStateOf(prefs.getBoolean("commaOn", true))
    // comma.ai bản nhẹ (61MB) thay bản lớn (756MB): mát hơn nhiều, tải lần đầu nhanh hơn
    var commaSmall by mutableStateOf(prefs.getBoolean("commaSmall", true))
    // Nơi comma.ai đang chạy ("NPU" / "CPU"), rỗng = không chạy; commaError: vì sao không chạy dù đang bật
    var commaOnWhat by mutableStateOf("")
    var commaError by mutableStateOf("")
    var yoloError by mutableStateOf("")
    private var commaFailed = false      // đã nạp hỏng: không thử lại mỗi lần camera tự mở lại, chờ người dùng tắt / bật
    @Volatile private var commaDead = false   // hỏng giữa chừng: đóng ở lần chạy sau, khi luồng NPU đã dừng hẳn
    // Bật lại thì thử nạp lại từ đầu; đang chạy camera mà chưa có model thì mở lại camera để nạp
    fun setComma(on: Boolean) {
        commaOn = on
        commaFailed = false
        commaError = ""
        savePrefs()
        if (on && commaOnWhat.isEmpty()) restartCamera()
    }
    // Đổi bản nhẹ / bản lớn: mở lại camera để nạp bản mới
    fun useSmallComma(small: Boolean) {
        if (small == commaSmall) return
        commaSmall = small
        commaFailed = false
        commaError = ""
        savePrefs()
        if (commaOn) restartCamera()
    }
    // Nhiệt độ pin mục tiêu (°C): bắt đầu giãn nhịp sớm khi pin tiến gần mức này, không chờ Android báo nóng
    var coolTarget by mutableStateOf(prefs.getFloat("coolTarget", 40f).coerceIn(35f, 45f))
    var thermalLine by mutableStateOf("")
    // Dòng hiệu năng trên HUD (luồng nhiệt ghi, luồng vẽ đọc)
    @Volatile private var perfText = ""
    @Volatile private var perfCpu = Float.NaN
    // nhiệt hiện tại cho màn hình xe (ô khoảng cách trên Android Auto)
    @Volatile var cpuNowC = Float.NaN
    @Volatile var battNowC = Float.NaN
    @Volatile var heatLevel = 0           // mức giảm tải nhiệt hiện tại (trang Bản đồ tự về 2D khi >= 2)
    var warnOn by mutableStateOf(true)        // cảnh báo va chạm (tiếng tít + viền đỏ)
    var alertFlash by mutableStateOf(false)   // pha "sáng" của viền đỏ chớp
    var cautionOn by mutableStateOf(false)    // viền vàng "chú ý" (không tiếng)
    var mute by mutableStateOf(prefs.getBoolean("mute", false))   // Âm báo "Tắt": không kêu, dải cảnh báo vẫn hiện
    var beepVolume by mutableStateOf(prefs.getFloat("beepVolume", 100f).coerceIn(10f, 100f))    // âm lượng tiếng tít (0-100, tương đối so với âm lượng phương tiện của máy)
    // Phần đáy khung bị capo che (0..0,45): YOLO không nhìn, không cảnh báo, không vẽ đường ở đó
    var hoodCut by mutableStateOf(prefs.getFloat("hoodCut", HOOD_DEFAULT))
    // Tự tìm mép capo / taplo / hốc HUD khi xe chạy (mặc định bật); chọn mức tay thì tắt
    var hoodAuto by mutableStateOf(prefs.getBoolean("hoodAuto", true))
    private val hoodFinder = HoodFinder()
    private var hoodSeen = false
    // Mỗi camera gắn một chỗ, ngước một kiểu: chân trời, mép capo, chiều cao nhớ riêng từng camera.
    // Trước đây dùng chung nên số căn của camera điện thoại làm dải đường của cam hành trình chĩa lên trời.
    private var calBy = CAL_NONE
    private val carHorizon = CarHorizon()
    @Volatile private var fish = false
    private fun calKey(k: String) = if (camKind == CamKind.PHONE) k else k + "_" + camKind.name
    private fun loadCal() {
        hoodCut = prefs.getFloat(calKey("hoodCut"), HOOD_DEFAULT)
        camH = prefs.getFloat(calKey("camH"), 1.22f)
        calBy = prefs.getInt(calKey("calBy"), CAL_NONE)
        val is70 = camKind == CamKind.WIFI && Cam70.isPath(try { java.net.URI(streamUrl.trim()).path } catch (_: Exception) { null })
        // Bản 2.0.36 và 2.0.38 khởi đầu ở giữa khung nên số chưa kéo tay ở hai bản đó không tin được: bỏ một lần
        if (is70 && calBy == CAL_DRIVE && !prefs.getBoolean("cal70", false)) calBy = CAL_NONE
        if (is70) prefs.edit().putBoolean("cal70", true).apply()
        horizon = if (is70 && calBy == CAL_NONE) Cam70.HORIZON else prefs.getFloat(calKey("horizon"), if (camKind == CamKind.WIFI) 0.5f else 0.60f)
        HudRenderer.camH = camH
        hoodSeen = false; cxShift = 0f
        carHorizon.reset()
    }
    fun horizonByHand() { calBy = CAL_HAND; savePrefs() }
    // Chưa đo được bằng hướng chuyển động thì tạm lấy theo các ô tô trong hình. Đã đo rồi mà lệch hẳn (cam bị đẩy lệch) thì đo lại từ đầu.
    private fun horizonFromCars(dets: List<Detection>, w: Int, h: Int) {
        if (calBy == CAL_HAND || fitOn || !autoCal) return
        val g = carHorizon.feed(dets, w, h, h * (1f - hoodCut), camH) ?: return
        val v = (g.row / h).coerceIn(0.3f, 0.8f)
        val off = abs(v - horizon)
        if (if (calBy == CAL_NONE) off < 0.03f else off < 0.12f || g.cars < 3) return
        DashcamLog.add("chân trời theo ${g.cars} ô tô: ${(horizon * 100).roundToInt()}% -> ${(v * 100).roundToInt()}%")
        horizon = v
        calBy = CAL_NONE
        savePrefs()
    }
    var camKind by mutableStateOf(CamKind.values().getOrNull(prefs.getInt("camKind", 0)) ?: CamKind.PHONE)
    var streamUrl by mutableStateOf(prefs.getString("streamUrl", STREAM_DEFAULT) ?: STREAM_DEFAULT)
    // Chế độ đường: Trong phố / Cao tốc / Mưa (HudRenderer.MODE_*); hiện ở dòng 3 bên trái HUD
    var roadMode by mutableStateOf(prefs.getInt("roadMode", if (prefs.getBoolean("highway", false)) 1 else 0).coerceIn(0, 2))
    // Biển tốc độ camera đọc được (cần model YOLO riêng): giữ 3 phút rồi bỏ, vì LANE không biết xe đã rẽ sang đường khác hay chưa
    fun signLimit(): Int =
        if (HudRenderer.signLimit > 0 && SystemClock.elapsedRealtime() - HudRenderer.signAtMs < SIGN_KEEP_MS) HudRenderer.signLimit else 0

    // Âm báo: 0 = tiếng tít, 1 = giọng đọc tiếng Việt (máy chưa có giọng Việt thì tự dùng tiếng tít)
    var alertSound by mutableStateOf(prefs.getInt("alertSound", 0).coerceIn(0, 1))
    val voice = AlertVoice(ctx)
    private fun useVoice() = alertSound == 1 && voice.ready && !mute
    fun testSound() {
        if (alertSound == 1 && voice.ready) { voice.volume = beepVolume / 100f; voice.say("Giữ khoảng cách", urgent = true, minGapMs = 0L) }
        else testBeep()
    }
    private fun remind(t: String, urgent: Boolean = false) { if (mute) return; if (useVoice()) voice.say(t, urgent, 0L) else beeper?.chime() }
    // Ảnh quanh mỗi lần cảnh báo, gửi kèm nhật ký
    val clips = AlertClips(ctx)
    // Chiều cao camera (m) cho đo khoảng cách theo hộp
    var camH by mutableStateOf(prefs.getFloat("camH", 1.22f))
    // Chế độ phản chiếu kính lái: nền đen, lật gương
    var reflect by mutableStateOf(prefs.getBoolean("reflect", false))
    // Hình camera điện thoại đi thẳng vào GPU (TextureView), HUD ghi thành Picture rồi vẽ bằng GPU trên lớp phủ:
    // CPU không phải đổi YUV -> RGB và vẽ HUD lên bitmap mỗi khung nữa (nguồn nóng chính theo nhật ký nhiệt)
    var gpuPreview by mutableStateOf(prefs.getBoolean("gpuPreview", true))
    @Volatile var previewTexture: SurfaceTexture? = null
    // Xe đứng yên quá 20 s: giảm độ sáng màn hình cho mát máy (màn hình là nguồn nóng lớn); xe chạy hoặc có cảnh báo là sáng lại
    var dimStill by mutableStateOf(prefs.getBoolean("dimStill", true))
    var dimNow by mutableStateOf(false)
    var previewing by mutableStateOf(false)
    var frameAspect by mutableStateOf(16f / 9f)
    // Màn lái (Drive.kt) đọc các giá trị này
    var view by mutableStateOf(DriveView())
        private set
    var onAir by mutableStateOf(false)        // đang có hình
        private set
    var lost by mutableStateOf(false)         // đang chạy mà hình đứng quá 1,5 s
        private set
    var hadLive by mutableStateOf(false)      // đã từng có hình trong lần chạy này: mất hình thì nói "mất", không nói "đang mở"
        private set
    var wanted by mutableStateOf(false)       // người dùng đang muốn camera chạy (kể cả lúc chờ mở lại)
        private set
    var videoOn by mutableStateOf(false)
        private set
    @Volatile var hudSink: ((Picture?) -> Unit)? = null
    @Volatile private var curSrc: FrameSource? = null
    // TextureView sẵn sàng / bị huỷ: camera đang chạy mà chưa (hoặc không còn) đẩy hình vào đó thì mở lại
    fun onPreviewTexture(st: SurfaceTexture?) {
        previewTexture = st
        val src = curSrc
        if (src is CameraSource && camKind == CamKind.PHONE && running && useCamera &&
            (if (st != null) gpuPreview && !src.previewing else src.previewing)) restartCamera()
        else if (src is UsbCamSource && camKind == CamKind.USB && running && useCamera &&
            (if (st != null) gpuPreview && !src.previewing else src.previewing)) restartCamera()
    }
    fun restartCamera() { if (running && useCamera) { running = false; startCamera() } }
    // Đứng yên lâu: giảm nhịp NPU / YOLO cho mát máy (xe chạy lại là trở về ngay)
    @Volatile private var idle = false

    // ---- "Tự căn" trên màn căn vạch: đo chân trời và mép capo ngay từ đầu, báo tiến độ từng bước ----
    var fit by mutableStateOf<FitView?>(null)
        private set
    @Volatile private var fitOn = false
    @Volatile private var fitHor = false          // đã đo xong: giữ yên để người lái xem
    @Volatile private var fitHood = false
    @Volatile private var fitCalReset = false
    private val fitReset = AtomicBoolean(false)
    private class FitOld(val horizon: Float, val hoodCut: Float, val shift: Float, val hoodAuto: Boolean, val autoCal: Boolean)
    private var fitOld: FitOld? = null
    @Synchronized private fun showFit(f: (FitView) -> FitView) {
        val o = fit ?: return
        if (!fitOn) return
        val v = f(o).let { it.copy(hor = if (it.hor >= 1f) 1f else (it.hor * 50).toInt() / 50f, hood = if (it.hood >= 1f) 1f else (it.hood * 50).toInt() / 50f) }
        if (v != o) fit = v
    }
    @Synchronized fun startFit() {
        fitOld = FitOld(horizon, hoodCut, cxShift, hoodAuto, autoCal)
        fitHor = false; fitHood = false; fitCalReset = true; fitReset.set(true)
        fit = FitView(kmh = driveKmh.roundToInt(), comma = commaOn && commaError.isEmpty())
        fitOn = true
    }
    // undo: trả lại số cũ (bấm Dừng, rời màn giữa chừng). Đo xong thì giữ số mới và bật luôn hai chế độ tự chỉnh.
    @Synchronized fun stopFit(undo: Boolean) {
        val o = fitOld
        val done = fit?.done == true
        val fitDoneHor = fitHor
        fitOn = false; fitHor = false; fitHood = false; fit = null; fitOld = null
        if (o == null) return
        if (undo) { horizon = o.horizon; hoodCut = o.hoodCut; cxShift = o.shift; hoodAuto = o.hoodAuto; autoCal = o.autoCal }
        else if (done) { hoodAuto = true; autoCal = true; if (fitDoneHor) calBy = CAL_DRIVE }
        savePrefs()
    }

    // Hiệu chỉnh chiều cao camera bằng khoảng cách thật tới xe phía trước (đang đứng sau xe đó)
    fun calibrate(realM: Float): String {
        val g = HudRenderer.calibGround
        if (g.isNaN() || g <= 0f) return "Chưa thấy xe phía trước để đo. Dừng sau một xe rồi thử lại."
        val nh = (camH * realM / g).coerceIn(0.6f, 2.2f)
        camH = nh
        HudRenderer.camH = nh
        savePrefs()
        return "Đã chỉnh: app đo %.1f m, thật %.1f m → chiều cao camera %.2f m".format(g, realM, nh)
    }

    // Nhật ký cảnh báo (CSV), bật mặc định
    var logOn by mutableStateOf(prefs.getBoolean("alertLog", true))
    private val alertLog = AlertLog(ctx)
    val thermalLog = ThermalLog(ctx)
    fun savePrefs() {
        prefs.edit().putFloat(calKey("hoodCut"), hoodCut).putInt(calKey("calBy"), calBy).putBoolean("hoodAuto", hoodAuto).putInt("camKind", camKind.ordinal).putString("streamUrl", streamUrl)
            .putBoolean("alertLog", logOn)
            .putInt("roadMode", roadMode).putBoolean("autoCal", autoCal).putFloat(calKey("horizon"), horizon)
            .putInt("alertSound", alertSound)
            .putFloat(calKey("camH"), camH).putBoolean("reflect", reflect)
            .putFloat("coolTarget", coolTarget).putBoolean("gpuPreview", gpuPreview).putBoolean("cooler", cooler).putBoolean("ecoMode", ecoMode).putBoolean("commaOn", commaOn).putBoolean("commaSmall", commaSmall)
            .putBoolean("dimStill", dimStill).putBoolean("mute", mute).putFloat("beepVolume", beepVolume).apply()
        HudRenderer.camH = camH
        HudRenderer.reflect = reflect
    }

    private val boxNet = BoxNet(ctx)
    val box = BoxLink(prefs, paths = boxNet::paths, hear = boxNet::hear)                  // gửi hình và cảnh báo sang ô LANE trên EVLauncher
    // Mở đường nối thẳng khi đang xem cam Wi-Fi mà box chưa nối bằng Wi-Fi chung
    val direct = BoxDirect(ctx, prefs) { box.on && wanted && camKind == CamKind.WIFI && !videoOn && hadLive && (!box.connected || box.peer.startsWith("192.168.49.")) }
    // Sắp rời Wi-Fi chung để vào cam mà box chưa nhớ đường nối thẳng: nán lại cho hai máy ghép xong. Mỗi phút chỉ chờ một lần.
    private var metAt = -60_000L
    private fun meetBox() {
        val t0 = SystemClock.elapsedRealtime()
        if (!box.on || direct.saved || t0 - metAt < 60_000L) return
        metAt = t0
        DashcamLog.add("chờ ghép với box trước khi vào Wi-Fi cam")
        while (box.on && !direct.saved && camKind == CamKind.WIFI && SystemClock.elapsedRealtime() - t0 < if (box.connected) 15_000L else 8_000L) SystemClock.sleep(200)
    }
    val gps = LocationFallback(ctx)           // tốc độ GPS: chỉ dùng để tính cảnh báo, không hiện lên màn hình

    init {
        loadCal()
        box.idleNote = { if (coolPause) "Điện thoại quá nóng, LANE tạm dừng" else if (running) status else "Camera trên LANE đang tắt" }
        box.offer = direct::offer; box.onSaved = direct::boxSaved; box.onNewCode = direct::forget
        DashcamWifi.before = ::meetBox
        box.start()
        HudRenderer.reflect = reflect
        // Kiểu chữ HUD tuỳ chọn: đặt file assets/fonts/hud.ttf (ví dụ Exo 2 ExtraLight) để thay Roboto Thin
        try { HudRenderer.setFont(android.graphics.Typeface.createFromAsset(ctx.assets, "fonts/hud.ttf")) } catch (_: Throwable) {}
        // Chữ đậm cho số khoảng cách ở giữa: assets/fonts/hud_bold.ttf (ví dụ Exo 2 Bold), không có thì Roboto Bold
        try { HudRenderer.setBoldFont(android.graphics.Typeface.createFromAsset(ctx.assets, "fonts/hud_bold.ttf")) } catch (_: Throwable) {}
    }
    fun applyBeepVolume() { beeper?.setVolume(beepVolume.toInt()) }

    fun testBeep() {
        Thread {
            val live = beeper
            val b = live ?: BeepPlayer(beepVolume.toInt())
            b.test()
            if (live == null) { try { Thread.sleep(500) } catch (_: Throwable) {}; b.release() }
        }.start()
    }

    // Chạy lâu (1–3 tiếng): không chạy tối đa liên tục. NPU 15 lần/giây khi chạy thường, 20 khi nhanh / có nguy cơ,
    // 10 khi ấm, 5 khi đứng yên hoặc rất nóng. YOLO tính theo lần/giây (vật cản không cần nhìn 20 lần/giây).
    @Volatile private var yoloHz = 7f
    @Volatile private var level = 0          // mức giảm tải đang áp dụng
    @Volatile private var driveKmh = 0f      // tốc độ dùng chọn nhịp NPU (luồng hiển thị ghi)
    @Volatile private var boostUntil = 0L    // đang có nguy cơ va chạm: giữ đủ 20 lần/giây tới lúc này
    private fun npuRate(): Int {
        if (!thermalAuto) return 20
        if (SystemClock.elapsedRealtime() < boostUntil && level < 4) return 20
        if (idle) return 5
        return when {
            level >= 4 -> 5
            level >= 2 -> 10
            ecoMode && driveKmh >= 60f -> 15
            ecoMode -> 10
            driveKmh >= 60f && level == 0 -> 20
            else -> 15
        }
    }
    @Volatile private var displayEvery = 1
    // Tạm nghỉ làm mát (xem infer): không suy luận, không dựng khung, màn hình hiện thông báo
    var coolPause by mutableStateOf(false)
    var coolNote by mutableStateOf("")
    // Lý do app bị đóng lần trước (Android 11+): phân biệt hệ thống đóng vì nóng / thiếu RAM với lỗi app
    val lastExit: String by lazy {
        try {
            if (android.os.Build.VERSION.SDK_INT < 30) return@lazy ""
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val e = am.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return@lazy ""
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH, android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "app bị lỗi (crash)"
                android.app.ApplicationExitInfo.REASON_ANR -> "app treo (ANR)"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "hệ thống thiếu RAM"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "dùng quá nhiều tài nguyên"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED, android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "người dùng tắt"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "app tự thoát"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "hệ thống dừng tiến trình (thường do nóng / tiết kiệm pin)"
                else -> "hệ thống đóng (mã ${e.reason})"
            }
            val at = java.text.SimpleDateFormat("HH:mm dd/MM", java.util.Locale.US).format(java.util.Date(e.timestamp))
            "$at: $why" + (e.description?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        } catch (_: Throwable) { "" }
    }
    private fun pauseC(): Float = maxOf(coolTarget + 5f, 44f).coerceAtMost(47f)   // dựng ảnh hiển thị mỗi N khung camera; 2 khi quá nóng (màn hình ~10 hình/s)
    @Volatile private var latest: Latest? = null
    private val tracker = DetTracker()
    private var beeper: BeepPlayer? = null
    private val thermal by lazy { ThermalMonitor(ctx) }
    private var yoloTried = false
    private var videoUri: Uri? = null
    @Volatile private var useCamera = false   // true = nguồn là camera trực tiếp
    private var engine: DrivingEngine? = null
    @Volatile private var lastOutput: FloatArray? = null
    @Volatile private var lastIdx = 0

    // Chạy video test: dừng camera (nếu đang chạy) rồi phát video; lần chạy cũ tự kết thúc trước khi lần mới dùng NPU
    fun playVideo(uri: Uri) {
        videoUri = uri
        videoOn = true
        hadLive = false
        wantCamera = false
        running = false
        start()
    }

    fun backToCamera() { running = false; startCamera() }

    // Đổi nguồn camera; đang chạy camera thì mở lại bằng nguồn mới
    fun selectCamKind(k: CamKind) {
        if (k == camKind) return
        savePrefs()              // số căn của camera cũ
        camKind = k
        loadCal()
        savePrefs()
        switchedAt = SystemClock.elapsedRealtime()
        if (running && useCamera) { running = false; startCamera() }
    }
    @Volatile private var switchedAt = 0L          // lúc bấm đổi nguồn, để ghi vào nhật ký mất bao lâu mới có hình

    // Camera là chế độ mặc định: còn "muốn camera" thì tự mở lại khi lỗi / treo / quay lại từ nền
    @Volatile private var wantCamera = false
        set(v) { field = v; wanted = v }
    private var retryDelayMs = RETRY_MS
    private val mainH = Handler(Looper.getMainLooper())
    val cameraRequested get() = wantCamera

    fun stop() { wantCamera = false; running = false; onAir = false; hadLive = false; videoOn = false; HudFgService.stop(ctx) }

    fun resumeIfNeeded() { if (wantCamera && !running) launch() }

    // Mỗi lần chạy có số thứ tự riêng. Lần chạy cũ (camera) chưa kịp thoát khi lần mới (video) bắt đầu
    // trước đây vẫn thấy running = true nên chạy song song: hai luồng cùng đẩy khung, cùng dùng NPU -> khựng.
    @Volatile private var gen = 0
    private var worker: Thread? = null
    private inner class Run(val id: Int) {
        val alive get() = running && gen == id
        val current get() = gen == id
        fun end() { if (gen == id) running = false }
    }

    // Luồng A: giải mã MỌI khung -> dựng ảnh hiển thị; khung nào trúng lưới 50 ms thì thêm warp YUV + YOLO input
    private fun produce(
        run: Run,
        dec: FrameSource,
        eng: DrivingEngine?,
        det: YoloDetector?,
        frameQ: ArrayBlockingQueue<FrameJob>,
        inferQ: ArrayBlockingQueue<InferJob>,
        done: AtomicBoolean,
        err: AtomicReference<Throwable?>
    ) {
        try {
            val yuv = YuvFrame()
            val warper = YuvWarper()
            val conv = DisplayConverter()
            val liveSrc = dec !is VideoDecoder
            var rgb = IntArray(0)
            val ring = arrayOfNulls<Bitmap>(RING)
            var ri = 0
            var k = 0L
            var lastPts = -1L
            var acc = 20              // bộ đếm chia nhịp: mỗi ô lưới 50 ms cộng nhịp NPU, đủ 20 thì chạy
            var lastYolo = -1_000_000L
            var dcnt = 0L
            var lastConv = -1_000_000L
            var lastBmp: Bitmap? = null
            while (run.alive) {
                val t0 = SystemClock.elapsedRealtime()
                if (!dec.nextFrame(Long.MIN_VALUE, yuv)) break
                if (coolPause) continue      // tạm nghỉ làm mát: chỉ lấy khung cho camera khỏi treo, không xử lý

                val w = yuv.w
                val h = yuv.h
                val fSrc = (w / 2f) / tan(Math.toRadians(hfov / 2.0)).toFloat()
                val cx = w * (0.5f + cxShift)
                val cy = horizon * h
                // Tự tìm mép capo: chỉ với camera thật, xe chạy từ 15 km/h (cảnh trước mặt phải chuyển động)
                if (hoodAuto && !fitOn && useCamera && (gps.speedKmh() ?: 0f) >= 15f || fitOn && !fitHood && driveKmh >= 15f) {
                    if (fitReset.getAndSet(false)) hoodFinder.reset()
                    val hf = hoodFinder.feed(yuv, t0)
                    if (!hf.isNaN()) {
                        hoodCut = if (hoodSeen && !fitOn) hoodCut * 0.3f + hf * 0.7f else hf
                        if (fitOn) { fitHood = true; showFit { it.copy(hood = 1f) } }
                        hoodSeen = true
                        savePrefs()
                    } else if (fitOn) { val p = hoodFinder.progress; showFit { it.copy(hood = p * 0.98f) } }
                }

                // Lưới suy luận 50 ms cố định theo video (cùng logic cũ); dung sai = nửa chu kỳ khung
                var ij: InferJob? = null
                val tol = dec.frameUs / 2 + 1000
                if (yuv.ptsUs >= k * STEP_US - tol) {
                    k = maxOf(k + 1, (yuv.ptsUs + STEP_US / 2) / STEP_US + 1)
                    acc += npuRate()
                    // Camera thật: AI chưa nhận khung trước thì khoan đưa thêm. Xếp hàng chờ chỉ làm hình khựng và kết quả cũ đi.
                    if (acc >= 20 && (!liveSrc || inferQ.isEmpty())) {
                        acc = minOf(acc - 20, 19)
                        val dtUs = if (lastPts < 0) STEP_US else yuv.ptsUs - lastPts
                        lastPts = yuv.ptsUs
                        // comma.ai tắt: không cần ảnh đầu vào (đỡ cả CPU nắn ảnh), luồng NPU chỉ chạy YOLO
                        val useComma = commaOn && eng != null && !commaDead
                        val input = if (useComma) ByteArray(Preprocess.INPUT_SIZE) else NO_INPUT
                        if (useComma) {
                            if (fish) {
                                val lens = Cam(fSrc, cx, cy, 1f, true, w, h)
                                warper.warpFish(yuv, lens, 910f, 47.6f, input, 0)
                                warper.warpFish(yuv, lens, 455f, 151.8f, input, Preprocess.STREAM)
                            } else {
                                warper.warp(yuv, fSrc, cx, cy, 910f, 47.6f, input, 0)
                                warper.warp(yuv, fSrc, cx, cy, 455f, 151.8f, input, Preprocess.STREAM)
                            }
                        }

                        // Đang có nguy cơ: YOLO nhìn 10 lần/giây trong vài giây để đo tốc độ áp sát nhanh và chắc hơn
                        val yh = if (idle) minOf(yoloHz, 2f) else if (SystemClock.elapsedRealtime() < boostUntil && level < 3) maxOf(yoloHz, 10f) else yoloHz
                        val nowY = SystemClock.elapsedRealtime()
                        val yi: YoloInput? = if (det != null && yoloOn && yh > 0f && nowY - lastYolo >= (1000f / yh).toLong() - 25L) {
                            lastYolo = nowY
                            val b = det.nextBuf()
                            // ROI: dải đường phía trước, cùng tỉ lệ với đầu vào model, bám MÉP CAPO
                            // (trước đây bám đáy khung nên capo lọt vào YOLO, bị nhận là xe sát đầu -> kêu liên tục)
                            val bottom = (h * (1f - hoodCut.coerceIn(0f, 0.6f))).toInt().coerceIn(h / 4, h)
                            if (det.readsSigns) {
                                // Model riêng có biển tốc độ: nhìn CẢ BỀ NGANG từ mép trên tới capo, vì biển ở Việt Nam
                                // thường nằm sát lề phải (ngoài dải giữa). Nên huấn luyện ở imgsz 960 cho biển xa đủ nét.
                                YoloInput(b, det.prepare(yuv, b, 0, 0, w, bottom))
                            } else {
                                var rw = (w * YOLO_ROI_W).toInt()
                                var rh = rw * det.inH / det.inW
                                if (rh > bottom) { rh = bottom; rw = rh * det.inW / det.inH }
                                val rx = (cx.toInt() - rw / 2).coerceIn(0, w - rw)
                                YoloInput(b, det.prepare(yuv, b, rx, bottom - rh, rw, rh))
                            }
                        } else null
                        ij = InferJob(input, dtUs, yuv.ptsUs, fSrc, w, h, yi)
                    }
                }

                // Quá nóng: chỉ dựng ảnh hiển thị mỗi displayEvery khung (suy luận vẫn đủ nhịp đã chọn)
                dcnt++
                if (displayEvery > 1 && dcnt % displayEvery != 0L) {
                    if (ij != null) {
                        while (run.alive && !inferQ.offer(ij, 100, TimeUnit.MILLISECONDS)) { /* chờ chỗ trống */ }
                    }
                    continue
                }
                // Ảnh hiển thị. Phản chiếu kính lái: HUD vẽ trên nền đen nên không cần đổi YUV -> RGB mỗi khung,
                // chỉ đổi 4 lần/giây cho ảnh xem lại cảnh báo / ảnh huấn luyện (đỡ nhiều CPU và nhiệt)
                val dh = DW * h / w
                if (rgb.size != DW * dh) { rgb = IntArray(DW * dh); ring.fill(null) }
                val bmp = ring[ri] ?: Bitmap.createBitmap(DW, dh, Bitmap.Config.ARGB_8888).also { ring[ri] = it }
                val nowConv = SystemClock.elapsedRealtime()
                // Hình đang qua GPU: bitmap chỉ dùng cho ảnh cảnh báo / huấn luyện nên cũng chỉ đổi 4 lần/giây
                val gpuShow = (dec as? CameraSource)?.previewing == true || (dec as? UsbCamSource)?.previewing == true
                var shownBmp = lastBmp
                if (shownBmp == null || shownBmp.height != dh || !(HudRenderer.reflect || gpuShow) || nowConv - lastConv >= (if (box.watching) BOX_CONV_MS else REFLECT_CONV_MS)) {
                    conv.convert(yuv, DW, dh, rgb)
                    bmp.setPixels(rgb, 0, DW, 0, 0, DW, dh)
                    lastConv = nowConv
                    shownBmp = bmp
                    lastBmp = bmp
                    ri = (ri + 1) % RING   // chỉ xoay vòng khi có ảnh mới: khung không đổi màu dùng lại ảnh gần nhất (không bị ô trống)
                }

                val prepMs = SystemClock.elapsedRealtime() - t0
                if (ij != null) {
                    while (run.alive && !inferQ.offer(ij, 100, TimeUnit.MILLISECONDS)) { /* chờ chỗ trống */ }
                }
                val job = FrameJob(shownBmp ?: bmp, yuv.ptsUs, fSrc, cx, cy, w, h, prepMs, yuv.rxMs, yuv.lagMs, gpuShow)
                while (run.alive && !frameQ.offer(job, 100, TimeUnit.MILLISECONDS)) { /* chờ chỗ trống */ }
            }
        } catch (e: Throwable) {
            err.compareAndSet(null, e)
        } finally {
            done.set(true)
        }
    }

    // Luồng B: NPU (supercombo + YOLO) + tự hiệu chỉnh + bộ điều tiết nhiệt. Không đụng tới nhịp hiển thị.
    private fun infer(
        run: Run,
        eng: DrivingEngine?,
        det: YoloDetector?,
        q: ArrayBlockingQueue<InferJob>,
        done: AtomicBoolean,
        err: AtomicReference<Throwable?>
    ) {
        try {
            var n = 0
            var dets: List<Detection> = emptyList()
            var speedEma = 0f
            var calDz = 0f; var calDy = 0f; var calN = 0; var calT0 = 0L
            var lastPoll = 0L
            var lastTLog = 0L
            var held = 0      // mức giảm tải đang áp dụng (tăng ngay, hạ từ từ)
            var cpuEma = Float.NaN
            var cpuLv = 0
            var cool72 = -1L
            var hotSaid = -1_000_000L
            var coolerSaid = -1_000_000L
            var calm = 0
            while (run.alive) {
                val job = q.poll(100, TimeUnit.MILLISECONDS)
                // Đọc nhiệt cả khi không có khung (lúc tạm nghỉ làm mát, luồng dựng khung không gửi gì)
                val c = SystemClock.elapsedRealtime()
                if (c - lastPoll >= THERMAL_POLL_MS) {
                    lastPoll = c
                    try {
                        val ti = thermal.read()
                        // Nhiệt CPU (làm mượt): >= 70°C mức 2, >= 78°C mức 3, giữ mức 3 tới khi < 72°C liền 30 s
                        val cpu = thermalLog.cpuC()
                        if (!cpu.isNaN()) cpuEma = if (cpuEma.isNaN()) cpu else cpuEma * 0.7f + cpu * 0.3f
                        cpuLv = when {
                            cpuEma >= 78f -> { cool72 = -1L; 3 }
                            cpuLv == 3 -> if (cpuEma < 72f) {
                                if (cool72 < 0L) cool72 = c
                                if (c - cool72 >= 30_000L) 2 else 3
                            } else { cool72 = -1L; 3 }
                            cpuEma >= 70f -> 2
                            else -> 0
                        }
                        val lv = maxOf(thermal.level(ti), targetLevel(ti.batteryC), if (thermalAuto) cpuLv else 0)
                        if (lv >= held) { held = lv; calm = 0 }
                        else if (++calm >= 3) { held--; calm = 0 }   // 3 lần đọc liền (6 s) thấp hơn mới hạ mức
                        applyThermal(held)
                        heatLevel = held
                        thermalLine = thermalText(ti, held)
                        perfCpu = cpuEma
                        cpuNowC = cpuEma; battNowC = ti.batteryC
                        perfText = buildString {
                            append("CPU ").append(if (cpuEma.isNaN()) "--" else cpuEma.roundToInt().toString()).append("°C")
                            append(" · PIN ").append(if (ti.batteryC.isNaN()) "--" else ti.batteryC.roundToInt().toString()).append("°C")
                            if (commaOn && commaOnWhat.isNotEmpty()) append(" · comma ").append(commaOnWhat).append(' ').append(npuRate()).append("/s")
                            if (yoloOn) detector?.let { append(" · YOLOX ").append(if (it.onNpu) "NPU " else "CPU ").append(yoloHz.roundToInt()).append("/s") }
                        }
                        // Mức 3 trở lên: nhắc người lái một lần mỗi 10 phút
                        if (thermalAuto && held >= 3 && c - hotSaid > 600_000L) {
                            hotSaid = c
                            val t = when {
                                cooler -> "Máy vẫn nóng dù có sò lạnh, kiểm tra sò đã cắm nguồn và áp sát lưng máy chưa"
                                ti.plugged -> "Máy đang nóng, hãy bật điều hoà hướng vào điện thoại và dùng sạc chậm"
                                else -> "Máy đang nóng, hãy bật điều hoà hướng vào điện thoại"
                            }
                            remind(t)
                        }
                        // Sò lạnh: pin dưới 25°C là ngang điểm sương không khí nóng ẩm, lưng máy dễ đọng nước (nhắc mỗi 10 phút)
                        if (cooler && !ti.batteryC.isNaN() && c - coolerSaid > 600_000L) {
                            val t = when {
                                ti.batteryC < COOLER_DEW_C -> "Pin dưới ${COOLER_DEW_C.roundToInt()} độ, dễ đọng hơi nước, nên giảm mức sò lạnh"
                                ti.batteryC >= coolTarget - 2f && held < 3 -> "Pin đang ấm lên, sò lạnh có thể chưa chạy"
                                else -> ""
                            }
                            if (t.isNotEmpty()) {
                                coolerSaid = c
                                remind(t)
                                status = t
                            }
                        }
                        // Nhật ký nhiệt: mỗi 10 s một dòng CSV (xem Cài đặt › Thông tin › Nhật ký nhiệt)
                        if (c - lastTLog >= 10_000L) {
                            lastTLog = c
                            thermalLog.log(ti, held, yoloHz, npuRate(), displayEvery, latest?.npuMs ?: -1L, coolPause, gps.speedKmh())
                        }
                        // Tạm nghỉ làm mát: Android báo CRITICAL hoặc pin quá ngưỡng -> dừng NPU/YOLO trước khi hệ thống
                        // (ColorOS...) tự đóng app vì nóng. Chạy lại khi pin về gần nhiệt độ mục tiêu.
                        val hot = ti.status >= 4 || (!ti.batteryC.isNaN() && ti.batteryC >= pauseC())
                        val cooled = ti.status <= 2 && (ti.batteryC.isNaN() || ti.batteryC <= coolTarget + 1f)
                        if (thermalAuto && !coolPause && hot) {
                            coolPause = true
                            latest = null
                            dets = emptyList()
                            tracker.reset()
                            coolNote = "Pin %.1f°C, Android báo %s".format(ti.batteryC, ThermalMonitor.statusName(ti.status))
                            Log.w(TAG, "tạm nghỉ làm mát: $coolNote")
                            remind("Máy quá nóng, tạm dừng cảnh báo để làm mát", urgent = true)
                        } else if (coolPause && (cooled || !thermalAuto)) {
                            coolPause = false
                            Log.w(TAG, "hết tạm nghỉ làm mát")
                            if (useVoice()) voice.say("Đã chạy lại cảnh báo", minGapMs = 0L)
                        }
                    } catch (_: Throwable) {}
                }
                if (job == null) {
                    if (done.get() && q.isEmpty()) break else continue
                }
                if (coolPause) continue

                val t0 = SystemClock.elapsedRealtime()
                var ranComma = false
                val out = if (eng == null || job.input.isEmpty() || commaDead) HudRenderer.straightOut() else try {
                    eng.step(job.input).also { ranComma = true }
                } catch (t: Throwable) {
                    // comma.ai hỏng giữa chừng: YOLOX vẫn phải chạy tiếp, không dừng cả app
                    Log.w(TAG, "comma.ai lỗi, chạy tiếp bằng YOLOX", t)
                    commaDead = true
                    commaFailed = true
                    commaOnWhat = ""
                    commaError = t.message ?: t.javaClass.simpleName
                    HudRenderer.straightOut()
                }
                val npuMs = SystemClock.elapsedRealtime() - t0

                // YOLO (NPU) theo nhịp yoloHz (luồng A đã chọn khung); các khung giữa dùng lại hộp gần nhất
                var detMs = -1L
                val yi = job.yolo
                if (det != null && yoloOn && yoloHz > 0f) {
                    if (yi != null) {
                        val s0 = SystemClock.elapsedRealtime()
                        try {
                            dets = tracker.update(det.detect(yi.buf, yi.lb, job.w, job.h), job.ptsUs)
                            if (useCamera) horizonFromCars(dets, job.w, job.h)
                        } catch (t: Throwable) {
                            Log.w(TAG, "YOLO lỗi, tắt", t)
                            yoloError = t.message ?: t.javaClass.simpleName
                            yoloOn = false
                            dets = emptyList()
                        }
                        detMs = SystemClock.elapsedRealtime() - s0
                    }
                } else if (dets.isNotEmpty()) {
                    dets = emptyList()
                    tracker.reset()
                }

                // Tốc độ: model tính theo bước 50 ms, hiệu chỉnh theo dt thực giữa 2 khung suy luận
                val vKmh = out[887] * 3.6f * (STEP_US.toFloat() / job.dtUs.coerceAtLeast(1L))
                speedEma = if (n == 0) vKmh else speedEma * SPEED_EMA + vKmh * (1f - SPEED_EMA)

                // Tự hiệu chỉnh từ hướng chuyển động ước lượng (pose tx,ty,tz tại 887..889; yaw rate tại 892)
                if (fitCalReset) { fitCalReset = false; calDz = 0f; calDy = 0f; calN = 0; calT0 = 0L }
                if (fitOn) {
                    val seen = ranComma && out[531] > 0f && out[533] > 0f       // xác suất hai vạch làn mình > 50% (HudRenderer.LANE_PROB)
                    showFit { it.copy(lanes = it.lanes || seen, kmh = driveKmh.roundToInt(), comma = commaOn && commaError.isEmpty()) }
                }
                if ((autoCal || fitOn) && !fitHor && n >= WARMUP) {
                    val tx = out[887]
                    val ty = out[888]
                    val tz = out[889]
                    val yawRate = out[892]
                    if (tx > AUTO_MIN_SPEED && abs(yawRate) < 0.03f) {
                        val dz = (tz / tx).coerceIn(-0.2f, 0.2f)
                        val dy = (ty / tx).coerceIn(-0.2f, 0.2f)
                        calDz += dz; calDy += dy; calN++
                    }
                    val nowC = SystemClock.elapsedRealtime()
                    if (calT0 == 0L) calT0 = nowC
                    if (fitOn) showFit { it.copy(hor = minOf((nowC - calT0) / CAL_WIN_MS.toFloat(), calN / CAL_MIN_N.toFloat(), 0.98f)) }
                    if (nowC - calT0 >= CAL_WIN_MS) {
                        if (calN >= CAL_MIN_N) {
                            horizon = (horizon + CAL_DAMP * AUTO_SIGN * job.fSrc * (calDz / calN) / job.h).coerceIn(0.3f, 0.8f)
                            cxShift = (cxShift + CAL_DAMP * AUTO_SIGN * job.fSrc * (calDy / calN) / job.w).coerceIn(-0.15f, 0.15f)
                            if (calBy == CAL_NONE) calBy = CAL_DRIVE
                            prefs.edit().putFloat(calKey("horizon"), horizon).putInt(calKey("calBy"), calBy).apply()   // nhớ cho lần chạy sau
                            calDz = 0f; calDy = 0f; calN = 0; calT0 = nowC
                            if (fitOn) { fitHor = true; showFit { it.copy(hor = 1f) } }
                        } else if (nowC - calT0 >= 4 * CAL_WIN_MS) { calDz = 0f; calDy = 0f; calN = 0; calT0 = nowC }   // quá lâu không đủ mẫu (kẹt xe, cua): làm lại
                    }
                }

                lastOutput = out
                lastIdx = n
                latest = Latest(out, dets, speedEma, npuMs, detMs, n, noAi = !ranComma && (det == null || !yoloOn))
                n++
            }
        } catch (e: Throwable) {
            err.compareAndSet(null, e)
            run.end()
        }
    }

    // Luồng C (luồng gọi): vẽ HUD lên MỌI khung, giữ nhịp theo pts của video, rồi đẩy ra UI
    private fun render(run: Run, live: Boolean, beeper: BeepPlayer, frameQ: ArrayBlockingQueue<FrameJob>, done: AtomicBoolean) {
        var shown = 0
        var wall0 = 0L
        var pts0 = 0L
        var lastStatus = SystemClock.elapsedRealtime()
        var shownAtStatus = 0
        var lastYoloMs = -1L
        var riskRun = 0
        var riskSince = 0L
        var boxWords = ""
        var alertUntil = 0L
        var movedUntil = 0L
        var say = Triple("", "", "")
        var cautionUntil = 0L
        var lastFrameAt = SystemClock.elapsedRealtime()
        var lastRn = -1
        var rnAt = 0L
        var delayMs = Float.NaN   // từ lúc nhận khung của cam Wi‑Fi tới lúc đưa lên màn hình (làm mượt)
        var lastDelayLog = 0L
        var stillSince = -1L      // bắt đầu đứng yên (ms)
        idle = false
        dimNow = false
        while (run.alive) {
            var job = frameQ.poll(100, TimeUnit.MILLISECONDS)
            if (live) while (true) job = frameQ.poll() ?: break   // camera thật: chỉ vẽ khung mới nhất
            if (job == null) {
                if (done.get() && frameQ.isEmpty()) break
                // Tạm nghỉ làm mát: luồng A cố ý không đẩy khung, không phải camera treo (trước đây bị mở lại camera liên tục)
                if (coolPause) { lastFrameAt = SystemClock.elapsedRealtime(); continue }
                if (onAir && !lost && SystemClock.elapsedRealtime() - lastFrameAt > 1500L) lost = true
                if (live && SystemClock.elapsedRealtime() - lastFrameAt > STALL_MS) {
                    status = "Camera treo, đang mở lại..." + ((curSrc as? UsbCamSource)?.info()?.let { " ($it)" } ?: "")
                    break
                }
                continue
            }
            // Icon CAMERA: chậm (cam) khi khung cách nhau > 150 ms hoặc kết quả nhận diện cũ > 0,5 s; mất (đỏ) khi chưa có / cũ > 2 s
            val frameGap = SystemClock.elapsedRealtime() - lastFrameAt
            lastFrameAt = SystemClock.elapsedRealtime()

            val r = latest
            if (r != null && r.n != lastRn) { lastRn = r.n; rnAt = lastFrameAt }
            val camState = when {
                r == null || lastFrameAt - rnAt > 2000L -> 2
                frameGap > 150L || lastFrameAt - rnAt > 500L -> 1
                else -> 0
            }
            var risk = 0
            // Viền cảnh báo vẽ ngay trong HUD (vùng mặt đường); dùng trạng thái hiện tại, trễ tối đa 1 khung
            val nowPre = SystemClock.elapsedRealtime()
            val frameAlert = when {
                !warnOn -> 0
                nowPre < alertUntil -> 2
                nowPre < cautionUntil -> 1
                else -> 0
            }
            var logSpd = 0f
            var logWarn = 0f
            var road: Picture? = null     // dải đường, chưa có chữ
            var pic: Picture? = null      // cho màn điện thoại
            if (r != null) {
                val cam = Cam(job.fSrc, job.cx, job.cy, DW / job.w.toFloat(), fish, job.w, job.h)
                // Camera thật: ưu tiên tốc độ GPS
                val spd = if (live) (gps.speedKmh() ?: r.speedKmh) else r.speedKmh
                // Ảnh gốc (chưa vẽ HUD) cho ảnh cảnh báo và ảnh huấn luyện
                clips.feed(job.bmp, nowPre)
                // Thu ảnh huấn luyện tạm ngừng khi máy ấm (mức 2+) cho đỡ ghi bộ nhớ
                // HUD ghi thành Picture (danh sách lệnh vẽ), lớp phủ phát lại bằng GPU; không vẽ lên bitmap nữa
                val pk = Picture()
                val pc = pk.beginRecording(DW, job.bmp.height)
                risk = HudRenderer.draw(pc, r.out, cam, DW, r.dets, job.ptsUs,
                    signLimit = signLimit(), animSec = job.ptsUs / 1_000_000f,
                    // Cảnh báo va chạm lấy tốc độ lớn hơn giữa GPS và camera: GPS = 0 (đứng yên / không fix tốt)
                    // không được làm tắt cảnh báo khi camera thấy xe đang chạy
                    warnSpeedKmh = maxOf(spd, r.speedKmh),
                    srcH = job.h, hoodFrac = hoodCut, roadMode = roadMode, alertFrame = frameAlert,
                    gpsState = if (live) gps.quality() else 2,
                    camState = if (r.noAi) 2 else camState,   // không model nào chạy: không được báo là đang quét
                    perfText = perfText, perfHot = perfCpu >= 70f,
                    // Ảnh cũ hơn thực tế bao lâu: AI tính ~0,1 s; cam Wi-Fi thêm trễ đo được trong app và mạng, cùng phần trễ bên trong cam
                    lagS = (AI_LAG_S + if (job.rxMs > 0L) WIFI_CAM_LAG_S + (job.lagMs + if (delayMs.isNaN()) 0f else delayMs) / 1000f else 0f).coerceAtMost(0.7f),
                    labels = false)
                pk.endRecording()
                road = pk
                pic = Picture().also { p -> p.beginRecording(DW, job.bmp.height).let { it.drawPicture(pk); HudRenderer.drawMark(it) }; p.endRecording() }
                if (r.yoloMs >= 0) lastYoloMs = r.yoloMs
                logSpd = spd
                logWarn = maxOf(spd, r.speedKmh)
                driveKmh = logWarn
            }
            // Mức 2 (nguy hiểm): liên tục >= 3 khung (~100 ms) mới kích hoạt tiếng tít + viền đỏ, giữ thêm 0,6 s.
            // Mức 1 (chú ý): chỉ viền vàng, không tiếng (giọng đọc thì nhắc nhẹ), giữ thêm 0,3 s cho đỡ nhấp nháy.
            // Tính theo thời gian: lúc chạy nền chỉ dựng 5 hình/s, chờ đủ 3 khung thì báo trễ gần nửa giây.
            val nowMs = SystemClock.elapsedRealtime()
            if (risk >= 2) { if (riskRun++ == 0) riskSince = nowMs } else riskRun = 0
            val danger = riskRun >= 3 || (riskRun == 2 && nowMs - riskSince >= 100L)
            val dangerStart = danger && nowMs >= alertUntil
            val cautionStart = risk == 1 && nowMs >= cautionUntil && nowMs >= alertUntil
            // Ghi nhật ký khi một đợt cảnh báo BẮT ĐẦU (không ghi lặp mỗi khung khi đang kêu)
            if (logOn && warnOn) {
                if (dangerStart) alertLog.log(2, live, job.ptsUs, logSpd, logWarn, hoodCut)
                else if (cautionStart) alertLog.log(1, live, job.ptsUs, logSpd, logWarn, hoodCut)
            }
            // Ảnh để xem lại: mọi lần nguy hiểm + lần chú ý do xe cắt đầu
            if (warnOn && (dangerStart || (cautionStart && HudRenderer.riskKind == "cutin"))) {
                val info = "Mức ${if (dangerStart) 2 else 1} · ${HudRenderer.riskReason} · " +
                    (if (HudRenderer.riskCls < 0) "Xe phía trước" else clsName(HudRenderer.riskCls)) +
                    (if (HudRenderer.riskDist.isNaN()) "" else " · %.0f m".format(HudRenderer.riskDist)) +
                    " · %.0f km/h".format(logWarn)
                // Ảnh cảnh báo cần cả HUD: ghép bitmap + Picture vào một bản sao
                val shot = job.bmp.copy(Bitmap.Config.ARGB_8888, true)
                road?.let { val c = Canvas(shot); c.drawPicture(it); HudRenderer.drawLabels(c) }
                clips.trigger(shot, info, nowMs)
                shot.recycle()
            }
            if (danger) alertUntil = nowMs + 600L
            if (risk >= 1) boostUntil = nowMs + 3000L   // có nguy cơ: NPU đủ 20 lần/giây trong 3 s
            if (risk == 1) cautionUntil = nowMs + 300L

            // Giọng đọc: câu theo loại cảnh báo (không đọc tên xe)
            if (warnOn && useVoice()) {
                voice.volume = beepVolume / 100f
                if (danger) voice.say(alertWords(2), urgent = true, minGapMs = 2500L)
                else if (cautionStart) voice.say(alertWords(1), urgent = false, minGapMs = 6000L)
            }
            // Xe trước đã chạy (đang đứng chờ)
            if (HudRenderer.consumeLeadMoved()) {
                if (useVoice()) voice.say("Xe trước đã chạy", minGapMs = 10_000L) else if (!mute) beeper.chime()
                movedUntil = nowMs + 2600L
            }
            // Đứng yên hơn 3 s: giảm tải
            if (logWarn < 2f) { if (stillSince < 0L) stillSince = nowMs; idle = nowMs - stillSince > 3000L }
            else { stillSince = -1L; idle = false }
            val dim = live && stillSince >= 0L && nowMs - stillSince > DIM_STILL_MS && nowMs >= alertUntil && nowMs >= cautionUntil
            if (dimNow != dim) dimNow = dim
            val alert = warnOn && nowMs < alertUntil
            val cautionNow = warnOn && !alert && nowMs < cautionUntil
            if (cautionOn != cautionNow) cautionOn = cautionNow
            if (box.connected) {
                val lv = if (alert) 2 else if (cautionNow) 1 else 0
                // Câu cảnh báo giữ nguyên trong lúc viền còn sáng, vì khung hiện tại có thể đã hết nguy hiểm
                if (risk > 0) boxWords = alertWords(lv.coerceAtLeast(1))
                val scan = r != null && !r.noAi && camState != 2
                val m = if (scan) HudRenderer.leadM else Float.NaN
                box.push(BoxLink.State(m, if (lv > 0) boxWords else if (!scan) "AI chưa chạy" else if (m.isNaN()) "Đường thoáng" else HudRenderer.leadWhat.lowercase().replaceFirstChar { it.uppercase() },
                    lv, scan, signLimit()), job.bmp, road?.let { rd ->
                    Picture().also { p -> p.beginRecording(DW, job.bmp.height).let { it.drawPicture(rd); HudRenderer.drawLabels(it) }; p.endRecording() } })
            }
            // Màn lái. Câu cảnh báo giữ nguyên trong lúc dải còn hiện, vì khung hiện tại có thể đã hết nguy hiểm
            val lvNow = if (alert) 2 else if (cautionNow) 1 else if (nowMs < movedUntil) 3 else 0
            if (lvNow == 3) say = Triple("Xe trước đã chạy", "", "")
            else if (lvNow > 0 && risk > 0) say = alertText(HudRenderer.riskKind, lvNow, HudRenderer.riskCls, HudRenderer.cutInLeft)
            val ai = if (r == null) DriveView.AI_WAIT else if (r.noAi) DriveView.AI_OFF else if (camState == 2) DriveView.AI_WAIT else DriveView.AI_OK
            val near = HudRenderer.leadM
            val v = DriveView(if (ai != DriveView.AI_OK || near.isNaN()) -1 else near.roundToInt(), lvNow, if (lvNow > 0) say.first else "",
                if (lvNow > 0) say.second else "", if (lvNow > 0) say.third else "", ai, signLimit(), HudRenderer.seenSign())
            if (v != view) view = v
            if (!onAir) {
                onAir = true; hadLive = true
                if (live && camKind == CamKind.WIFI) direct.start()
                if (switchedAt > 0L) { DashcamLog.add("đổi sang ${camKind.label}: ${SystemClock.elapsedRealtime() - switchedAt} ms thì có hình"); switchedAt = 0L }
            }
            if (lost) lost = false

            if (!live) {
                val now = System.nanoTime()
                if (shown == 0) { wall0 = now; pts0 = job.ptsUs }
                var due = wall0 + (job.ptsUs - pts0) * 1000L
                if (now - due > RESYNC_NS) { wall0 += now - due; due = now }
                while (true) {
                    val wait = due - System.nanoTime()
                    if (wait <= 0) break
                    LockSupport.parkNanos(wait)
                }
            }

            hudSink?.invoke(pic)
            val asp = job.w / job.h.toFloat()
            if (abs(asp - frameAspect) > 0.01f) frameAspect = asp
            if (job.gpu) {
                if (!previewing) previewing = true
                if (frame != null) frame = null
            } else {
                if (previewing) previewing = false
                frame = job.bmp
            }
            shown++
            if (job.rxMs > 0L) {
                val ms = (SystemClock.elapsedRealtime() - job.rxMs).toFloat()
                delayMs = if (delayMs.isNaN()) ms else delayMs * 0.9f + ms * 0.1f
            }
            val flashOn = alert && ((job.ptsUs / 150_000L) % 2L == 0L)
            if (alertFlash != flashOn) alertFlash = flashOn
            if (alert && !mute && !useVoice()) beeper.beep()

            val t = SystemClock.elapsedRealtime()
            if (t - lastStatus >= STATUS_MS) {
                val fps = (shown - shownAtStatus) * 1000f / (t - lastStatus)
                lastStatus = t
                shownAtStatus = shown
                val sb = StringBuilder()
                sb.append("t=").append("%.1f".format(job.ptsUs / 1_000_000.0)).append("s | khung ").append(shown)
                sb.append(" | hiển thị ").append("%.0f".format(fps)).append(" fps")
                if (r != null) {
                    sb.append(" | suy luận #").append(r.n).append(" | NPU ").append(r.npuMs).append(" ms")
                }
                if (!delayMs.isNaN()) {
                    // Không gồm độ trễ cố định bên trong camera (LANE không đo được), chỉ gồm phần app và mạng
                    val d = "trễ mạng ${job.lagMs} ms + xử lý ${delayMs.roundToInt()} ms"
                    sb.append(" | ").append(d)
                    if (t - lastDelayLog >= 10_000L) {
                        lastDelayLog = t
                        DashcamLog.add("$d, %.0f hình/s, ".format(fps) + ((curSrc as? NetStreamSource)?.health() ?: ""))
                    }
                }
                sb.append(" | CPU ").append(job.prepMs).append(" ms")
                if (lastYoloMs >= 0) sb.append(" | YOLO ").append(lastYoloMs).append(" ms")
                sb.append(" | lệch ngang ").append((cxShift * 100).roundToInt()).append("%")
                status = sb.toString()
                Log.d(TAG, status)
            }
        }
    }

    private fun alertWords(level: Int): String = when (HudRenderer.riskKind) {
        "cutin" -> if (HudRenderer.cutInLeft) "Xe cắt đầu bên trái" else "Xe cắt đầu bên phải"
        "red" -> "Đèn đỏ phía trước"
        "tail", "gap" -> if (level >= 2) "Quá gần, giảm tốc" else "Giữ khoảng cách"
        else -> if (level >= 2) "Phanh! Xe phía trước" else "Chú ý xe phía trước"
    }

    // Chính sách giảm tải theo mức nhiệt. YOLO luôn chạy (chỉ giãn nhịp) vì là nguồn cảnh báo va chạm;
    // model quen với 20 Hz nên chỉ hạ nhịp suy luận ở mức nặng nhất.
    private fun applyThermal(lv: Int) {
        level = lv
        displayEvery = when {
            ecoMode && !phoneVisible() -> if (box.watching) 2 else 4   // không ai nhìn điện thoại: dựng ít hình, box đang xem thì ~10 hình/s
            thermalAuto && lv >= 3 -> 2
            else -> 1
        }
        // YOLO không tắt hẳn ở mức nào: nó là nguồn chính của cảnh báo xe cắt đầu / người đi bộ
        yoloHz = if (!thermalAuto) 10f else when (lv) {
            0, 1 -> if (ecoMode) 5f else 7f
            2 -> 4f
            else -> 2.5f
        }
    }

    private fun phoneVisible(): Boolean = try {
        val i = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(i)
        i.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Throwable) { true }

    // Mức giảm tải theo nhiệt độ pin so với mục tiêu (pin nóng chậm hơn chip nên bắt đầu sớm 1,5 °C)
    private fun targetLevel(batteryC: Float): Int {
        if (!thermalAuto || batteryC.isNaN()) return 0
        val t = coolTarget
        return when {
            batteryC >= t + 4f -> 4
            batteryC >= t + 2f -> 3
            batteryC >= t + 0.5f -> 2
            batteryC >= t - 1.5f -> 1
            else -> 0
        }
    }

    private fun thermalText(i: ThermalInfo, lv: Int): String {
        val sb = StringBuilder()
        sb.append("Pin ").append(if (i.batteryC.isNaN()) "--" else "%.1f".format(i.batteryC)).append("°C")
        sb.append(" | Nhiệt ").append(ThermalMonitor.statusName(i.status))
        if (!i.headroom.isNaN()) sb.append(" (headroom ").append("%.2f".format(i.headroom)).append(")")
        if (i.plugged) sb.append(" | đang sạc")
        else if (!i.powerW.isNaN()) sb.append(" | ≈").append("%.1f".format(i.powerW)).append(" W")
        sb.append(" | mức giảm tải ").append(lv)
        sb.append(" | NPU ").append(npuRate()).append(" lần/s | YOLO ").append("%.1f".format(yoloHz)).append(" lần/s")
        if (displayEvery > 1) sb.append(" | màn hình ").append(20 / displayEvery).append(" hình/s")
        return sb.toString()
    }

    fun start() { useCamera = false; wantCamera = false; launch() }
    // Giữ dịch vụ nền camera suốt lúc chạy: tắt màn hình / chuyển app khác (Android Auto) camera vẫn chạy
    fun startCamera() { retryDelayMs = RETRY_MS; useCamera = true; videoOn = false; hadLive = false; wantCamera = true; HudFgService.startIfVisible(ctx); if (!running) status = "Đang mở camera..."; launch() }

    private fun openSource(live: Boolean, uri: Uri?, run: Run): FrameSource {
        if (!live) return VideoDecoder(ctx, uri!!)
        return when (camKind) {
            CamKind.PHONE -> CameraSource(ctx) { run.alive }.also { if (gpuPreview) it.previewTexture = previewTexture }
            // Camera USB: đọc thẳng chuẩn UVC (webcam, module camera USB), không được mới thử Camera2 camera ngoài
            CamKind.USB -> UsbCamSource(ctx) { run.alive }.also { if (gpuPreview) it.previewTexture = previewTexture }
            CamKind.WIFI -> {
                status = "Đang chờ Wi-Fi của camera..."
                DashcamWifi.waitNear(ctx, streamUrl.trim(), WIFI_WAIT_MS) { run.alive }
                status = "Đang mở camera ${camKind.label}..."
                NetStreamSource(ctx, streamUrl.trim()) { run.alive }
            }
        }
    }

    private fun launch() {
        val uri = videoUri
        val live = useCamera
        if (!live && uri == null) { status = "Chưa chọn video"; return }
        if (running) return
        running = true
        onAir = false; lost = false; view = DriveView()
        val run = Run(++gen)
        val prev = worker
        alertFlash = false
        cautionOn = false
        worker = Thread {
            val startedAt = SystemClock.elapsedRealtime()
            var dec: FrameSource? = null
            var producer: Thread? = null
            var inferT: Thread? = null
            var bp: BeepPlayer? = null
            try {
                // Nối Wi‑Fi cam ngay trong lúc nguồn cũ đang tắt và model đang nạp
                val wifi = if (live && camKind == CamKind.WIFI) Thread { DashcamWifi.ensure(ctx, streamUrl.trim()) }.also { it.start() } else null
                // Chờ lần chạy trước thả camera / NPU hẳn rồi mới bắt đầu
                if (prev != null && prev.isAlive) {
                    status = "Đang dừng nguồn cũ..."
                    prev.join()
                }
                if (!run.alive) return@Thread
                cxShift = 0f
                level = 0
                yoloHz = 7f
                boostUntil = 0L
                displayEvery = 1
                latest = null
                tracker.reset()
                HudRenderer.resetRisk()
                bp = BeepPlayer(beepVolume.toInt())
                beeper = bp
                ModelFiles.onProgress = { status = it }
                htpMode = if (ecoMode) "balanced" else "sustained_high_performance"   // áp dụng khi nạp model (lần mở app sau)
                // Tắt comma.ai, đổi bản nhẹ / lớn hoặc lần trước chạy hỏng: đóng model, trả bộ nhớ NPU
                engine?.let { if (!commaOn || commaDead || it.small != commaSmall) { it.close(); engine = null } }
                commaDead = false
                smallComma = commaSmall
                if (commaOn && engine == null && !commaFailed) {
                    status = "Đang nạp comma.ai (lần đầu có thể mất nhiều phút)..."
                    var e: DrivingEngine? = null
                    try {
                        e = DrivingEngine(ctx)
                        Log.d(TAG, "engine loaded in ${e.load()} ms, npu=${e.onNpu}")
                        engine = e
                        commaError = ""
                    } catch (t: Throwable) {
                        // Không nạp được comma.ai: vẫn chạy YOLOX để còn cảnh báo
                        Log.w(TAG, "comma.ai không nạp được", t)
                        try { e?.close() } catch (_: Throwable) {}
                        commaFailed = true
                        commaError = t.message ?: t.javaClass.simpleName
                    }
                }
                val eng = engine
                commaOnWhat = if (eng == null) "" else if (eng.onNpu) "NPU" else "CPU"
                eng?.reset()
                if (!yoloTried) {
                    yoloTried = true
                    try {
                        status = "Đang nạp YOLO (lần đầu trên NPU có thể mất vài phút)..."
                        val y = YoloDetector(ctx)
                        Log.d(TAG, "yolo loaded in ${y.load()} ms, npu=${y.onNpu}")
                        detector = y
                    } catch (e: Throwable) {
                        Log.w(TAG, "YOLO tắt", e)
                        detector = null
                        yoloError = e.message ?: e.javaClass.simpleName
                        status = "YOLO tắt: ${e.message}"
                    }
                }
                val det = detector
                if (!run.alive) return@Thread
                if (live) status = "Đang mở camera ${camKind.label}..."
                while (run.alive && wifi?.isAlive == true) wifi.join(100)
                val d = openSource(live, uri, run)
                dec = d
                curSrc = d
                d.open()
                if (d is CameraSource && d.hfovDeg > 0f) hfov = d.hfovDeg.coerceIn(20f, 140f)
                if (d is NetStreamSource) {
                    hfov = if (d.is70mai) Cam70.HFOV else hfov
                    DashcamWifi.remember(ctx)
                }
                fish = d is NetStreamSource && d.is70mai
                if (fish && !prefs.getBoolean("cal70", false)) loadCal()      // lần đầu biết đây là 70mai (vừa chọn cam xong)

                val frameQ = ArrayBlockingQueue<FrameJob>(2)
                val inferQ = ArrayBlockingQueue<InferJob>(2)
                val done = AtomicBoolean(false)
                val err = AtomicReference<Throwable?>(null)
                producer = Thread { produce(run, d, eng, det, frameQ, inferQ, done, err) }.also { it.start() }
                inferT = Thread { infer(run, eng, det, inferQ, done, err) }.also { it.start() }
                render(run, live, bp, frameQ, done)
                err.get()?.let { throw it }
                if (run.current) status += " | kết thúc"
            } catch (e: Throwable) {
                Log.e(TAG, "run failed", e)
                if (run.current) status = "Lỗi: ${e.message}"
            } finally {
                run.end()
                try { producer?.join(3000) } catch (_: Throwable) {}
                try { inferT?.join(3000) } catch (_: Throwable) {}
                try { dec?.release() } catch (_: Throwable) {}
                if (curSrc === dec) curSrc = null
                if (run.current) { previewing = false; hudSink?.invoke(null) }
                try { bp?.release() } catch (_: Throwable) {}
                if (beeper === bp) beeper = null
                if (run.current) {
                    alertFlash = false
                    cautionOn = false
                    onAir = false; lost = false; view = DriveView()
                    // Tự mở lại camera (chờ lâu dần nếu lỗi liên tục)
                    if (live && wantCamera) {
                        val ranMs = SystemClock.elapsedRealtime() - startedAt
                        retryDelayMs = if (ranMs > 10_000L) RETRY_MS else (retryDelayMs * 2).coerceAtMost(if (camKind == CamKind.WIFI) 3_000L else 10_000L)
                        val dl = retryDelayMs
                        status = "$status | mở lại camera sau ${(dl + 999) / 1000} s"
                        mainH.postDelayed({ if (wantCamera && !running) launch() }, dl)
                    }
                }
            }
        }.also { it.start() }
    }

}

// Giữ Runner sống qua lần xoay màn hình (Activity bị tạo lại, video vẫn đang chạy)
internal object RunnerHolder {
    private var runner: Runner? = null
    fun get(ctx: Context): Runner = runner ?: Runner(ctx).also { runner = it }
}

// Các mục đã bỏ khỏi Cài đặt (2.0.22): xoá giá trị cũ một lần để máy đang dùng cũng chạy theo mức mặc định,
// không bị kẹt ở một nút không còn thấy nữa. Số đã căn (chân trời, capo, chiều cao camera) giữ nguyên.
internal fun tidyPrefs(p: SharedPreferences) {
    if (p.getInt("tidy", 0) >= 1) return
    val e = p.edit().putInt("tidy", 1)
    for (k in listOf("autoCal", "hoodAuto", "cooler", "ecoMode", "commaOn", "commaSmall", "coolTarget", "beepVolume", "reflect", "dimStill", "alertLog", "collect", "hfovWifi")) e.remove(k)
    e.apply()
}
