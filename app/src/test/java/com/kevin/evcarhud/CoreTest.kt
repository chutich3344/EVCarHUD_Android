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
        val v = -f * 2f / 6f      // chạy ngang 2 m/s vào làn mình, từ bên phải
        val lv = frame(listOf(car(6f, off = 1.7f, cls = 3, width = 0.75f, vx = v)), 30f)
        assertEquals(2, lv)
        assertEquals("cutin", HudRenderer.riskKind)
        assertFalse(HudRenderer.cutInLeft)
    }

    @Test fun highwayUsesLegalGap() {
        assertEquals(0f, HudRenderer.highwayGap(50f, false), 0f)
        assertEquals(55f, HudRenderer.highwayGap(80f, false), 0f)
        assertEquals(100f, HudRenderer.highwayGap(110f, false), 0f)
        repeat(12) { frame(listOf(car(45f)), 80f, HudRenderer.MODE_HIGHWAY) }
        assertEquals(1, HudRenderer.leadLevel)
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

    // Máy test không có thư viện AI nên cả hai model đều nạp hỏng: app vẫn phải đi tiếp tới bước mở camera.
    private fun runOnce(comma: Boolean): Runner {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("evcarhud", 0).edit()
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
