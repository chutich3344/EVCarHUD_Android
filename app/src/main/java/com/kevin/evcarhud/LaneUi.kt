package com.kevin.evcarhud

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Picture
import android.graphics.SurfaceTexture
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

// Tách riêng để chỉ vùng ảnh recompose ở 30 fps, không kéo theo cả cột nút và thanh trượt
@Composable
internal fun FrameView(runner: Runner, modifier: Modifier, scale: ContentScale) {
    runner.frame?.let {
        Image(bitmap = it.asImageBitmap(), contentDescription = null, modifier = modifier, contentScale = scale)
    }
}

// Hình camera điện thoại qua GPU. Camera2 đẩy hình vào SurfaceTexture theo chiều dọc tự nhiên của máy;
// app khoá ngang nên xoay lại ±90° và bù tỉ lệ (khung View đã cùng tỉ lệ với ảnh camera)
@Composable
internal fun CameraTexture(runner: Runner, modifier: Modifier, rotate: Boolean = true) {
    AndroidView(modifier = modifier, factory = { c ->
        TextureView(c).apply {
            fun fix() {
                val vw = width.toFloat()
                val vh = height.toFloat()
                if (vw <= 0f || vh <= 0f) return
                // Webcam USB: thư viện vẽ đúng chiều, khung View đã cùng tỉ lệ ảnh nên không cần biến đổi
                if (!rotate) { setTransform(null); return }
                @Suppress("DEPRECATION")
                // App khoá ngang: máy báo dọc (0) thì coi như ngang chiều thường, giống CameraSource
                val rot = (display?.rotation ?: Surface.ROTATION_90).let { if (it == Surface.ROTATION_0) Surface.ROTATION_90 else it }
                val m = Matrix()
                val cx = vw / 2f
                val cy = vh / 2f
                if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                    m.setScale(vh / vw, vw / vh, cx, cy)
                    m.postRotate(90f * (rot - 2), cx, cy)
                } else if (rot == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
                setTransform(m)
            }
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { fix(); runner.onPreviewTexture(st) }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { fix() }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { runner.onPreviewTexture(null); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    })
}

// Lớp phủ HUD: phát lại Picture của khung mới nhất trên canvas phần cứng (GPU)
internal class HudOverlayView(c: Context) : View(c) {
    @Volatile private var pic: Picture? = null
    fun show(p: Picture?) { pic = p; postInvalidateOnAnimation() }
    override fun onDraw(canvas: Canvas) {
        val p = pic ?: return
        val s = width / DW.toFloat()
        canvas.save()
        canvas.scale(s, s)
        canvas.drawPicture(p)
        canvas.restore()
    }
}

@Composable
internal fun HudOverlay(runner: Runner, modifier: Modifier) {
    val ctx = LocalContext.current
    val v = remember { HudOverlayView(ctx) }
    DisposableEffect(v) {
        runner.hudSink = v::show
        onDispose { if (runner.hudSink != null) runner.hudSink = null }
    }
    AndroidView(factory = { v }, modifier = modifier)
}

// Tên file hiển thị của video đã chọn (để hỏi xác nhận)
internal fun displayName(ctx: Context, uri: Uri): String = try {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "video"
} catch (_: Throwable) { uri.lastPathSegment ?: "video" }
