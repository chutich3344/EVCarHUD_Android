package com.kevin.evcarhud

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Bấm thử giao diện mới: các màn mở được, bấm vào thì cài đặt thật đổi theo
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w880dp-h400dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LaneUiTest {
    @get:Rule val ui = createComposeRule()

    private class Host(first: Boolean) : LaneHost {
        var starts = 0
        var blocked by mutableStateOf(false)
        override val lanBlocked get() = blocked
        override fun fixLan() { blocked = false }
        override val version = "test"
        override var helloDone = !first
        override val camPass = "12345678"
        override val lastCam: String? = null
        override fun askPermission(done: (Boolean) -> Unit) = done(true)
        override fun startCamera() { starts++ }
        override fun wifiNear() = listOf("70mai_A810")
        override fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit) = done(false)
        override fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit) = done(null)
        override fun wifiCancel() {}
        var logs = 0
        override fun sendLog() { logs++ }
        var ready = false
        override fun camReady() = ready
        override fun measured() = 5f
        var hogs by mutableStateOf(false)
        var split = true
        var wifi = 0
        override val camHogsWifi get() = hogs
        override val canSplitWifi get() = split
        override fun openWifi() { wifi++ }
    }

    private fun open(first: Boolean = false): Pair<Runner, Host> {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("evcarhud", 0).edit().clear().putBoolean("boxOn", false).commit()
        val r = Runner(ctx); val h = Host(first)
        ui.setContent { LaneApp(r, h, FontFamily.Default, splash = false) { m -> Box(m) } }
        return r to h
    }

    @Test fun cameraErrorSaysWhyAndSendsLog() {
        val (r, h) = open()
        r.camKind = CamKind.WIFI; r.status = "Lỗi: Điện thoại chưa vào Wi-Fi của camera. | mở lại camera sau 2 s"; r.running = true
        ui.waitForIdle()
        ui.onNodeWithText("Điện thoại chưa vào Wi-Fi của camera. LANE đang tự thử lại.").assertIsDisplayed()
        ui.onNodeWithText("Gửi nhật ký").performClick()
        assertEquals(1, h.logs)
    }

    @Test fun blockedLocalNetworkIsExplained() {
        val (r, h) = open()
        r.camKind = CamKind.WIFI; h.blocked = true; r.running = true
        ui.waitForIdle()
        ui.onNodeWithText("Chưa được vào Wi-Fi camera").assertIsDisplayed()
        ui.onNodeWithText("Cho phép").performClick()
        ui.waitForIdle()
        assertFalse(h.blocked)
        ui.onNodeWithText("Đang mở camera").assertIsDisplayed()
    }

    // Căn của camera điện thoại không được dính sang cam hành trình
    @Test fun eachCameraKeepsItsOwnLines() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("evcarhud", 0).edit().clear().putFloat("horizon", 0.42f).putFloat("camH", 1.4f).putFloat("hoodCut", 0.2f).commit()
        val r = Runner(ctx)
        assertEquals(CamKind.PHONE, r.camKind)
        assertEquals(0.42f, r.horizon, 0f)
        r.selectCamKind(CamKind.WIFI)
        assertEquals("cam 70mai khởi đầu ở số app cũ đo được", 0.671f, r.horizon, 0.001f); assertEquals(1.22f, r.camH, 0f); assertEquals(1.22f, HudRenderer.camH, 0f)
        r.horizon = 0.66f; r.horizonByHand()
        r.selectCamKind(CamKind.PHONE)
        assertEquals(0.42f, r.horizon, 0f); assertEquals(1.4f, r.camH, 0f); assertEquals(0.2f, r.hoodCut, 0f)
        r.selectCamKind(CamKind.WIFI)
        assertEquals(0.66f, r.horizon, 0f)
        assertEquals(0.66f, Runner(ctx).horizon, 0f)
    }

    // Bản 2.0.38 khởi đầu ở giữa khung: cập nhật xong phải về số đúng, trừ số người lái đã kéo tay
    @Test fun wrongStartOf70maiIsReplacedOnce() {
        val ctx = RuntimeEnvironment.getApplication(); val p = ctx.getSharedPreferences("evcarhud", 0)
        fun open(by: Int) = Runner(ctx.also { p.edit().clear().putInt("tidy", 1).putInt("camKind", CamKind.WIFI.ordinal).putString("streamUrl", "rtsp://192.168.0.1:554/livestream/12")
            .putFloat("horizon_WIFI", 0.5f).putInt("calBy_WIFI", by).commit() })
        assertEquals(0.671f, open(0).horizon, 0.001f)
        assertEquals(0.671f, open(1).horizon, 0.001f)
        assertEquals(0.5f, open(2).horizon, 0f)
        p.edit().putInt("calBy_WIFI", 1).putFloat("horizon_WIFI", 0.65f).commit()
        assertEquals("đo sau này thì giữ", 0.65f, Runner(ctx).horizon, 0f)
    }

    @Test fun settingsChangeTheRealValues() {
        val (r, h) = open()
        ui.onNodeWithText("Camera đang dừng").assertIsDisplayed()
        ui.onNodeWithText("Chạy camera").performClick()
        assertEquals(1, h.starts)
        ui.onNodeWithContentDescription("Mở cài đặt").performClick()
        ui.onNodeWithText("Tắt").performClick()
        ui.onNodeWithText("Cao tốc").performClick()
        ui.waitForIdle()
        assertTrue(r.mute)
        assertEquals(HudRenderer.MODE_HIGHWAY, r.roadMode)
        assertTrue("phải nhớ cho lần mở sau", Runner(RuntimeEnvironment.getApplication()).mute)
        ui.onNodeWithText("Nâng cao").assertDoesNotExist()
        ui.onNodeWithText("Gửi nhật ký").performClick()
        assertEquals(1, h.logs)
        ui.mainClock.autoAdvance = false        // màn căn vạch chuyển động liên tục nên không bao giờ "đứng yên"
        ui.onNodeWithText("Căn camera").performClick()
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText("Số mét sai?").performClick()
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText("Xe trước cách bao nhiêu mét?").assertIsDisplayed()
    }

    @Test fun knownDashcamOpensInOneTap() {
        val (r, h) = open()
        h.ready = true
        ui.onNodeWithContentDescription("Mở cài đặt").performClick()
        ui.onNodeWithText("Cam hành trình").performClick()
        ui.waitForIdle()
        assertEquals(CamKind.WIFI, r.camKind)
        assertEquals(1, h.starts)
        ui.onNodeWithText("Chọn camera").assertDoesNotExist()
        ui.mainClock.advanceTimeBy(3000)
        ui.onNodeWithText("Cam hành trình").performClick()      // bấm lần nữa: chọn cam khác
        ui.mainClock.advanceTimeBy(2000)
        ui.onNodeWithText("Chọn camera").assertIsDisplayed()
    }

    // Máy đã tắt comma.ai ở bản cũ: nút không còn nữa nên phải trở về mặc định, số đã căn thì giữ
    @Test fun removedSettingsReturnToDefault() {
        val ctx = RuntimeEnvironment.getApplication()
        val p = ctx.getSharedPreferences("evcarhud", 0)
        p.edit().clear().putBoolean("commaOn", false).putBoolean("reflect", true).putFloat("camH", 1.5f).putFloat("horizon", 0.47f).commit()
        val r = Runner(ctx)
        assertTrue(r.commaOn); assertFalse(r.reflect)
        assertEquals(1.5f, r.camH, 0f); assertEquals(0.47f, r.horizon, 0f)
        r.hoodAuto = false; r.savePrefs()
        assertFalse("chỉ dọn một lần", Runner(ctx).hoodAuto)
    }

    @Test fun logZipHasSummaryAndCameraLog() {
        val ctx = RuntimeEnvironment.getApplication()
        java.io.File(ctx.filesDir, "camlog.txt").writeText("cam 70mai")
        java.io.File(ctx.getExternalFilesDir(null), "alerts/clips/20261225_200000").apply { mkdirs() }.resolve("info.txt").writeText("x")
        val z = java.util.zip.ZipFile(LogShare.zip(ctx, "LANE thử"))
        assertEquals(setOf("tom-tat.txt", "camlog.txt", "canh-bao/anh/20261225_200000/info.txt"), z.entries().toList().map { it.name }.toSet())
        assertEquals("LANE thử", z.getInputStream(z.getEntry("tom-tat.txt")).reader().readText())
        assertTrue(LogShare.send(ctx, java.io.File(z.name)))
        val sent = org.robolectric.Shadows.shadowOf(ctx).nextStartedActivity
        assertEquals("com.google.android.apps.docs", sent.`package`)
    }

    @Test fun firstRunEndsInTheDrivingScreen() {
        val (_, h) = open(first = true)
        ui.onNodeWithText("Cho phép các quyền").performClick()
        ui.onNodeWithText("Tiếp tục").performClick()
        ui.onNodeWithText("Để sau").performClick()
        ui.waitForIdle()
        assertTrue(h.helloDone)
        assertEquals(1, h.starts)
    }

    @Test fun stoppingAutoFitRestoresOldLines() {
        val r = Runner(RuntimeEnvironment.getApplication())
        r.horizon = 0.5f; r.hoodCut = 0.2f; r.hoodAuto = false
        r.startFit()
        assertFalse(r.fit!!.done)
        r.horizon = 0.7f; r.hoodCut = 0.3f
        r.stopFit(undo = true)
        assertEquals(0.5f, r.horizon, 0f); assertEquals(0.2f, r.hoodCut, 0f)
        assertFalse(r.hoodAuto)
        assertEquals(null, r.fit)
    }

    @Test fun wordsAreClear() {
        assertEquals(Triple("Phanh!", "Xe cắt đầu bên phải", "moto"), alertText("cutin", 2, 3, false))
        assertEquals("Giữ khoảng cách", alertText("ttc", 1, 2, false).first)
        assertEquals("man", alertText("near", 2, 0, false).third)
    }

    @Test fun autoFitNeedsHorizonOnlyWhenCommaRuns() {
        assertFalse(FitView(lanes = true, hor = 0.5f, hood = 1f).done)
        assertTrue(FitView(lanes = true, hor = 1f, hood = 1f).done)
        assertTrue(FitView(hood = 1f, comma = false).done)
    }
}
