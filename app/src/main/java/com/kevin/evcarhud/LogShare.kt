package com.kevin.evcarhud

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// Gom mọi nhật ký vào một tệp zip rồi mở thẳng màn "Lưu vào Drive" của Google Drive.
// Máy đang ở Wi‑Fi cam (không có Internet) thì Drive tự tải lên khi có mạng lại.
object LogShare {
    private const val DRIVE = "com.google.android.apps.docs"

    // Gọi ngoài luồng giao diện. [head] là phần tóm tắt máy, mạng, trạng thái lúc bấm.
    fun zip(ctx: Context, head: String): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        fun newest(dir: File, n: Int, ok: (File) -> Boolean) = dir.listFiles()?.filter(ok)?.sortedByDescending { it.name }?.take(n) ?: emptyList()
        val files = ArrayList<Pair<String, File>>()
        for (n in listOf("camlog.txt", "camlog.txt.cu")) File(ctx.filesDir, n).takeIf { it.exists() }?.let { files += n to it }
        newest(File(base, "thermal"), 5) { it.extension == "csv" }.forEach { files += "nhiet/${it.name}" to it }
        val alerts = File(base, "alerts")
        newest(alerts, 7) { it.extension == "csv" }.forEach { files += "canh-bao/${it.name}" to it }
        newest(File(alerts, "clips"), 20) { it.isDirectory }.forEach { d -> d.listFiles()?.sortedBy { it.name }?.forEach { files += "canh-bao/anh/${d.name}/${it.name}" to it } }

        val dir = File(ctx.cacheDir, "nhat-ky").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "LANE-nhat-ky-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".zip")
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            z.putNextEntry(ZipEntry("tom-tat.txt"))
            z.write(head.toByteArray())
            z.closeEntry()
            for ((name, f) in files) {
                z.putNextEntry(ZipEntry(name))
                // Tệp đang ghi dở hoặc vừa bị dọn: lấy được bao nhiêu thì lấy
                try { f.inputStream().use { it.copyTo(z) } } catch (_: java.io.FileNotFoundException) {}
                z.closeEntry()
            }
        }
        return out
    }

    // Có Google Drive thì vào thẳng Drive, không có thì để người dùng chọn app khác
    fun send(ctx: Context, f: File): Boolean {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, f.name)
            clipData = ClipData.newRawUri(f.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try { ctx.startActivity(Intent(i).setPackage(DRIVE)); true }
        catch (_: ActivityNotFoundException) {
            try { ctx.startActivity(Intent.createChooser(i, "Gửi nhật ký").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: ActivityNotFoundException) { false }
        }
    }
}
