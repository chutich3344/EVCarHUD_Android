package com.kevin.evcarhud

import android.graphics.Bitmap
import android.graphics.Canvas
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

// Kiểm tra phần lõi: đo khoảng cách, mức cảnh báo, theo dõi hộp, và việc comma.ai hỏng không kéo sập YOLOX
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoreTest {
    private val f = 1000f
    private val cam = Cam(f, 640f, 360f, 1f)
    private var pts = 0L
    val bmp: Bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)

    @Before fun reset() { HudRenderer.camH = 1.22f; HudRenderer.reflect = false; HudRenderer.resetRisk(); pts = 0L }

    // Ô tô rộng 1,8 m cách d mét, lệch ngang off mét
    private fun car(d: Float, off: Float = 0f, cls: Int = 2, width: Float = 1.8f, vx: Float = 0f, id: Int = 1): Detection {
        val w = f * width / d; val x = 640f + f * off / d; val y = 360f + f * 1.22f / d
        return Detection(cls, 0.9f, x - w / 2, y - w * 0.8f, x + w / 2, y, id, vx, 0f)
    }

    private fun frame(dets: List<Detection>, kmh: Float, mode: Int = HudRenderer.MODE_CITY, out: FloatArray = HudRenderer.straightOut()): Int {
        pts += 100_000L
        return HudRenderer.draw(Canvas(bmp), out, cam, 1280, dets, pts, warnSpeedKmh = kmh, srcH = 720, roadMode = mode)
    }

    @Test fun distanceShownWithoutComma() {
        for (d in listOf(8f, 15f, 30f, 50f)) {
            HudRenderer.resetRisk()
            frame(listOf(car(d)), 0f)
            assertEquals(d, HudRenderer.leadM, d * 0.05f)
        }
        frame(emptyList(), 40f)
        assertTrue(HudRenderer.leadM.isNaN())
    }

    @Test fun carInOtherLaneIsNotMeasured() {
        frame(listOf(car(20f, off = 3.6f)), 40f)
        assertTrue(HudRenderer.leadM.isNaN())
    }

    // Đầu ra comma.ai có xe dẫn đầu cách d mét
    private fun lead(d: Float) = HudRenderer.straightOut().also { it[1907] = d; it[2051] = 5f }

    @Test fun jumpyLeadWithoutBoxIsNotShown() {
        for (d in listOf(131f, 40f, 95f, 22f, 70f, 131f, 12f, 55f, 88f, 30f, 131f, 131f, 131f, 131f, 131f, 131f, 131f, 131f, 131f, 131f)) {
            frame(emptyList(), 0f, out = lead(d))
            assertTrue("$d", HudRenderer.leadM.isNaN())
        }
        frame(listOf(car(30f)), 0f, out = lead(12f))       // comma.ai đoán bừa, YOLOX thấy xe thật ở 30 m
        assertEquals(30f, HudRenderer.leadM, 2f)
    }

    @Test fun steadyLeadWithoutBoxIsShown() {
        repeat(10) { frame(emptyList(), 60f, out = lead(80f - it)) }
        assertEquals(71f, HudRenderer.leadM, 0.5f)
    }

    @Test fun leadAloneStillWarns() {
        var worst = 0; var d = 30f
        repeat(18) { worst = maxOf(worst, frame(emptyList(), 50f, out = lead(d))); d -= 1.2f }
        assertEquals(2, worst)
        assertFalse(HudRenderer.leadM.isNaN())
    }

    @Test fun fastClosingIsDanger() {
        var worst = 0; var d = 30f
        repeat(18) { worst = maxOf(worst, frame(listOf(car(d)), 50f)); d -= 1.2f }   // áp sát 12 m/s
        assertEquals(2, worst)
        assertEquals("ttc", HudRenderer.riskKind)
    }

    @Test fun steadyGapAndTrafficJamStayQuiet() {
        repeat(20) { assertEquals(0, frame(listOf(car(30f)), 50f)) }
        HudRenderer.resetRisk()
        repeat(20) { assertEquals(0, frame(listOf(car(4f)), 8f)) }     // bò sát nhau khi kẹt xe
    }

    @Test fun motorbikeCuttingIn() {
        var worst = 0; var off = 2.6f          // xe máy cách 6 m, từ bên phải lấn vào làn mình 2 m/s
        repeat(7) { worst = maxOf(worst, frame(listOf(car(6f, off = off, cls = 3, width = 0.75f)), 30f)); off -= 0.2f }
        assertEquals(2, worst)
        assertEquals("cutin", HudRenderer.riskKind)
        assertFalse(HudRenderer.cutInLeft)
    }

    // Xe đỗ sát đường, xe máy chạy song song: tới gần thì hộp trôi dần ra ngoài ảnh, không phải cắt đầu
    @Test fun parkedCarAndSideBikeStayQuiet() {
        var d = 40f
        repeat(34) { assertEquals(0, frame(listOf(car(d, off = 2.6f)), 40f)); d -= 1.1f }
        HudRenderer.resetRisk()
        repeat(20) { assertEquals(0, frame(listOf(car(7f, off = 1.9f, cls = 3, width = 0.75f)), 30f)) }
    }

    // Áp sát rồi vượt xe buýt ở làn bên: hộp lộ cả hông nên mép trong là đầu xa của xe, nhích dần vào giữa ảnh
    @Test fun longBusInNextLaneStaysQuiet() {
        var d = 30f
        while (d > 6f) {
            val x1 = 640f + f * 2.3f / (d + 11f); val x2 = 640f + f * 4.8f / d; val y = 360f + f * 1.22f / d
            val level = frame(listOf(Detection(5, 0.9f, x1, y - f * 3f / d, x2, y, 1, 0f, 0f)), 60f)
            assertEquals("cách $d m", 0, level)
            d -= 1.4f
        }
    }

    // Người băng qua đường, tới giữa đường đúng lúc xe mình tới
    @Test fun pedestrianCrossingWarnsBeforeEnteringPath() {
        var d = 30f; var off = 5f; var level = 0; var at = 99f
        repeat(24) {
            level = frame(listOf(car(d, off = off, cls = 0, width = 0.5f)), 36f)
            if (level == 2 && at == 99f) at = off
            d -= 1f; off -= 0.17f
        }
        assertTrue("báo khi người còn cách $at m", at in 1f..4.5f)
    }

    // Camera 60 hình/giây: bản cũ chỉ nhớ 16 khung cuối nên không bao giờ tính được tốc độ áp sát
    @Test fun closingIsSeenAt60Fps() {
        var worst = 0; var d = 45f; var dets = listOf(car(d))
        repeat(150) { i ->
            d -= 14f / 60f
            if (i % 9 == 0) dets = listOf(car(d))
            pts += 16_667L
            worst = maxOf(worst, HudRenderer.draw(Canvas(bmp), HudRenderer.straightOut(), cam, 1280, dets, pts, warnSpeedKmh = 50f, srcH = 720))
        }
        assertEquals(2, worst)
        assertEquals("ttc", HudRenderer.riskKind)
    }

    // Áp sát càng nhanh càng phải báo sớm
    @Test fun fasterClosingWarnsEarlier() {
        fun warnAt(v: Float): Float {
            HudRenderer.resetRisk(); var d = 55f
            while (d > 3f) { if (frame(listOf(car(d)), v * 3.6f) == 2) return (d - 1.5f) / v; d -= v * 0.1f }
            return 0f
        }
        val slow = warnAt(5f); val fast = warnAt(18f)
        assertTrue("$slow", slow in 1.6f..2.2f)
        assertTrue("$fast", fast in 2.4f..3.4f)
    }

    @Test fun commaGuessingAloneDoesNotWarn() {
        for (d in listOf(60f, 40f, 18f, 33f, 12f, 25f, 9f, 40f, 22f, 7f, 30f, 14f)) assertEquals(0, frame(emptyList(), 40f, out = lead(d)))
    }

    private fun lamp(d: Float, light: Int) = Detection(9, 0.6f, 640f - f * 0.2f / d, 360f - f * 3.4f / d, 640f + f * 0.2f / d, 360f - f * 2.5f / d, 5, light = light)

    @Test fun redLightAheadIsMentionedOnlyWhenNotSlowing() {
        var d = 60f; var kind = ""
        while (d > 12f) { if (frame(listOf(lamp(d, 1)), 50f) == 1) kind = HudRenderer.riskKind; d -= 1.4f }
        assertEquals("red", kind)
        assertEquals(91, HudRenderer.seenSign())
        HudRenderer.resetRisk(); d = 60f
        while (d > 12f) { assertEquals(0, frame(listOf(lamp(d, 3)), 50f)); d -= 1.4f }       // đèn xanh
        HudRenderer.resetRisk(); d = 75f; var v = 14f
        while (v > 1f) { assertEquals(0, frame(listOf(lamp(d, 1)), v * 3.6f)); d -= v * 0.1f; v -= 0.2f }     // đang phanh chờ đèn
    }

    @Test fun lightColorIsReadFromThePicture() {
        val w = 64; val h = 64
        fun shot(row: Int, r: Float, g: Float, b: Float, all: Boolean = false): Int {
            val a = FloatArray(3 * w * h) { 0.12f }
            for (y in 0 until 24) for (x in 0 until 9) if (all || (y / 8 == row && x in 3..5 && y % 8 in 2..5)) {
                val i = (y + 10) * w + x + 20; a[i] = r; a[w * h + i] = g; a[2 * w * h + i] = b
            }
            return lightColor(java.nio.FloatBuffer.wrap(a), w, h, 20f, 10f, 29f, 34f)
        }
        assertEquals(1, shot(0, 0.95f, 0.2f, 0.2f))
        assertEquals(2, shot(1, 0.95f, 0.75f, 0.1f))
        assertEquals(3, shot(2, 0.2f, 0.9f, 0.7f))
        assertEquals(0, shot(0, 0.12f, 0.12f, 0.12f))                  // đèn tắt / quay lưng
        assertEquals(0, shot(0, 0.95f, 0.8f, 0.1f, all = true))       // biển vàng
    }

    @Test fun trackerFollowsSmallLightAndKeepsCarName() {
        val t = DetTracker(); var last: List<Detection> = emptyList()
        repeat(4) { last = t.update(listOf(Detection(9, 0.6f, 600f + it * 9f, 200f, 606f + it * 9f, 216f, light = 1)), it * 200_000L) }
        assertEquals(1, last.size); assertEquals(1, last[0].light)
        val c = DetTracker(); var id = -1
        listOf(2, 2, 7, 2, 7, 2).forEachIndexed { i, cls ->
            val d = c.update(listOf(Detection(cls, 0.8f, 500f, 300f, 600f, 380f)), i * 200_000L).single()
            if (id < 0) id = d.id
            assertEquals(id, d.id); assertEquals(2, d.cls)
        }
    }

    @Test fun highwayUsesLegalGap() {
        assertEquals(0f, HudRenderer.highwayGap(50f, false), 0f)
        assertEquals(55f, HudRenderer.highwayGap(80f, false), 0f)
        assertEquals(100f, HudRenderer.highwayGap(110f, false), 0f)
        repeat(12) { frame(listOf(car(45f)), 80f, HudRenderer.MODE_HIGHWAY) }
        assertEquals(1, HudRenderer.leadLevel)
    }

    @Test fun cameraFailureReasonMatchesTheNetwork() {
        val cam = "192.168.0.1"
        fun why(ips: List<String>, vararg m: String) = DashcamWifi.whyUnreachable(cam, ips, m.map { java.io.IOException(it) })
        assertTrue(why(emptyList(), "timeout").contains("chưa vào Wi-Fi"))
        assertTrue(why(listOf("192.168.1.20"), "timeout").contains("không phải của camera"))
        assertTrue(why(listOf("192.168.0.20"), "connect failed: EPERM (Operation not permitted)").contains("chặn"))
        assertTrue(why(listOf("192.168.0.20"), "failed: ECONNREFUSED (Connection refused)").contains("chưa mở hình"))
        assertTrue(why(listOf("192.168.0.20"), "timeout").contains("không trả lời"))
    }

    @Test fun trackerNeedsTwoHitsForWeakBoxAndKeepsId() {
        val t = DetTracker()
        fun weak(x: Float) = listOf(Detection(2, 0.42f, x, 100f, x + 100f, 180f))
        assertTrue(t.update(weak(100f), 0L).isEmpty())
        val a = t.update(weak(110f), 100_000L)
        assertEquals(1, a.size)
        assertEquals(a[0].id, t.update(weak(120f), 200_000L)[0].id)
        assertTrue(a[0].vx > 0f)
        repeat(3) { t.update(emptyList(), 300_000L + it * 100_000L) }
        assertTrue(t.update(emptyList(), 700_000L).isEmpty())
    }

    // Cam 70mai trên xe thật ngước khoảng 12 độ: chân trời nằm ở 65% khung. Xe cao 1,58 m, máy cao 1,22 m.
    private val fish = Cam(561f, 640f, 0.655f * 720f, 1f, true, 1280, 720)
    private fun fishCar(d: Float, off: Float, id: Int, cls: Int = 2): Detection {
        val p = FloatArray(2); val q = FloatArray(2)
        fish.toPixel(d, off - 0.9f, 1.22f, p); fish.toPixel(d, off + 0.9f, 1.22f - 1.58f, q)
        return Detection(cls, 0.9f, p[0], q[1], q[0], p[1], id, 0f, 0f)
    }

    @Test fun parkedCarsGiveTheHorizon() {
        val c = CarHorizon()
        var g: CarHorizon.Guess? = null
        for (i in 0 until 60) { g = c.feed(listOf(fishCar(9f, -2.5f, 1), fishCar(14f, 1f, 2), fishCar(18f, 4f, 3)), 1280, 720, 700f, 1.22f); if (g != null) break }
        assertEquals(0.655f, g!!.row / 720f, 0.015f)
        assertEquals(3, g.cars)
        c.reset()
        for (i in 0 until 60) assertEquals("xe máy không dùng để đo", null, c.feed(listOf(fishCar(9f, 0f, 1, cls = 3)), 1280, 720, 700f, 1.22f))
    }

    @Test fun fisheyePointsComeBack() {
        val p = FloatArray(2)
        for (d in listOf(4f, 10f, 40f)) for (y in listOf(-3f, 0f, 2f)) {
            fish.toPixel(d, y, 1.22f, p)
            val r = fish.ray(p[0], p[1])
            assertEquals(d, 1.22f / r[1], d * 0.01f); assertEquals(y, r[0] * d, 0.05f)
        }
        fish.toPixel(1f, 0f, 0f, p)
        assertEquals(640f, p[0], 0.1f); assertEquals(0.655f * 720f, p[1], 0.1f)
    }

    @Test fun fisheyeDistanceIsRight() {
        for (d in listOf(8f, 15f, 30f)) {
            HudRenderer.resetRisk(); pts += 1_000_000L
            HudRenderer.draw(Canvas(bmp), HudRenderer.straightOut(), fish, 1280, listOf(fishCar(d, 0f, 1)), pts, warnSpeedKmh = 0f, srcH = 720, roadMode = HudRenderer.MODE_CITY)
            assertEquals(d, HudRenderer.leadM, d * 0.08f)
        }
    }

    // Ảnh vào comma.ai phải được nắn: điểm giữa ảnh model ở tầm chân trời lấy đúng hàng chân trời của cam
    @Test fun fisheyeWarpLooksAtTheHorizon() {
        val w = 1280; val h = 720
        val y = YuvFrame().apply {
            this.w = w; this.h = h; yRow = w; uvRow = w / 2; uvPix = 1
            yArr = ByteArray(w * h) { (it / w / 3).toByte() }; uArr = ByteArray(w * h / 4); vArr = ByteArray(w * h / 4)
        }
        val out = ByteArray(Preprocess.PLANE * 12)
        YuvWarper().warpFish(y, fish, 455f, 151.8f, out, 0)
        val i = 75 * Preprocess.CW + 64        // hàng 150, gần giữa ảnh
        assertEquals(0.655f * 720 / 3, (out[i].toInt() and 0xFF).toFloat(), 3f)
    }

    // Máy test không có thư viện AI nên cả hai model đều nạp hỏng: app vẫn phải đi tiếp tới bước mở camera.
    private fun runOnce(comma: Boolean): Runner {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("evcarhud", 0).edit()
            .putInt("tidy", 1)      // máy đã cập nhật: cài đặt cũ đã dọn rồi, không dọn nữa
            .putBoolean("commaOn", comma).putInt("camKind", CamKind.WIFI.ordinal).putString("streamUrl", "bad://x").commit()
        val r = Runner(ctx)
        r.startCamera()
        val end = System.currentTimeMillis() + 20_000L
        while (r.running && System.currentTimeMillis() < end) Thread.sleep(20)
        r.stop()
        return r
    }

    @Test fun brokenCommaDoesNotStopTheRun() {
        val r = runOnce(comma = true)
        assertTrue(r.commaError.isNotEmpty())
        assertEquals("", r.commaOnWhat)
        assertTrue("YOLOX phải được thử nạp sau khi comma.ai hỏng", r.yoloError.isNotEmpty())
        assertTrue(r.status, r.status.contains("rtsp://"))
    }

    @Test fun commaOffIsNeverLoaded() {
        val r = runOnce(comma = false)
        assertEquals("", r.commaError)
        assertTrue(r.yoloError.isNotEmpty())
    }
}
