package com.doubao.honorlive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import java.io.File
import java.lang.reflect.Method
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** v1.3.97 热点/网络共享通知解析与本次共享统计（方案 A · 信息仪表 + 实时迷你波形） */
internal data class HotspotSnapshot(
    val key: String,
    val totalBytes: Long?,
    val sharedNum: String,
    val sharedUnit: String,
    val deviceLabel: String,
)

internal data class HotspotUiState(
    val sharedNum: String,
    val sharedUnit: String,
    val speedNum: String,
    val speedUnit: String,
    val durationSec: Long,
    val deviceLabel: String,
    val samples: List<Float>,
    val peakBps: Float,
)

internal object HotspotSupport {
    private val byteRe = Regex("""(?i)(\d+(?:[.,]\d+)?)\s*(TB|GB|MB|KB|B)\b""")
    private val deviceRe = Regex("""(?i)(\d+)\s*(?:台|device)""")

    private data class Track(
        var startedAt: Long,
        var lastSeenAt: Long,
        var lastBytes: Long? = null,
        var lastBytesAt: Long = 0L,
        var lastTrafficAt: Long = 0L,
        var lastDecayAt: Long = 0L,
        var speedBps: Float = 0f,
        var peakBps: Float = 1024f,
        var lastHistoryAt: Long = 0L,
        // 内核/系统 tether 字节计数器（精确到字节，实时速率主数据源）
        var liveSource: String? = null,
        var liveDetail: String? = null,
        var lastLiveBytes: Long? = null,
        var lastLiveAt: Long = 0L,
        var liveLogged: Boolean = false,
        val history: ArrayDeque<Float> = ArrayDeque(),
    )

    private const val HISTORY_CAP = 26
    private const val RESET_GAP_MS = 15_000L
    private const val IDLE_DECAY_MS = 1_700L
    private const val LIVE_FLOOR_BPS = 4096f      // 过滤 AP 接口自身广播/管理帧底噪（空闲实测约 1~3KB/s）
    private const val LIVE_MAX_BPS = 100f * 1024f * 1024f
    private val tracks = HashMap<String, Track>()

    private val procNetDev = File("/proc/net/dev")
    private val wsRe = Regex("""\s+""")
    // 手机热点在 ANET 下通常是 wlan2/softap0/ap0 等独立 AP 接口（wlan0 是 station，不能混入）
    private val apIfaceRe = Regex("""^(wlan[1-9]\d*|swlan\d+|softap\d+|ap\d+|ap_br_wlan\d+|ap_br_softap\d+|wifi_ap\d*)$""")
    private var pickedIface: String? = null
    private var ifacePickedAt: Long = 0L
    private var tetherMethodsTried = false
    private var tetherRxMethod: Method? = null
    private var tetherTxMethod: Method? = null

    fun read(card: IslandCard): HotspotSnapshot {
        val n = try { card.notif?.sbn?.notification } catch (_: Throwable) { null }
        val extras = try { n?.extras } catch (_: Throwable) { null }
        val key = card.notif?.sbn?.key ?: card.id
        val title = try {
            extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
        } catch (_: Throwable) { null }?.trim().orEmpty().ifEmpty { card.title.trim() }
        val big = try {
            extras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
        } catch (_: Throwable) { null }?.trim().orEmpty()
        val text = try {
            extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        } catch (_: Throwable) { null }?.trim().orEmpty()
        val bytes = parseBytes(big) ?: parseBytes(text) ?: parseBytes(card.subtitle)
        val (num, unit) = if (bytes != null) formatBytes(bytes) else Pair("0", "KB")
        val count = deviceRe.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val deviceLabel = when {
            count != null -> "已连接 $count 台设备"
            title.contains("设备") -> "已连接 $title"
            title.isNotEmpty() && title != "热点网络共享" && title != "个人热点" -> "已连接 $title"
            else -> "已连接设备"
        }
        return HotspotSnapshot(
            key = key,
            totalBytes = bytes,
            sharedNum = num,
            sharedUnit = unit,
            deviceLabel = deviceLabel,
        )
    }

