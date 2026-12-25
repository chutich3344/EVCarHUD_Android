package com.kevin.evcarhud

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontFamily
import java.util.Calendar
import java.util.GregorianCalendar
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
        override fun pickVideo() {}
        override fun wifiNear() = listOf("70mai_A810")
        override fun wifiJoin(ssid: String, pass: String, done: (Boolean) -> Unit) = done(false)
        override fun wifiProbe(say: (String) -> Unit, done: (String?) -> Unit) = done(null)
        override fun wifiCancel() {}
        var copies = 0
        override fun copyCamLog() { copies++ }
        override fun shareThermal() = false
        override fun measured() = 5f
        override fun events() = listOf(EventView("a", "Xe cắt đầu", "Hôm nay 18:12", "", "Cách 6 m", null))
        override fun thumb(e: EventView): ImageBitmap? = null
        override fun shots(e: EventView) = emptyList<ImageBitmap>()
        override fun mark(e: EventView, ok: Boolean?) {}
    }

    private fun open(first: Boolean = false): Pair<Runner, Host> {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("evcarhud", 0).edit().clear().putBoolean("boxOn", false).commit()
        val r = Runner(ctx); val h = Host(first)
        ui.setContent { LaneApp(r, h, FontFamily.Default, null, {}, splash = false) { m -> Box(m) } }
        return r to h
    }

    @Test fun cameraErrorSaysWhyAndCopiesLog() {
        val (r, h) = open()
        r.camKind = CamKind.WIFI; r.status = "Lỗi: Điện thoại chưa vào Wi-Fi của camera. | mở lại camera sau 2 s"; r.running = true
        ui.waitForIdle()
        ui.onNodeWithText("Điện thoại chưa vào Wi-Fi của camera. LANE đang tự thử lại.").assertIsDisplayed()
        ui.onNodeWithText("Sao chép nhật ký").performClick()
        ui.waitForIdle()
        assertEquals(1, h.copies)
        ui.onNodeWithText("Đã sao chép").assertIsDisplayed()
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
        ui.onNodeWithText("Nâng cao").performClick()
        ui.onNodeWithText("Nhật ký, thử máy").performClick()
        ui.onNodeWithText("Xem lại cảnh báo").performClick()
        ui.waitUntil(5000) { try { ui.onNodeWithText("Xe cắt đầu").assertExists(); true } catch (_: AssertionError) { false } }
        ui.onNodeWithText("Xe cắt đầu").performClick()
        ui.onNodeWithText("Báo đúng").assertIsDisplayed()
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
        assertEquals("Xe cắt đầu", eventName("Mức 2 · xe cắt đầu bên trái · Xe máy · 6 m · 30 km/h"))
        assertEquals("Người phía trước", eventName("Mức 2 · TTC · Người · 9 m · 30 km/h"))
        val now = GregorianCalendar(2026, Calendar.DECEMBER, 24, 20, 0)
        assertEquals("Hôm nay 18:12", whenText("20261224_181200", now))
        assertEquals("Hôm qua 21:05", whenText("20261223_210500", now))
        assertEquals("20/12 08:31", whenText("20261220_083100", now))
    }

    @Test fun autoFitNeedsHorizonOnlyWhenCommaRuns() {
        assertFalse(FitView(lanes = true, hor = 0.5f, hood = 1f).done)
        assertTrue(FitView(lanes = true, hor = 1f, hood = 1f).done)
        assertTrue(FitView(hood = 1f, comma = false).done)
    }
}
