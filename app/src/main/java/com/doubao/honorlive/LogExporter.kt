package com.doubao.honorlive

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class LogExportResult(
    val ok: Boolean,
    val message: String,
    val uri: Uri? = null,
)

/**
 * SystemUI（LSPosed 钩子进程）通过 ContentProvider.call 投递诊断日志快照，
 * App 进程的导出页轮询读取后写入 Download/HonorLockLive 并调起系统分享。
 */
internal object LogExportBus {
    @Volatile var snapshot: String? = null
        private set
    @Volatile var stamp: Long = 0L
        private set

    fun reset() {
        snapshot = null
        stamp = 0L
    }

    fun deliver(text: String, at: Long) {
        if (text.isBlank()) return
        snapshot = text
        stamp = if (at > 0L) at else System.currentTimeMillis()
    }

    fun await(after: Long, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val current = snapshot
            if (current != null && stamp >= after - 1000L) return current
            try {
                Thread.sleep(70L)
            } catch (_: InterruptedException) {
                break
            }
        }
        val current = snapshot
        return if (current != null && stamp >= after - 1000L) current else null
    }
}

internal object LogExporter {
    fun export(context: Context): LogExportResult {
        LogExportBus.reset()
        val requestAt = System.currentTimeMillis()
        try {
            context.sendBroadcast(Intent(Config.ACTION_EXPORT_LOG_REQUEST))
        } catch (t: Throwable) {
            return LogExportResult(false, "发送日志请求失败：${t.message ?: t.javaClass.simpleName}")
        }

        var text = LogExportBus.await(requestAt, 2200L)
        if (text.isNullOrBlank()) {
            // 兜底：模块尚未挂接 SystemUI 时尝试直接读取日志文件（受存储策略限制时可能不可读）
            text = readFallbackSnapshot()
        }
        if (text.isNullOrBlank()) {
            return LogExportResult(false, "未收到日志：请确认模块已启用并已重启手机后重试")
        }

        val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
        val fileName = "lockisland-log-${formatter.format(Date())}.txt"
        val uri = writeToDownloads(context, fileName, text)
            ?: return LogExportResult(false, "写入 Download/HonorLockLive 失败，请检查存储空间后重试")
        return LogExportResult(true, "已导出：Download/${Config.REL_DIR.removePrefix("Download/")}/$fileName", uri)
    }

    fun share(context: Context, result: LogExportResult) {
        val uri = result.uri ?: return
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "荣耀锁屏实况窗日志")
                clipData = ClipData.newUri(context.contentResolver, "荣耀锁屏实况窗日志", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "分享日志").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(chooser)
        } catch (_: Throwable) {
        }
    }

    private fun writeToDownloads(context: Context, fileName: String, text: String): Uri? {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.RELATIVE_PATH, Config.REL_DIR + "/")
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        var uri: Uri? = null
        try {
            uri = resolver.insert(collection, values)
            if (uri != null) {
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("openOutputStream returned null")
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                return uri
            }
        } catch (_: Throwable) {
            if (uri != null) {
                try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun readFallbackSnapshot(): String? {
        val logFile = File("/sdcard/Download/lockisland_probe.log")
        val body = try {
            if (logFile.exists() && logFile.canRead()) logFile.readText() else ""
        } catch (_: Throwable) {
            ""
        }
        if (body.isBlank()) return null
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        return buildString {
            append("荣耀锁屏实况窗 · 诊断日志\n")
            append("导出时间: ").append(now).append('\n')
            append("模块版本: v").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("\n===== 运行日志 (Download/lockisland_probe.log) =====\n")
            append(body)
            if (!body.endsWith("\n")) append('\n')
        }
    }
}