    private fun parseBytes(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val m = byteRe.find(s) ?: return null
        val num = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val mult = when (m.groupValues[2].uppercase(Locale.US)) {
            "TB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "MB" -> 1024.0 * 1024.0
            "KB" -> 1024.0
            else -> 1.0
        }
        return (num * mult).toLong().coerceAtLeast(0L)
    }

    fun formatBytes(bytes: Long): Pair<String, String> {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> fmt(b / (1024.0 * 1024.0 * 1024.0)) to "GB"
            b >= 1024L * 1024L -> fmt(b / (1024.0 * 1024.0)) to "MB"
            b >= 1024L -> fmt(b / 1024.0) to "KB"
            else -> b.toString() to "B"
        }
    }

    private fun fmt(v: Double): String = when {
        v >= 100.0 -> String.format(Locale.US, "%.0f", v)
        v >= 10.0 -> String.format(Locale.US, "%.0f", v) .let { if (v - it.toDouble() >= 0.5) String.format(Locale.US, "%.1f", v) else it }
        else -> String.format(Locale.US, "%.1f", v).removeSuffix(".0")
    }

    fun formatDuration(sec: Long): String {
        val t = sec.coerceAtLeast(0L)
        val h = t / 3600L
        val m = (t % 3600L) / 60L
        val s = t % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun formatSpeed(bps: Float): Pair<String, String> {
        val v = if (bps.isFinite() && bps > 0f) bps else 0f
        return when {
            v >= 1024f * 1024f -> fmt((v / (1024f * 1024f)).toDouble()) to "MB/s"
            v >= 1024f -> {
                val kb = v / 1024f
                val s = if (kb < 10f) String.format(Locale.US, "%.1f", kb).removeSuffix(".0") else String.format(Locale.US, "%.0f", kb)
                s to "KB/s"
            }
            v <= 1f -> "0" to "KB/s"
            else -> String.format(Locale.US, "%.1f", v / 1024f).removeSuffix(".0").ifEmpty { "0" } to "KB/s"
        }
    }

    @Synchronized
    fun reset(key: String) {
        tracks.remove(key)
        pickedIface = null
        ifacePickedAt = 0L
    }

    /** 读取热点 AP 接口的原始字节计数（rx+tx），来自 /proc/net/dev；失败返回 null */
    private fun readProcNetDev(): Map<String, LongArray>? {
        return try {
            val text = procNetDev.readText()
            val out = HashMap<String, LongArray>()
            var lineNo = 0
            for (line in text.lineSequence()) {
                lineNo++
                if (lineNo <= 2) continue
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim()
                val f = line.substring(colon + 1).trim().split(wsRe)
                if (f.size >= 9) {
                    val rx = f[0].toLongOrNull() ?: continue
                    val tx = f[8].toLongOrNull() ?: continue
                    out[name] = longArrayOf(rx, tx)
                }
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    /** 读取 TrafficStats 隐藏 tether 累计字节（SystemUI 具备 DUMP/TETHER_PRIVILEGED 权限） */
    private fun readTetherStats(): Long? {
        return try {
            if (!tetherMethodsTried) {
                tetherMethodsTried = true
                val cls = Class.forName("android.net.TrafficStats")
                tetherRxMethod = try { cls.getMethod("getTetherRxBytes") } catch (_: Throwable) { null }
                tetherTxMethod = try { cls.getMethod("getTetherTxBytes") } catch (_: Throwable) { null }
            }
            val rxM = tetherRxMethod ?: return null
            val txM = tetherTxMethod ?: return null
            val rx = rxM.invoke(null) as? Long ?: return null
            val tx = txM.invoke(null) as? Long ?: return null
            if (rx < 0L || tx < 0L) return null
            rx + tx
        } catch (_: Throwable) {
            null
        }
    }

    private data class LiveSample(val totalBytes: Long, val source: String, val detail: String)

    /** 实时速率数据源：优先热点 AP 接口 /proc/net/dev 字节计数，其次 TrafficStats tether 累计字节 */
    private fun readLiveSample(now: Long): LiveSample? {
        val dev = readProcNetDev()
        if (dev != null) {
            if (now - ifacePickedAt > 2500L || pickedIface == null || !dev.containsKey(pickedIface)) {
                ifacePickedAt = now
                val keys = dev.keys.filter { apIfaceRe.matches(it) }
                pickedIface = keys.firstOrNull { it == "wlan2" }
                    ?: keys.firstOrNull { !it.startsWith("ap_br_") }
                    ?: keys.firstOrNull()
                    ?: pickedIface?.takeIf { dev.containsKey(it) }
            }
            val name = pickedIface
            if (name != null) {
                val st = dev[name]
                if (st != null) {
                    return LiveSample(st[0] + st[1], "dev:$name", "iface=$name")
                }
            }
        }
        val ts = readTetherStats()
        if (ts != null) return LiveSample(ts, "tether", "trafficstats")
        return null
    }

    @Synchronized
    fun observe(card: IslandCard, now: Long = SystemClock.elapsedRealtime()): HotspotUiState {
        val snap = read(card)
        val key = snap.key
        var tr = tracks[key]
        if (tr == null || now - tr.lastSeenAt > RESET_GAP_MS) {
            tr = Track(startedAt = now, lastSeenAt = now, lastBytesAt = now, lastTrafficAt = now, lastDecayAt = now, lastHistoryAt = now)
            tracks[key] = tr
        }
        tr.lastSeenAt = now

        // 1) 主路径：内核/系统 tether 字节计数（精确到字节，每 tick 更新，不等通知刷新）
        val live = readLiveSample(now)
        var usedLive = false
        if (live != null) {
            if (tr.liveSource != live.source) {
                // 数据源切换或热点接口重建：只重置基线，不制造速率尖峰
                tr.liveSource = live.source
                tr.liveDetail = live.detail
                tr.lastLiveBytes = live.totalBytes
                tr.lastLiveAt = now
                tr.speedBps = 0f
                tr.lastTrafficAt = now
                tr.lastDecayAt = now
            } else {
                val last = tr.lastLiveBytes
                val dtMs = now - tr.lastLiveAt
                if (last == null || live.totalBytes < last) {
                    // 接口/计数器重置（如 Wi-Fi 关闭重开），重新取基线
                    tr.lastLiveBytes = live.totalBytes
                    tr.lastLiveAt = now
                    tr.speedBps = 0f
                    tr.lastTrafficAt = now
                } else if (dtMs >= 180L) {
                    val dt = dtMs / 1000f
                    var inst = ((live.totalBytes - last) / dt).coerceIn(0f, LIVE_MAX_BPS)
                    if (inst < LIVE_FLOOR_BPS) inst = 0f
                    val tau = if (inst > tr.speedBps) 0.50f else 0.28f
                    val alpha = (1.0 - exp(-dt / tau)).toFloat().coerceIn(0.20f, 0.92f)
                    tr.speedBps = if (tr.speedBps <= 1f) inst else tr.speedBps + alpha * (inst - tr.speedBps)
                    if (tr.speedBps < 512f) tr.speedBps = 0f
                    if (inst > 0f) tr.lastTrafficAt = now
                    tr.peakBps = max(tr.peakBps, tr.speedBps)
                    tr.lastLiveBytes = live.totalBytes
                    tr.lastLiveAt = now
                    tr.lastDecayAt = now
                }
            }
            usedLive = true
            if (!tr.liveLogged) {
                tr.liveLogged = true
                LockIslandHook.diag("hs: speed source=${live.source} (${live.detail})")
            }
        }

        // 2) 兜底路径：计数器不可用时才退回通知里的「已共享 X MB」文本差分（精度受通知取整限制）
        if (!usedLive) {
            val bytes = snap.totalBytes
            if (bytes != null) {
                val last = tr.lastBytes
                if (last == null) {
                    tr.lastBytes = bytes
                    tr.lastBytesAt = now
                    tr.lastTrafficAt = now
                } else if (bytes + 1024L < last) {
                    // 共享会话重新开始：重置计时与速率
                    tr.startedAt = now
                    tr.lastBytes = bytes
                    tr.lastBytesAt = now
                    tr.lastTrafficAt = now
                    tr.lastDecayAt = now
                    tr.speedBps = 0f
                    tr.peakBps = 1024f
                    tr.history.clear()
                } else if (bytes > last) {
                    val dt = ((now - tr.lastBytesAt).coerceAtLeast(200L)) / 1000f
                    val inst = ((bytes - last) / dt).coerceIn(1f, LIVE_MAX_BPS)
                    tr.speedBps = if (tr.speedBps <= 1f) inst else tr.speedBps * 0.52f + inst * 0.48f
                    tr.peakBps = max(tr.peakBps, tr.speedBps)
                    tr.lastBytes = bytes
                    tr.lastBytesAt = now
                    tr.lastTrafficAt = now
                    tr.lastDecayAt = now
                }
            }
            // 无流量更新时让速率平滑回落，避免一直停在历史峰值
            val idleFor = now - tr.lastTrafficAt
            if (idleFor > IDLE_DECAY_MS && tr.speedBps > 1f) {
                val dt = ((now - tr.lastDecayAt).coerceAtLeast(0L)) / 1000f
                tr.speedBps *= exp(-dt * 2.6f).toFloat()
                tr.lastDecayAt = now
                if (tr.speedBps < 512f) tr.speedBps = 0f
            } else if (idleFor <= IDLE_DECAY_MS) {
                tr.lastDecayAt = now
            }
        }

        if (now - tr.lastHistoryAt >= 280L) {
            tr.lastHistoryAt = now
            if (tr.history.size >= HISTORY_CAP) tr.history.removeFirst()
            tr.history.addLast(tr.speedBps)
        }
        // 缓慢衰减峰值，让低流量时波形仍能展开细节
        tr.peakBps = max(1024f, tr.peakBps * 0.995f)
        val (spNum, spUnit) = formatSpeed(tr.speedBps)
        val samples = if (tr.history.isEmpty()) listOf(tr.speedBps) else tr.history.toList()
        return HotspotUiState(
            sharedNum = snap.sharedNum,
            sharedUnit = snap.sharedUnit,
            speedNum = spNum,
            speedUnit = spUnit,
            durationSec = ((now - tr.startedAt).coerceAtLeast(0L)) / 1000L,
            deviceLabel = snap.deviceLabel,
            samples = samples,
            peakBps = max(1024f, max(tr.peakBps, tr.speedBps * 1.15f)),
        )
    }
}

/** 热点徽章链环图标（白色描边，叠在蓝色圆角方块上） */
internal class HotspotGlyphDrawable(private var tint: Int = Color.WHITE) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint; style = Paint.Style.FILL }

    fun setTintColor(color: Int) {
        tint = color
        paint.color = color
        fill.color = color
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        paint.strokeWidth = s * 0.085f
        val rw = s * 0.26f
        val rh = s * 0.19f
        canvas.save()
        canvas.rotate(-38f, cx, cy)
        canvas.drawRoundRect(RectF(cx - rw * 1.32f, cy - rh, cx + rw * 0.28f, cy + rh), rh, rh, paint)
        canvas.drawRoundRect(RectF(cx - rw * 0.28f, cy - rh, cx + rw * 1.32f, cy + rh), rh, rh, paint)
        canvas.restore()
        paint.strokeWidth = s * 0.07f
        canvas.drawLine(cx - s * 0.055f, cy + s * 0.045f, cx + s * 0.055f, cy - s * 0.045f, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; fill.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; fill.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 齿轮图标（热点设置按钮） */
internal class GearGlyphDrawable(private var tint: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint; style = Paint.Style.FILL }
    private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint; style = Paint.Style.STROKE }

    fun setTintColor(color: Int) {
        tint = color
        paint.color = color
        hole.color = color
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = min(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val outer = s * 0.40f
        val inner = s * 0.29f
        val teeth = 8
        val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
        val steps = teeth * 4
        for (i in 0 until steps) {
            val angle = (Math.PI * 2.0 * i / steps) - Math.PI / 2.0
            val phase = i % 4
            val r = if (phase == 0 || phase == 1) outer else inner
            val x = cx + (Math.cos(angle) * r).toFloat()
            val y = cy + (Math.sin(angle) * r).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        path.addCircle(cx, cy, s * 0.135f, Path.Direction.CW)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 迷你波形：细白线 sparkline + 末端小白圆点，使用真实速率历史做平滑曲线 */
internal class HotspotSparkView(ctx: Context) : View(ctx) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(52, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private var samples: List<Float> = emptyList()
    private var peak: Float = 1024f
    private var dark = false

    fun setData(values: List<Float>, maxBps: Float, darkTheme: Boolean) {
        samples = values
        peak = max(1024f, maxBps)
        dark = darkTheme
        linePaint.color = if (dark) Color.argb(218, 20, 24, 32) else Color.argb(234, 255, 255, 255)
        glowPaint.color = if (dark) Color.argb(42, 20, 24, 32) else Color.argb(58, 255, 255, 255)
        dotPaint.color = if (dark) Color.rgb(24, 28, 36) else Color.WHITE
        haloPaint.color = if (dark) Color.argb(40, 20, 24, 32) else Color.argb(52, 255, 255, 255)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val d = resources.displayMetrics.density
        val padX = 5f * d
        val padTop = 5f * d
        val padBottom = 5f * d
        val n = samples.size.coerceAtLeast(2)
        val maxV = max(peak, 1f)
        val pts = FloatArray(n * 2)
        for (i in 0 until n) {
            val idx = if (samples.isEmpty()) 0 else min(i, samples.size - 1)
            val v = if (samples.isEmpty()) 0f else samples[idx].coerceAtLeast(0f)
            // sqrt 归一化：让低速率的小幅波动也能在迷你波形里看到起伏
            val norm = sqrt((v / maxV).coerceIn(0f, 1f))
            val x = padX + (w - padX * 2f) * (if (n <= 1) 0f else i.toFloat() / (n - 1).toFloat())
            val usableH = (h - padTop - padBottom).coerceAtLeast(1f)
            val y = h - padBottom - usableH * (0.10f + 0.78f * norm)
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        val path = Path().apply {
            moveTo(pts[0], pts[1])
            for (i in 1 until n) {
                val px = pts[(i - 1) * 2]
                val py = pts[(i - 1) * 2 + 1]
                val x = pts[i * 2]
                val y = pts[i * 2 + 1]
                val mx = (px + x) * 0.5f
                val my = (py + y) * 0.5f
                quadTo(px, py, mx, my)
            }
            val lx = pts[(n - 1) * 2]
            val ly = pts[(n - 1) * 2 + 1]
            lineTo(lx, ly)
        }
        linePaint.strokeWidth = 1.55f * d
        glowPaint.strokeWidth = 5.5f * d
        canvas.drawPath(path, glowPaint)
        canvas.drawPath(path, linePaint)
        val ex = pts[(n - 1) * 2]
        val ey = pts[(n - 1) * 2 + 1]
        canvas.drawCircle(ex, ey, 5.2f * d, haloPaint)
        canvas.drawCircle(ex, ey, 2.25f * d, dotPaint)
    }
}