package com.doubao.honorlive

import android.app.Notification
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// ---------------------------------------------------------------------------
// 外部实况通道：与华为「锁屏沉浸实况窗」一致的 主进程 → 公共事件 → 锁屏实况 数据流。
// 华为侧由 LiveView Kit 的公共事件 'live_view_lock_screen' 传递数据；荣耀无公开系统 API，
// 这里用 Download/HonorLockLive/feed.json 作为跨进程事实通道（SystemUI 侧直接文件读，
// 与 HonorLockIsland 的 stamp.txt 同一条已实证路径），配套广播入口：
//   adb shell am broadcast -a com.doubao.honorlive.action.PUSH --es json '{...}'
//   adb shell am broadcast -a com.doubao.honorlive.action.STOP
// feed 自带 timestamp / ttlMs：超时即视为实况结束，界面自动收起（对应 stopLiveView）。
// ---------------------------------------------------------------------------
internal object LiveFeed {
    val BASE_DIR = File("/sdcard/Download/HonorLockLive")
    val FEED_FILE = File(BASE_DIR, "feed.json")
    const val REL_DIR = "Download/HonorLockLive"
    const val FEED_NAME = "feed.json"
    const val ACTION_PUSH = "com.doubao.honorlive.action.PUSH"
    const val ACTION_STOP = "com.doubao.honorlive.action.STOP"

    data class Feed(
        val id: String = "feed",
        val type: String = "generic",          // nav | delivery | ride | flight | generic
        val pkg: String = "",
        val appName: String = "",
        val title: String = "",
        val subtitle: String = "",
        val badge: String = "",
        val lines: List<String> = emptyList(),
        val steps: List<String> = emptyList(),
        val stepIndex: Int = -1,
        val progress: Int = -1,
        val instruction: String = "",
        val road: String = "",
        val arrow: String = "straight",
        val lanes: List<String> = emptyList(),
        val activeLane: Int = -1,
        val remainDistance: String = "",
        val remainTime: String = "",
        val eta: String = "",
        val speed: String = "",
        val carProgress: Float = -1f,
        val route: List<Pair<Float, Float>>? = null,
        val accent: Int = 0,
        val timestamp: Long = 0L,
        val ttlMs: Long = 60000L,
    ) {
        val kindLabel: String get() = when (type) {
            "nav" -> "导航"
            "delivery" -> "配送"
            "ride" -> "行程"
            "flight" -> "航班"
            else -> "实况"
        }
        /** 胶囊态主文案（与华为锁屏实况胶囊的 title 对应） */
        val liveTitle: String get() = when {
            type == "nav" -> instruction.ifEmpty { title.ifEmpty { "导航中" } }
            title.isNotEmpty() -> title
            else -> kindLabel
        }
        /** 胶囊态副文案 */
        val liveSubtitle: String get() = when {
            type == "nav" -> road.ifEmpty { subtitle.ifEmpty { remainDistance } }
            else -> subtitle.ifEmpty { badge }
        }
    }

    fun parse(json: String?): Feed? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            Feed(
                id = o.optString("id", "feed").ifBlank { "feed" },
                type = o.optString("type", "generic").lowercase(Locale.ROOT),
                pkg = o.optString("pkg", ""),
                appName = o.optString("appName", ""),
                title = o.optString("title", ""),
                subtitle = o.optString("subtitle", ""),
                badge = o.optString("badge", ""),
                lines = o.optJSONArray("lines").strList(),
                steps = o.optJSONArray("steps").strList(),
                stepIndex = o.optInt("stepIndex", -1),
                progress = o.optInt("progress", -1),
                instruction = o.optString("instruction", ""),
                road = o.optString("road", ""),
                arrow = o.optString("arrow", "straight"),
                lanes = o.optJSONArray("lanes").strList(),
                activeLane = o.optInt("activeLane", -1),
                remainDistance = o.optString("remainDistance", ""),
                remainTime = o.optString("remainTime", ""),
                eta = o.optString("eta", ""),
                speed = o.optString("speed", ""),
                carProgress = o.optDouble("carProgress", -1.0).toFloat(),
                route = o.optJSONArray("route")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i ->
                        val p = arr.optJSONArray(i) ?: return@mapNotNull null
                        p.optDouble(0).toFloat() to p.optDouble(1).toFloat()
                    }
                }?.takeIf { it.size >= 2 },
                accent = parseColor(o.optString("accent", "")),
                timestamp = o.optLong("timestamp", 0L),
                ttlMs = o.optLong("ttlMs", 60000L),
            )
        } catch (_: Throwable) { null }
    }

    private fun JSONArray?.strList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val s = optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun parseColor(s: String): Int {
        if (s.isBlank()) return 0
        return try {
            val v = s.trim().removePrefix("#")
            when (v.length) {
                6 -> (0xFF000000L or v.toLong(16)).toInt()
                8 -> v.toLong(16).toInt()
                else -> 0
            }
        } catch (_: Throwable) { 0 }
    }

    // v1.6.17 实况文件读取加 800ms 缓存，避免 400ms tick 每次都 listFiles + readText + JSON 解析（主线程磁盘 IO）
    private var feedCacheAt = 0L
    private var feedCache: Feed? = null

    /** SystemUI 侧调用：读取未过期的实况文件。现在 - timestamp > ttlMs 即视为已结束。 */
    fun readActive(now: Long = System.currentTimeMillis()): Feed? {
        // v1.7.0 Rust 核心特别版：目录扫描 + JSON 解析 + TTL 过滤 + 800ms 缓存全部在 native 完成
        // 返回值：null=Rust 不可用/异常（走 Kotlin 兜底），""=无有效实况，其它=命中的 feed JSON
        val rustRaw = RustCore.readActiveFeed(BASE_DIR.absolutePath, now)
        if (rustRaw != null) {
            if (rustRaw.isEmpty()) return null
            return parse(rustRaw)
        }
        if (feedCacheAt != 0L && now >= feedCacheAt && now - feedCacheAt < 800L) {
            val cached = feedCache ?: return null
            val cts = cached.timestamp
            val cttl = cached.ttlMs.coerceIn(1500L, 24 * 3600_000L)
            if (now - cts <= cttl && cts - now <= 60_000L) return cached
        }
        val result = try {
            if (!BASE_DIR.exists()) return null
            val files = BASE_DIR.listFiles()?.filter {
                it.isFile && Regex("""feed( \(\d+\))?\.json""").matches(it.name)
            } ?: return null
            var best: Feed? = null
            var bestTs = -1L
            for (f in files) {
                val feed = parse(try { f.readText() } catch (_: Throwable) { null }) ?: continue
                val ts = if (feed.timestamp > 0L) feed.timestamp else f.lastModified()
                val ttl = feed.ttlMs.coerceIn(1500L, 24 * 3600_000L)
                if (now - ts > ttl || ts - now > 60_000L) continue
                if (ts >= bestTs) { bestTs = ts; best = feed.copy(timestamp = ts) }
            }
            best
        } catch (_: Throwable) { null }
        feedCacheAt = now
        feedCache = result
        return result
    }

    fun expiredJson(): String = JSONObject().apply {
        put("id", "stopped"); put("ttlMs", 1); put("timestamp", 0)
    }.toString()

    /** App 侧写入（MediaStore Downloads；失败时回落直写），SystemUI 侧直接 File 读。 */
    fun writeFromApp(context: Context, json: String) {
        val payload = json.toByteArray(Charsets.UTF_8)
        try {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            var uri: Uri? = null
            resolver.query(
                collection, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf(FEED_NAME, REL_DIR + "/"), null
            )?.use { c -> if (c.moveToFirst()) uri = Uri.withAppendedPath(collection, c.getLong(0).toString()) }
            if (uri != null) {
                resolver.openOutputStream(uri, "wt")?.use { it.write(payload) }
                return
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, FEED_NAME)
                put(MediaStore.Downloads.RELATIVE_PATH, REL_DIR)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
            }
            val newUri = resolver.insert(collection, values)
            if (newUri != null) {
                resolver.openOutputStream(newUri, "wt")?.use { it.write(payload) }
                return
            }
        } catch (_: Throwable) {}
        try { BASE_DIR.mkdirs(); FEED_FILE.writeBytes(payload) } catch (_: Throwable) {}
    }
}

// ---------------------------------------------------------------------------
// 通用小工具
// ---------------------------------------------------------------------------
internal fun liveLog(msg: String) {
    try { android.util.Log.i("HonorLive", msg) } catch (_: Throwable) {}
}

internal fun ldp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density
internal fun ldpI(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

internal fun withAlpha(color: Int, fraction: Float): Int {
    val a = (Color.alpha(color) * fraction.coerceIn(0f, 1f)).toInt()
    return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
}

internal fun liveLabel(ctx: Context, text: String, sizeSp: Float, color: Int, medium: Boolean = false): TextView =
    TextView(ctx).apply {
        this.text = text
        setTextColor(color)
        textSize = sizeSp
        includeFontPadding = false
        typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }

internal fun liveAppIcon(ctx: Context, pkg: String): Drawable? = try {
    if (pkg.isNotEmpty()) ctx.packageManager.getApplicationIcon(pkg) else null
} catch (_: Throwable) { null }

internal fun liveAppLabel(ctx: Context, pkg: String): String = try {
    ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
} catch (_: Throwable) { pkg }

private fun roundOutlineProvider(radius: Float) = object : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, radius)
    }
}

internal fun feedAccent(feed: LiveFeed.Feed): Int {
    if (feed.accent != 0) return feed.accent
    return when (feed.type) {
        "nav" -> 0xFF2F7BF6.toInt()
        "delivery" -> 0xFFFF8A1F.toInt()
        "ride" -> 0xFF12B76A.toInt()
        "flight" -> 0xFF3D7BFF.toInt()
        else -> 0xFF5677FC.toInt()
    }
}

internal fun feedAppName(ctx: Context, feed: LiveFeed.Feed): String {
    if (feed.appName.isNotBlank()) return feed.appName
    if (feed.pkg.isNotBlank()) {
        val l = liveAppLabel(ctx, feed.pkg)
        if (l.isNotBlank() && l != feed.pkg) return l
    }
    return when (feed.type) {
        "nav" -> "导航"
        "delivery" -> "外卖配送"
        "ride" -> "行程"
        "flight" -> "航班"
        else -> "实况"
    }
}

private fun mediaPositionMs(m: MediaController): Long {
    val st = m.playbackState ?: return 0L
    var pos = st.position
    if (st.state == PlaybackState.STATE_PLAYING) {
        val dt = SystemClock.elapsedRealtime() - st.lastPositionUpdateTime
        if (dt > 0) pos += (dt * st.playbackSpeed).toLong()
    }
    val dur = m.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
    if (dur > 0) pos = pos.coerceIn(0L, dur)
    return pos.coerceAtLeast(0L)
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60
    val s = totalSec % 60
    return String.format(Locale.ROOT, "%02d:%02d", m, s)
}

private fun loadAlbumBitmap(ctx: Context, m: MediaController): Bitmap? {
    val meta: MediaMetadata? = m.metadata
    var bmp: Bitmap? = null
    try {
        @Suppress("DEPRECATION")
        bmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
    } catch (_: Throwable) {}
    if (bmp != null) return bmp
    try {
        val uriStr = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
        if (!uriStr.isNullOrBlank()) {
            val uri = Uri.parse(uriStr)
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                bmp = android.graphics.BitmapFactory.decodeStream(ins)
            }
        }
    } catch (_: Throwable) {}
    return bmp
}

private fun collectVisibleTexts(v: View?, limit: Int = 10): List<String> {
    val out = ArrayList<String>()
    fun walk(x: View?) {
        if (x == null || out.size >= limit || x.visibility != View.VISIBLE) return
        if (x is TextView) {
            val t = x.text?.toString()?.trim()
            if (!t.isNullOrEmpty() && !out.contains(t)) out.add(t)
        }
        if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
    }
    walk(v)
    return out
}

// ---------------------------------------------------------------------------
// 方向箭头绘制：转向大箭头 + 车道小箭头（华为车道级实况窗同款语义）
// ---------------------------------------------------------------------------
internal object ArrowDraw {
    fun normalize(kind: String): String = when (kind.lowercase(Locale.ROOT).replace("-", "_").replace(" ", "_")) {
        "left", "turn_left", "左转" -> "left"
        "right", "turn_right", "右转" -> "right"
        "slight_left", "keep_left", "merge_left", "向左", "靠左", "靠左行驶" -> "slight_left"
        "slight_right", "keep_right", "merge_right", "向右", "靠右", "靠右行驶" -> "slight_right"
        "uturn", "u_turn", "掉头" -> "uturn"
        "roundabout", "环岛" -> "roundabout"
        else -> "straight"
    }

    fun drawTurn(canvas: Canvas, cx: Float, cy: Float, size: Float, kindRaw: String, paint: Paint) {
        val kind = normalize(kindRaw)
        val s = size
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = s * 0.125f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        val b = cy + s * 0.42f
        val t = cy - s * 0.42f
        val head = s * 0.22f
        val p = Path()
        when (kind) {
            "left" -> {
                val vx = cx + s * 0.13f
                val lx = cx - s * 0.34f
                p.moveTo(vx, b); p.lineTo(vx, cy + s * 0.16f)
                p.quadTo(vx, cy, vx - s * 0.16f, cy); p.lineTo(lx, cy)
                canvas.drawPath(p, paint)
                val h = Path().apply {
                    moveTo(lx + head * 0.85f, cy - head); lineTo(lx, cy); lineTo(lx + head * 0.85f, cy + head)
                }
                canvas.drawPath(h, paint)
            }
            "right" -> {
                val vx = cx - s * 0.13f
                val rx = cx + s * 0.34f
                p.moveTo(vx, b); p.lineTo(vx, cy + s * 0.16f)
                p.quadTo(vx, cy, vx + s * 0.16f, cy); p.lineTo(rx, cy)
                canvas.drawPath(p, paint)
                val h = Path().apply {
                    moveTo(rx - head * 0.85f, cy - head); lineTo(rx, cy); lineTo(rx - head * 0.85f, cy + head)
                }
                canvas.drawPath(h, paint)
            }
            "slight_left", "slight_right" -> {
                val sign = if (kind == "slight_left") -1f else 1f
                val x0 = cx - sign * s * 0.12f
                val yKnee = cy + s * 0.10f
                val x1 = cx + sign * s * 0.16f
                val y1 = cy - s * 0.20f
                p.moveTo(x0, b); p.lineTo(x0, yKnee); p.lineTo(x1, y1)
                canvas.drawPath(p, paint)
                arrowHead(canvas, x1, y1, x1 - x0, y1 - yKnee, head, paint)
            }
            "uturn" -> {
                val rx = cx + s * 0.15f
                val lx = cx - s * 0.15f
                val arcCy = cy - s * 0.04f
                val r = s * 0.15f
                p.moveTo(rx, b); p.lineTo(rx, arcCy)
                p.arcTo(RectF(cx - r, arcCy - r, cx + r, arcCy + r), 0f, -180f, false)
                p.lineTo(lx, cy + s * 0.18f)
                canvas.drawPath(p, paint)
                val h = Path().apply {
                    moveTo(lx - head, cy + s * 0.18f - head * 0.85f)
                    lineTo(lx, cy + s * 0.18f)
                    lineTo(lx + head, cy + s * 0.18f - head * 0.85f)
                }
                canvas.drawPath(h, paint)
            }
            "roundabout" -> {
                val cyc = cy - s * 0.04f
                val r = s * 0.20f
                p.moveTo(cx, b); p.lineTo(cx, cyc + r)
                p.arcTo(RectF(cx - r, cyc - r, cx + r, cyc + r), 90f, -270f, false)
                canvas.drawPath(p, paint)
                val ex = cx - r
                val ey = cyc - r * 0.15f
                val h2 = Path().apply {
                    moveTo(ex + head * 0.75f, ey - head)
                    lineTo(ex - head * 0.30f, ey - head * 0.35f)
                    lineTo(ex + head * 0.70f, ey + head * 0.80f)
                }
                canvas.drawPath(h2, paint)
            }
            else -> {
                p.moveTo(cx, b); p.lineTo(cx, t)
                canvas.drawPath(p, paint)
                val h = Path().apply {
                    moveTo(cx - head, t + head * 0.9f); lineTo(cx, t); lineTo(cx + head, t + head * 0.9f)
                }
                canvas.drawPath(h, paint)
            }
        }
    }

    private fun arrowHead(canvas: Canvas, tipX: Float, tipY: Float, dx: Float, dy: Float, head: Float, paint: Paint) {
        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.01f) return
        val ux = dx / len
        val uy = dy / len
        val nx = -uy
        val ny = ux
        val baseX = tipX - ux * head
        val baseY = tipY - uy * head
        val spread = head * 0.62f
        val hp = Path().apply {
            moveTo(baseX + nx * spread, baseY + ny * spread)
            lineTo(tipX, tipY)
            lineTo(baseX - nx * spread, baseY - ny * spread)
        }
        canvas.drawPath(hp, paint)
    }
}

internal class TurnArrowView(ctx: Context) : View(ctx) {
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    var kind: String = "straight"
        set(v) { if (field != v) { field = v; invalidate() } }
    var arrowColor: Int = Color.WHITE
        set(v) { if (field != v) { field = v; arrowPaint.color = v; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val s = min(width, height).toFloat() * 0.92f
        ArrowDraw.drawTurn(canvas, width / 2f, height / 2f, s, kind, arrowPaint)
    }
}

internal class LaneView(context: Context) : View(context) {
    private val ctx: Context = context
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val activeBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val idleBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(44, 255, 255, 255) }
    private var lanes: List<String> = emptyList()
    private var active: Int = -1
    private var accent: Int = 0xFF2F7BF6.toInt()
    private var textDark: Boolean = false

    fun setData(newLanes: List<String>, newActive: Int, newAccent: Int, newDark: Boolean) {
        if (lanes == newLanes && active == newActive && accent == newAccent && textDark == newDark) return
        lanes = newLanes
        active = newActive
        accent = newAccent
        textDark = newDark
        activeBg.color = accent
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = lanes.size
        if (n <= 0 || width <= 0 || height <= 0) return
        val pad = ldp(ctx, 2f)
        val cellW = min(ldp(ctx, 34f), width.toFloat() / n)
        val totalW = cellW * n
        val startX = (width - totalW) / 2f
        val top = ldp(ctx, 1f)
        val bottom = height.toFloat() - ldp(ctx, 1f)
        val r = ldp(ctx, 9f)
        val rect = RectF()
        for (i in 0 until n) {
            val l = startX + i * cellW
            rect.set(l + pad, top, l + cellW - pad, bottom)
            val isActive = i == active
            canvas.drawRoundRect(rect, r, r, if (isActive) activeBg else idleBg)
            arrowPaint.color = if (isActive) Color.WHITE else Color.argb(if (textDark) 190 else 225, 255, 255, 255)
            ArrowDraw.drawTurn(
                canvas, rect.centerX(), rect.centerY(),
                min(rect.width(), rect.height()) * 0.92f, lanes[i], arrowPaint
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 车道级导航地图画布：路网底图 + 导航路线 + 车辆位置 + 车速胶囊（对应华为图3版面）
// ---------------------------------------------------------------------------
internal class NavMapView(context: Context) : View(context) {
    private val ctx: Context = context
    private val density = ctx.resources.displayMetrics.density
    private val scaled = ctx.resources.displayMetrics.scaledDensity
    private val bgPaint = Paint().apply { color = 0xFFE9EEF5.toInt() }
    private val blockPaint = Paint().apply { color = 0xFFDCE5EE.toInt() }
    private val blockPaint2 = Paint().apply { color = 0xFFE2EAF2.toInt() }
    private val waterPaint = Paint().apply { color = 0xFFCFE2F5.toInt() }
    private val parkPaint = Paint().apply { color = 0xFFD8EBD9.toInt() }
    private val roadCasing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC9D3DF.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val mainRoadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFF1D1.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val routeCasing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F7BF6.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFA9BDDB.toInt(); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F7BF6.toInt() }
    private val carRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val carTri = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF19A55B.toInt() }
    private val flagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1F2937.toInt() }
    private val flagWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val speedNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.LEFT; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val speedUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 255, 255, 255); textAlign = Paint.Align.LEFT }
    private val clipPath = Path()
    private val tmpRect = RectF()

    private var route: List<Pair<Float, Float>> = DEFAULT_ROUTE
    private var carProgress: Float = 0.10f
    private var speed: String = ""
    private var accent: Int = 0xFF2F7BF6.toInt()
    private var lastSig: String = ""

    fun setData(feed: LiveFeed.Feed) {
        val r = feed.route ?: DEFAULT_ROUTE
        val cp = if (feed.carProgress >= 0f) feed.carProgress.coerceIn(0f, 1f) else 0.10f
        val sp = feed.speed.trim()
        val ac = if (feed.accent != 0) feed.accent else 0xFF2F7BF6.toInt()
        if (lastSig == "${r.hashCode()}|$cp|$sp|$ac") return
        lastSig = "${r.hashCode()}|$cp|$sp|$ac"
        route = r; carProgress = cp; speed = sp; accent = ac
        routePaint.color = ac; carPaint.color = ac
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = ldp(ctx, 20f)
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        drawBlocks(canvas, w, h)
        drawRoads(canvas, w, h)
        drawRouteAndCar(canvas, w, h)
        drawDestination(canvas, w, h)
        drawSpeedPill(canvas, w, h)
        canvas.restore()
    }

    private fun drawBlocks(c: Canvas, w: Float, h: Float) {
        val rnd = java.util.Random(20261220L)
        val cellW = w * 0.19f
        val cellH = h * 0.19f
        val x0 = w * 0.05f
        for (r in 0 until 5) {
            for (col in 0 until 6) {
                val jx = (rnd.nextFloat() - 0.5f) * w * 0.02f
                val jy = (rnd.nextFloat() - 0.5f) * h * 0.02f
                val bw = cellW * (0.44f + rnd.nextFloat() * 0.30f)
                val bh = cellH * (0.44f + rnd.nextFloat() * 0.30f)
                val left = x0 + col * cellW + jx
                val top = h * 0.08f + r * cellH + jy
                tmpRect.set(left, top, left + bw, top + bh)
                val k = rnd.nextInt(12)
                val paint = when {
                    k == 0 -> parkPaint
                    k == 1 -> waterPaint
                    k >= 8 -> blockPaint2
                    else -> blockPaint
                }
                c.drawRoundRect(tmpRect, 4f * density, 4f * density, paint)
            }
        }
    }

    private fun drawRoads(c: Canvas, w: Float, h: Float) {
        roadCasing.strokeWidth = 19f * density
        roadPaint.strokeWidth = 13f * density
        mainRoadPaint.strokeWidth = 15f * density
        val mainY = h * 0.36f
        c.drawLine(0f, mainY, w, mainY, roadCasing)
        c.drawLine(0f, mainY, w, mainY, mainRoadPaint)
        val ys = floatArrayOf(h * 0.14f, h * 0.62f, h * 0.86f)
        for (y in ys) {
            c.drawLine(0f, y, w, y, roadCasing)
            c.drawLine(0f, y, w, y, roadPaint)
        }
        val xs = floatArrayOf(w * 0.16f, w * 0.56f, w * 0.84f)
        for (x in xs) {
            c.drawLine(x, 0f, x, h, roadCasing)
            c.drawLine(x, 0f, x, h, roadPaint)
        }
        val diag = Path().apply { moveTo(w * 0.30f, h); lineTo(w * 0.42f, h * 0.55f) }
        c.drawPath(diag, roadCasing)
        c.drawPath(diag, roadPaint)
    }

    private fun pointAt(progress: Float, w: Float, h: Float): Triple<Float, Float, Float> {
        // 返回 (x, y, angleRad)
        val pts = route.map { it.first * w to it.second * h }
        if (pts.size < 2) return Triple(w / 2f, h / 2f, -Math.PI.toFloat() / 2f)
        val segLens = ArrayList<Float>(pts.size - 1)
        var total = 0f
        for (i in 0 until pts.size - 1) {
            val dx = pts[i + 1].first - pts[i].first
            val dy = pts[i + 1].second - pts[i].second
            val l = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            segLens.add(l)
            total += l
        }
        var target = total * progress.coerceIn(0f, 1f)
        var idx = 0
        while (idx < segLens.size - 1 && target > segLens[idx]) {
            target -= segLens[idx]
            idx++
        }
        val a = pts[idx]
        val b = pts[idx + 1]
        val len = segLens[idx].coerceAtLeast(0.01f)
        val f = (target / len).coerceIn(0f, 1f)
        val x = a.first + (b.first - a.first) * f
        val y = a.second + (b.second - a.second) * f
        val angle = Math.atan2((b.second - a.second).toDouble(), (b.first - a.first).toDouble()).toFloat()
        return Triple(x, y, angle)
    }

    private fun pathUpTo(progress: Float, w: Float, h: Float): Path {
        val p = Path()
        val pts = route.map { it.first * w to it.second * h }
        if (pts.isEmpty()) return p
        p.moveTo(pts[0].first, pts[0].second)
        val segLens = ArrayList<Float>()
        var total = 0f
        for (i in 0 until pts.size - 1) {
            val l = Math.hypot((pts[i + 1].first - pts[i].first).toDouble(), (pts[i + 1].second - pts[i].second).toDouble()).toFloat()
            segLens.add(l); total += l
        }
        var target = total * progress.coerceIn(0f, 1f)
        for (i in 0 until pts.size - 1) {
            if (target <= 0f) break
            val l = segLens[i]
            if (target >= l) {
                p.lineTo(pts[i + 1].first, pts[i + 1].second); target -= l
            } else {
                val f = target / l.coerceAtLeast(0.01f)
                p.lineTo(pts[i].first + (pts[i + 1].first - pts[i].first) * f, pts[i].second + (pts[i + 1].second - pts[i].second) * f)
                break
            }
        }
        return p
    }

    private fun drawRouteAndCar(c: Canvas, w: Float, h: Float) {
        routeCasing.strokeWidth = 17f * density
        routePaint.strokeWidth = 10f * density
        donePaint.strokeWidth = 10f * density
        val full = Path()
        route.forEachIndexed { i, pt ->
            if (i == 0) full.moveTo(pt.first * w, pt.second * h) else full.lineTo(pt.first * w, pt.second * h)
        }
        c.drawPath(full, routeCasing)
        c.drawPath(full, routePaint)
        val passed = pathUpTo(carProgress, w, h)
        c.drawPath(passed, donePaint)

        val (cx, cy, angle) = pointAt(carProgress, w, h)
        val r = 12f * density
        c.drawCircle(cx, cy, r + 2.5f * density, carRing)
        c.drawCircle(cx, cy, r, carPaint)
        c.save()
        c.translate(cx, cy)
        c.rotate(Math.toDegrees(angle.toDouble()).toFloat() + 90f)
        val tri = Path().apply {
            moveTo(0f, -r * 0.62f); lineTo(r * 0.46f, r * 0.42f); lineTo(0f, r * 0.16f); lineTo(-r * 0.46f, r * 0.42f); close()
        }
        c.drawPath(tri, carTri)
        c.restore()
    }

    private fun drawDestination(c: Canvas, w: Float, h: Float) {
        val last = route.lastOrNull() ?: return
        val x = last.first * w
        val y = last.second * h
        val r = 7f * density
        c.drawCircle(x, y, r + 2.5f * density, carRing)
        c.drawCircle(x, y, r, flagPaint)
        c.drawCircle(x, y, r * 0.42f, flagWhite)
    }

    private fun drawSpeedPill(c: Canvas, w: Float, h: Float) {
        if (speed.isBlank()) return
        val numSize = 16f * scaled
        val unitSize = 9.5f * scaled
        speedNumPaint.textSize = numSize
        speedUnitPaint.textSize = unitSize
        val numW = speedNumPaint.measureText(speed)
        val unitW = speedUnitPaint.measureText("km/h")
        val padH = 11f * density
        val gap = 3f * density
        val pillW = padH * 2 + numW + gap + unitW
        val pillH = 28f * density
        val left = w - pillW - 10f * density
        val top = 10f * density
        tmpRect.set(left, top, left + pillW, top + pillH)
        c.drawRoundRect(tmpRect, pillH / 2f, pillH / 2f, pillPaint)
        val fm = speedNumPaint.fontMetrics
        val baseY = top + pillH / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(speed, left + padH, baseY, speedNumPaint)
        val fm2 = speedUnitPaint.fontMetrics
        val baseY2 = top + pillH / 2f - (fm2.ascent + fm2.descent) / 2f + 0.5f * density
        c.drawText("km/h", left + padH + numW + gap, baseY2, speedUnitPaint)
    }

    companion object {
        val DEFAULT_ROUTE: List<Pair<Float, Float>> = listOf(
            0.40f to 0.96f, 0.40f to 0.66f, 0.46f to 0.56f, 0.58f to 0.47f, 0.72f to 0.42f, 0.72f to 0.16f
        )
    }
}

// ---------------------------------------------------------------------------
// 进度条 / 步骤条
// ---------------------------------------------------------------------------
internal class ProgressLineView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(58, 255, 255, 255) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3B82F6.toInt() }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var fraction = 0f
    var accent = 0xFF3B82F6.toInt()
        set(v) { if (field != v) { field = v; fillPaint.color = v; invalidate() } }

    fun setFraction(f: Float) {
        val nf = f.coerceIn(0f, 1f)
        if (abs(nf - fraction) > 0.001f) { fraction = nf; invalidate() }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f
        val trackH = 4f * density
        val inset = 7f * density
        val left = inset
        val right = w - inset
        c.drawRoundRect(left, cy - trackH / 2f, right, cy + trackH / 2f, trackH / 2f, trackH / 2f, trackPaint)
        val x = left + (right - left) * fraction
        if (x > left + 0.5f) c.drawRoundRect(left, cy - trackH / 2f, x, cy + trackH / 2f, trackH / 2f, trackH / 2f, fillPaint)
        c.drawCircle(x, cy, 6.5f * density, knobPaint)
        fillPaint.color = accent
    }
}

internal class StepperView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val scaled = ctx.resources.displayMetrics.scaledDensity
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f * density; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 10.5f * scaled }
    private var steps: List<String> = emptyList()
    private var active = 0
    private var accent = 0xFF2F7BF6.toInt()
    private var textDark = false
    private var lastSig = ""

    fun setData(newSteps: List<String>, newActive: Int, newAccent: Int, newDark: Boolean) {
        val sig = "${newSteps.joinToString("|")}:$newActive:$newAccent:$newDark"
        if (sig == lastSig) return
        lastSig = sig
        steps = newSteps; active = newActive; accent = newAccent; textDark = newDark
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = steps.size
        if (n <= 0 || width <= 0 || height <= 0) return
        val padX = min(width * 0.16f, 34f * density)
        val usable = width - padX * 2f
        val cy = 14f * density + 4f * density
        val r = 7.5f * density
        fun cx(i: Int) = if (n == 1) width / 2f else padX + usable * i / (n - 1)
        linePaint.strokeWidth = 2.4f * density
        val baseText = if (textDark) Color.argb(230, 22, 26, 34) else Color.argb(235, 255, 255, 255)
        for (i in 0 until n - 1) {
            val done = i < active
            linePaint.color = if (done) accent else if (textDark) Color.argb(56, 22, 26, 34) else Color.argb(64, 255, 255, 255)
            canvas.drawLine(cx(i) + r + 3.5f * density, cy, cx(i + 1) - r - 3.5f * density, cy, linePaint)
        }
        for (i in 0 until n) {
            val x = cx(i)
            val done = i < active
            val cur = i == active
            when {
                done -> {
                    circlePaint.color = accent
                    canvas.drawCircle(x, cy, r, circlePaint)
                    val chk = Path().apply {
                        moveTo(x - r * 0.42f, cy + r * 0.02f)
                        lineTo(x - r * 0.08f, cy + r * 0.36f)
                        lineTo(x + r * 0.46f, cy - r * 0.32f)
                    }
                    canvas.drawPath(chk, checkPaint)
                }
                cur -> {
                    circlePaint.color = accent
                    canvas.drawCircle(x, cy, r, circlePaint)
                    circlePaint.color = Color.WHITE
                    canvas.drawCircle(x, cy, r * 0.40f, circlePaint)
                }
                else -> {
                    circlePaint.color = if (textDark) Color.argb(48, 22, 26, 34) else Color.argb(72, 255, 255, 255)
                    canvas.drawCircle(x, cy, r, circlePaint)
                }
            }
            textPaint.color = if (cur || done) baseText else withAlpha(baseText, 0.48f)
            canvas.drawText(steps[i], x, cy + r + 15f * density, textPaint)
        }
    }
}

// ---------------------------------------------------------------------------
// 视觉素材：实况类型徽标
// ---------------------------------------------------------------------------
internal class FeedGlyphDrawable(private val type: String, private val accent: Int, private val arrow: String = "straight") : Drawable() {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    override fun getIntrinsicWidth(): Int = 96
    override fun getIntrinsicHeight(): Int = 96

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val s = min(b.width(), b.height()).toFloat()
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = s * 0.28f
        canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, bgPaint)
        val g = s * 0.50f
        when (type) {
            "nav" -> ArrowDraw.drawTurn(canvas, cx, cy, g, arrow, fgPaint)
            "delivery" -> {
                fgPaint.strokeWidth = s * 0.075f
                val hw = g * 0.42f
                val hh = g * 0.34f
                val rect = RectF(cx - hw, cy - hh + g * 0.08f, cx + hw, cy + hh + g * 0.08f)
                canvas.drawRoundRect(rect, s * 0.04f, s * 0.04f, fgPaint)
                val line = Path().apply {
                    moveTo(cx - hw, cy - hh * 0.15f + g * 0.08f); lineTo(cx, cy - hh * 0.62f + g * 0.08f); lineTo(cx + hw, cy - hh * 0.15f + g * 0.08f)
                }
                canvas.drawPath(line, fgPaint)
            }
            "ride" -> {
                fgPaint.strokeWidth = s * 0.075f
                val hw = g * 0.46f
                val hh = g * 0.22f
                val body = RectF(cx - hw, cy - hh, cx + hw, cy + hh)
                canvas.drawRoundRect(body, s * 0.08f, s * 0.08f, fgPaint)
                val cab = Path().apply {
                    moveTo(cx - hw * 0.55f, cy - hh); lineTo(cx - hw * 0.30f, cy - hh * 1.7f); lineTo(cx + hw * 0.30f, cy - hh * 1.7f); lineTo(cx + hw * 0.55f, cy - hh)
                }
                canvas.drawPath(cab, fgPaint)
                fgPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx - hw * 0.58f, cy + hh, s * 0.085f, fgPaint)
                canvas.drawCircle(cx + hw * 0.58f, cy + hh, s * 0.085f, fgPaint)
            }
            "flight" -> {
                fgPaint.style = Paint.Style.FILL
                val p = Path().apply {
                    moveTo(cx, cy - g * 0.52f)
                    lineTo(cx + g * 0.12f, cy - g * 0.10f)
                    lineTo(cx + g * 0.55f, cy + g * 0.14f)
                    lineTo(cx + g * 0.55f, cy + g * 0.26f)
                    lineTo(cx + g * 0.10f, cy + g * 0.14f)
                    lineTo(cx + g * 0.08f, cy + g * 0.40f)
                    lineTo(cx + g * 0.22f, cy + g * 0.50f)
                    lineTo(cx + g * 0.22f, cy + g * 0.58f)
                    lineTo(cx, cy + g * 0.50f)
                    lineTo(cx - g * 0.22f, cy + g * 0.58f)
                    lineTo(cx - g * 0.22f, cy + g * 0.50f)
                    lineTo(cx - g * 0.08f, cy + g * 0.40f)
                    lineTo(cx - g * 0.10f, cy + g * 0.14f)
                    lineTo(cx - g * 0.55f, cy + g * 0.26f)
                    lineTo(cx - g * 0.55f, cy + g * 0.14f)
                    lineTo(cx - g * 0.12f, cy - g * 0.10f)
                    close()
                }
                canvas.drawPath(p, fgPaint)
            }
            else -> {
                fgPaint.strokeWidth = s * 0.075f
                canvas.drawCircle(cx, cy, g * 0.36f, fgPaint)
                fgPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, g * 0.13f, fgPaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        fgPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        fgPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class SkipDrawable(private val forward: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(248, 255, 255, 255); style = Paint.Style.FILL }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val s = min(w, h) * 0.62f
        val dir = if (forward) 1f else -1f
        val p1 = Path().apply {
            moveTo(cx - dir * s * 0.42f, cy - s * 0.42f)
            lineTo(cx + dir * s * 0.20f, cy)
            lineTo(cx - dir * s * 0.42f, cy + s * 0.42f)
            close()
        }
        val p2 = Path().apply {
            moveTo(cx - dir * s * 0.06f, cy - s * 0.42f)
            lineTo(cx + dir * s * 0.56f, cy)
            lineTo(cx - dir * s * 0.06f, cy + s * 0.42f)
            close()
        }
        canvas.drawPath(p1, paint)
        // 第二枚三角只保留靠边的一半，避免越过中心
        val barW = s * 0.14f
        val barLeft = cx + dir * s * 0.56f - (if (forward) barW else 0f)
        val rect = RectF(barLeft, cy - s * 0.42f, barLeft + barW, cy + s * 0.42f)
        canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, paint)
        if (forward) canvas.drawPath(p2, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

// ---------------------------------------------------------------------------
// 沉浸实况大卡：圆角液态玻璃容器（自绘色罩 + 原生 HnMaterial 玻璃/高光描边）
// ---------------------------------------------------------------------------
internal class LiveGlassCardView(context: Context) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    /** 整页模式：作为全屏透明容器使用，不绘制玻璃底/描边（内部再放独立的毛玻璃信息卡） */
    var pageMode: Boolean = false
        private set
    var cornerRadiusPx: Float = 28f * density
        set(v) {
            if (field != v) {
                field = v
                outlineProvider = roundOutlineProvider(v)
                invalidateOutline()
                invalidate()
            }
        }
    private var glassMode = 0
    private var glassSig = ""
    private var lastGlassLogged = -1
    private var textDark = false
    /** 导航地图卡：地图 SurfaceView 已经铺满卡片主体，仅留出的窄边只显示原生玻璃，不再叠加暗色 scrim/sheen，避免 R 角一圈发灰像阴影 */
    private var bareGlassMode = false
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    // v1.6.12 导航卡 4dp 玻璃边框环带：用 STROKE 在 dispatchDraw 最上层描一圈，
    // 彻底避免旧版 clipOutPath 在圆角处把边框切出透明缺口（四角露壁纸/像阴影）。
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(96, 255, 232, 240)
    }
    private val clip = Path()
    private val innerClip = Path()
    private val rimTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        // 与最初浅藕粉磨砂边框一致的半透明亮色，用于提亮 4dp 玻璃边框与 R 角
        color = Color.argb(96, 255, 232, 240)
    }
    private val tmpRect = RectF()
    private var lastW = 0
    private var lastH = 0
    // v1.3.11 一体化形变：胶囊↔卡片过渡期间用可变椭圆圆角路径裁剪整张卡片（含内容）
    private var morphClip = false
    private var morphRx = 0f
    private var morphRy = 0f
    private val morphPath = Path()
    // v1.3.13 形变轮廓：保持 clipToOutline=true 并让 Outline 跟随椭圆圆角路径，
    // 把 HnMaterial/原生毛玻璃效果层（它们不受 canvas.clipPath 约束）一并裁进胶囊形变轮廓内，
    // 避免收尾时四角露出外层矩形的深色边角。
    private val morphOutliner = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            val rx = morphRx.coerceIn(0f, w / 2f)
            val ry = morphRy.coerceIn(0f, h / 2f)
            try {
                val p = Path()
                p.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), rx, ry, Path.Direction.CW)
                if (p.isConvex) outline.setPath(p) else outline.setRoundRect(0, 0, w, h, min(rx, ry))
            } catch (_: Throwable) {
                try { outline.setRoundRect(0, 0, w, h, min(rx, ry)) } catch (_: Throwable) {}
            }
        }
    }

    fun setMorphClip(enabled: Boolean, rx: Float = 0f, ry: Float = 0f) {
        if (morphClip == enabled && (!enabled || (abs(morphRx - rx) < 0.01f && abs(morphRy - ry) < 0.01f))) return
        morphClip = enabled
        morphRx = rx
        morphRy = ry
        clipToOutline = true
        outlineProvider = if (enabled) morphOutliner else roundOutlineProvider(cornerRadiusPx)
        invalidateOutline()
        invalidate()
    }

    override fun draw(canvas: Canvas) {
        val w = width
        val h = height
        if (morphClip && w > 0 && h > 0) {
            morphPath.reset()
            morphPath.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(),
                morphRx.coerceIn(0f, w / 2f), morphRy.coerceIn(0f, h / 2f), Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(morphPath)
            super.draw(canvas)
            canvas.restoreToCount(save)
        } else {
            super.draw(canvas)
        }
    }

    init {
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = roundOutlineProvider(cornerRadiusPx)
        clipChildren = true
        isClickable = true
        isFocusable = false
    }

    fun setPageMode(on: Boolean) {
        if (pageMode == on) return
        pageMode = on
        if (on) {
            clipToOutline = false
            outlineProvider = null
            clipChildren = false
            isClickable = false
            glassMode = 0
            glassSig = ""
        } else {
            clipToOutline = true
            outlineProvider = roundOutlineProvider(cornerRadiusPx)
            clipChildren = true
            isClickable = true
        }
        invalidateOutline()
        invalidate()
    }

    fun setTextDark(dark: Boolean) {
        if (textDark != dark) { textDark = dark; invalidate() }
    }

    fun setBareGlassMode(on: Boolean) {
        if (bareGlassMode != on) { bareGlassMode = on; invalidate() }
    }

    fun refreshGlass(force: Boolean = false) {
        if (pageMode) return
        if (width <= 0 || height <= 0) return
        val wb = Island.shouldUseWindowBackdrop(context)
        val sig = "${width}x${height}:r=${cornerRadiusPx.toInt()}:wb=$wb"
        if (!force && sig == glassSig) return
        glassMode = Island.applyNativeGlassBlurRounded(context, this, cornerRadiusPx)
        glassSig = if (glassMode != 0) sig else ""
        if (lastGlassLogged != glassMode) {
            lastGlassLogged = glassMode
            try {
                LockIslandHook.diag("live: card glass mode=$glassMode (2=HnMaterial 1=KeyguardBlur 0=selfFallback) ${width}x${height} r=${cornerRadiusPx.toInt()}")
            } catch (_: Throwable) {}
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w; lastH = h
        if (!pageMode) refreshGlass(true)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!pageMode) post { refreshGlass(true) }
    }

    override fun onDetachedFromWindow() {
        glassSig = ""
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (pageMode) return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (w != lastW || h != lastH) {
            lastW = w; lastH = h
            refreshGlass(true)
        }
        val radius = cornerRadiusPx
        val rx = if (morphClip) morphRx.coerceIn(0f, w / 2f) else radius
        val ry = if (morphClip) morphRy.coerceIn(0f, h / 2f) else radius
        clip.reset()
        clip.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), rx, ry, Path.Direction.CW)
        if (bareGlassMode) {
            // v1.6.12 边框环带改到 dispatchDraw 用圆角描边绘制（见下），这里只保留原生玻璃底。
            return
        }
        canvas.save()
        canvas.clipPath(clip)
        // 色罩：保证文字可读的同时保留底层玻璃透感
        scrimPaint.color = if (textDark) Color.argb(72, 255, 255, 255)
        else Color.argb(if (glassMode != 0) 40 else 62, 8, 12, 20)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), scrimPaint)
        val sheenAlpha = if (textDark) 34 else 28
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.52f,
            intArrayOf(Color.argb(sheenAlpha, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h * 0.52f, sheenPaint)
        canvas.restore()
        if (glassMode != 2) {
            val drewNativeRim = Island.drawNativeHighlightStroke(canvas, w, h, clip)
            if (!drewNativeRim) {
                rimPaint.strokeWidth = 1.1f * density
                rimPaint.shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(Color.argb(124, 255, 255, 255), Color.argb(30, 255, 255, 255), Color.argb(90, 255, 255, 255)),
                    floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                )
                val inset = rimPaint.strokeWidth / 2f
                tmpRect.set(inset, inset, w - inset, h - inset)
                canvas.drawRoundRect(tmpRect, (rx - inset).coerceAtLeast(0f), (ry - inset).coerceAtLeast(0f), rimPaint)
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (pageMode || !bareGlassMode || morphClip) return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        try {
            val band = 4f * density
            if (w <= band * 2f || h <= band * 2f) return
            val half = band / 2f
            // 描边外缘与大卡 28dp 圆角重合，内缘正好是地图的 24dp 圆角，四角同心不留缝
            val r = (cornerRadiusPx - half).coerceAtLeast(0f)
            bandPaint.strokeWidth = band
            canvas.drawRoundRect(half, half, w - half, h - half, r, r, bandPaint)
        } catch (_: Throwable) {}
    }
}

/** 实况通知大图标：品牌色圆角方形底 + 白色单色通知字形（与胶囊态里的小通知图标观感一致） */
internal class GlyphBadgeDrawable(
    inner: Drawable?,
    accent: Int,
) : Drawable() {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val glyph: Drawable? = inner?.mutate()?.apply {
        colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
    }
    private val tmp = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val r = Math.min(w, h) * 0.27f
        tmp.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        canvas.drawRoundRect(tmp, r, r, bg)
        val g = glyph ?: return
        val half = (Math.min(w, h) * 0.28f).toInt()
        val cx = b.exactCenterX().toInt()
        val cy = b.exactCenterY().toInt()
        g.setBounds(cx - half, cy - half, cx + half, cy + half)
        g.draw(canvas)
    }

    override fun setAlpha(alpha: Int) {
        bg.alpha = alpha
        glyph?.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bg.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

// ---------------------------------------------------------------------------
// v1.3.29 时钟实况展开页：磨砂表盘（秒表顺时针扫过 / 倒计时剩余弧）与实时刻度
// ---------------------------------------------------------------------------
internal class ClockDialView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val diskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickMajor = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val tickMinor = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arcRect = RectF()
    private var countDown = false
    private var fraction = 0f
    private var running = true
    private var dark = false

    fun setClockData(isCountDown: Boolean, newFraction: Float, isRunning: Boolean, isDark: Boolean) {
        val f = newFraction.coerceIn(0f, 1f)
        if (countDown == isCountDown && abs(fraction - f) < 0.0004f && running == isRunning && dark == isDark) return
        countDown = isCountDown
        fraction = f
        running = isRunning
        dark = isDark
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val radius = min(w, h) / 2f - 2.5f * density
        if (radius <= 4f * density) return

        // 表盘磨砂底：仅一层极淡的玻璃圆面，保留背后原生毛玻璃材质
        diskPaint.color = if (dark) Color.argb(16, 0, 0, 0) else Color.argb(14, 255, 255, 255)
        canvas.drawCircle(cx, cy, radius, diskPaint)

        // 外圈细描边
        ringPaint.strokeWidth = 1.1f * density
        ringPaint.color = if (dark) Color.argb(78, 0, 0, 0) else Color.argb(88, 255, 255, 255)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        // 60 格刻度：每 5 格加长提亮
        val tickOuter = radius - 12f * density
        val majorLen = 7.2f * density
        val minorLen = 3.6f * density
        tickMajor.strokeWidth = 1.9f * density
        tickMinor.strokeWidth = 1.25f * density
        tickMajor.color = if (dark) Color.argb(150, 0, 0, 0) else Color.argb(155, 255, 255, 255)
        tickMinor.color = if (dark) Color.argb(74, 0, 0, 0) else Color.argb(72, 255, 255, 255)
        for (i in 0 until 60) {
            val a = Math.toRadians((i * 6 - 90).toDouble())
            val major = i % 5 == 0
            val ro = tickOuter
            val ri = ro - if (major) majorLen else minorLen
            val ca = cos(a).toFloat()
            val sa = sin(a).toFloat()
            canvas.drawLine(cx + ca * ri, cy + sa * ri, cx + ca * ro, cy + sa * ro, if (major) tickMajor else tickMinor)
        }

        // 进度弧：秒表顺时针增长（60 秒一圈），倒计时显示本分钟剩余弧（顺时针缩短）
        val f = if (running) fraction.coerceIn(0f, 1f) else fraction.coerceIn(0f, 1f)
        if (f > 0.004f) {
            val arcR = radius - 2.4f * density
            arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            arcPaint.strokeWidth = 3.1f * density
            arcPaint.color = if (dark) Color.argb(224, 20, 24, 32) else Color.argb(240, 255, 255, 255)
            val sweep = 360f * f
            canvas.drawArc(arcRect, -90f, sweep, false, arcPaint)
            val endA = Math.toRadians((-90f + sweep).toDouble())
            val px = cx + cos(endA).toFloat() * arcR
            val py = cy + sin(endA).toFloat() * arcR
            capPaint.color = arcPaint.color
            canvas.drawCircle(px, py, arcPaint.strokeWidth * 1.05f, capPaint)
        }
    }
}

// ---------------------------------------------------------------------------
// 沉浸实况窗面板：按卡片类型构建内容 + 每 400ms tick 实时刷新
// ---------------------------------------------------------------------------
internal class LiveWindowPanel(
    private val ctx: Context,
    private val cb: Callbacks,
) {
    interface Callbacks {
        fun onCollapse()
        fun onTogglePlay(card: IslandCard)
        fun onSkip(card: IslandCard, forward: Boolean)
        fun onOpenHost(card: IslandCard)
        /** v1.3.86 展开卡「打开导航」入口：走锁屏安全启动链路打开导航应用 */
        fun onOpenNavigation(card: IslandCard)
        /** v1.3.59 荣耀时钟：暂停/继续（转发通知动作按钮） */
        fun onClockToggle(card: IslandCard)
        /** v1.3.59 荣耀时钟：秒表复位（转发通知重置按钮） */
        fun onClockLap(card: IslandCard)
        fun onClockClose(card: IslandCard)
        /** v1.3.63 荣耀录音机：暂停/继续（转发通知动作按钮） */
        fun onRecorderToggle(card: IslandCard)
        /** v1.3.63 荣耀录音机：红色停止按钮（转发通知结束按钮） */
        fun onRecorderStop(card: IslandCard)
        /** v1.3.88 手电筒：滑杆拖动/点按调整亮度百分比 */
        fun onFlashlightBrightness(card: IslandCard, percent: Int)
        /** v1.3.88 手电筒：电源键关闭手电筒并收起卡片 */
        fun onFlashlightOff(card: IslandCard)
        /** v1.3.97 热点展开卡：关闭热点（转发系统通知「关闭」动作） */
        fun onHotspotOff(card: IslandCard)
        /** v1.3.97 热点展开卡：打开系统热点设置页 */
        fun onHotspotSettings(card: IslandCard)
        /** v1.3.99 免打扰展开卡：切换 允许闹钟响铃/允许日程提醒/允许媒体内容声音 */
        fun onDndToggle(card: IslandCard, toggle: DndToggle)
        /** v1.3.99 免打扰展开卡：关闭免打扰（转发系统通知原生「关闭」动作） */
        fun onDndOff(card: IslandCard)
        /** v1.3.99 免打扰展开卡：打开官方免打扰设置页 */
        fun onDndSettings(card: IslandCard)
        /** v1.4.9 导航展开卡：把真实地图 SurfaceView 嵌入占位容器，返回是否由宿主接管 */
        fun onNaviMapBind(container: FrameLayout, card: IslandCard): Boolean
        /** v1.4.9 导航展开卡销毁/切换：移除内嵌地图 SurfaceView 并释放服务 */
        fun onNaviMapDetach(container: FrameLayout)
    }

    val card = LiveGlassCardView(ctx)
    private val content = FrameLayout(ctx)
    // 形变期间盖在地图 SurfaceView 上的浅藕粉玻璃色遮罩：地图图层常驻不销毁，仅用遮罩避免形变时整块地图露出来
    private val mapCover = View(ctx).apply {
        setBackgroundColor(0xFFE2CCD6.toInt())
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }

    private var naviSlot: FrameLayout? = null
    private var naviHosted = false
    private var naviOpenBtn: View? = null
    private var naviInstructionTv: TextView? = null
    private var naviSubTv: TextView? = null
    private var naviArrow: TurnArrowView? = null
    private var boundCard: IslandCard? = null
    private var boundSig = ""
    private var boundIndex = 0
    private var boundTotal = 0
    private var textDark = false

    private var fg: Int = Color.WHITE
    private var fgSub: Int = Color.argb(188, 255, 255, 255)

    // 音乐实时刷新引用
    private var musicProgress: ProgressLineView? = null
    private var musicElapsed: TextView? = null
    private var musicTotal: TextView? = null
    private var musicStateTv: TextView? = null
    private var musicPlayBtn: ImageView? = null
    private var musicPlayDrawable: PlayPauseDrawable? = null
    private var musicPlaying = false
    private var musicArtTag = ""
    private var extraLineCount = 0
    private var genericHasProgress = false
    private var genericTitleTv: TextView? = null
    private var genericSubTv: TextView? = null
    private var genericClockTimeTv: TextView? = null
    private var lastClockTime = ""
    private val clockTimeRe = Regex("^\\d{1,2}[:：]\\d{2}([:：]\\d{2})?([.,]\\d{1,2})?$")
    // v1.3.29 时钟实况专属展开页引用
    private var clockDial: ClockDialView? = null
    private var clockTimeTv: TextView? = null
    private var clockFracTv: TextView? = null
    private var clockStatusTv: TextView? = null
    private var clockStatusDot: View? = null
    private var clockTitleTv: TextView? = null
    private var clockRightTv: TextView? = null
    private var clockBadge: ImageView? = null
    private var clockGlyph: ClockGlyphDrawable? = null
    private var clockFraction = 0f
    private var clockCountDown = false
    private var clockStatusRunning = true
    private var clockFinished = false
    private var clockActionBtn: ImageView? = null
    private var clockActionIcon: PlayPauseDrawable? = null
    private var clockLapBtn: ImageView? = null
    private var clockLapIcon: ClockLapDrawable? = null
    private var clockCloseBtn: ImageView? = null
    private var clockCloseIcon: ClockCloseDrawable? = null
    // v1.3.63 录音机专属展开卡片引用（运行计时 + 实时声波 + 暂停/继续/停止控制）
    private var recorderBadge: ImageView? = null
    private var recorderAppIcon: Drawable? = null
    private var recorderTitleTv: TextView? = null
    private var recorderTimeTv: TextView? = null
    private var recorderStatusTv: TextView? = null
    private var recorderStatusDot: View? = null
    private var recorderHeaderDot: View? = null
    private var recorderRightTv: TextView? = null
    private var recorderWave: RecorderWaveView? = null
    private var recorderActionBtn: ImageView? = null
    private var recorderActionIcon: PlayPauseDrawable? = null
    private var recorderStopBtn: ImageView? = null
    private var recorderStopIcon: RecorderStopDrawable? = null
    private var recorderPaused = false

    // v1.3.88 手电筒专属展开卡片引用（系统式大卡 + 横向大胶囊亮度滑杆）
    private var flashlightPercentTv: TextView? = null
    private var flashlightSlider: FlashlightSliderView? = null
    private var flashlightPowerBtn: View? = null
    private var flashlightPowerIcon: PowerGlyphDrawable? = null
    private var flashlightPowerLabel: TextView? = null
    private var flashlightLowIcon: SunGlyphDrawable? = null
    private var flashlightHighIcon: SunGlyphDrawable? = null
    private var flashlightLowTv: TextView? = null
    private var flashlightHighTv: TextView? = null
    private var flashlightDragging = false

    // v1.3.97 热点/网络共享专属展开卡引用（方案 A：信息仪表 + 实时迷你波形）
    private var hotspotTitleTv: TextView? = null
    private var hotspotSubTv: TextView? = null
    private var hotspotSharedNumTv: TextView? = null
    private var hotspotSharedUnitTv: TextView? = null
    private var hotspotSharedLabelTv: TextView? = null
    private var hotspotSpeedNumTv: TextView? = null
    private var hotspotSpeedUnitTv: TextView? = null
    private var hotspotSpeedLabelTv: TextView? = null
    private var hotspotSpark: HotspotSparkView? = null
    private var hotspotDurationTv: TextView? = null
    private var hotspotDevicesTv: TextView? = null
    private var hotspotOffBtn: View? = null
    private var hotspotSettingsBtn: View? = null
    private var hotspotOffIcon: PowerGlyphDrawable? = null
    private var hotspotSettingsIcon: GearGlyphDrawable? = null
    private var hotspotOffLabel: TextView? = null
    private var hotspotSettingsLabel: TextView? = null

    // v1.3.99 情景模式/免打扰专属展开卡引用（三开关控制 + 紧凑底部操作）
    private var dndTitleTv: TextView? = null
    private var dndSubTv: TextView? = null
    private var dndStatusPill: View? = null
    private var dndStatusTv: TextView? = null
    private var dndStatusDot: View? = null
    private var dndAlarmRow: View? = null
    private var dndReminderRow: View? = null
    private var dndMediaRow: View? = null
    private var dndAlarmSwitch: DndSwitchView? = null
    private var dndReminderSwitch: DndSwitchView? = null
    private var dndMediaSwitch: DndSwitchView? = null
    private var dndAlarmLabelTv: TextView? = null
    private var dndReminderLabelTv: TextView? = null
    private var dndMediaLabelTv: TextView? = null
    private var dndPanelBg: View? = null
    private var dndOffBtn: View? = null
    private var dndOffIcon: PowerGlyphDrawable? = null
    private var dndOffLabel: TextView? = null
    private var dndSettingsBtn: View? = null
    private var dndSettingsIcon: GearGlyphDrawable? = null
    private var dndSettingsLabel: TextView? = null
    private var dndSettingsArrow: TextView? = null
    private var dndDivider1: View? = null
    private var dndDivider2: View? = null
    private var dndRuleId: String? = null

    // v1.2.0 音乐锁屏同款全屏实况页
    private var pageGlass: LiveGlassCardView? = null
    private var pageHero: FrameLayout? = null
    private var pageTimeTv: TextView? = null
    private var pageScrim: View? = null

    init {
        // v1.3.0 回退为锁屏内联毛玻璃大卡（非全屏独立页面）：卡片保留原生玻璃底，时钟由 Controller 抬高缩小让位
        card.setPageMode(false)
        // v1.3.11 卡片空白区域不再消费触摸，让系统锁屏从 DOWN 起原生接管上滑（与时钟区域完全同源）
        card.isClickable = false
        card.isFocusable = false
        // 顺序：地图 SurfaceView 由宿主 addView(sv, 0) 插到最底层，其后是遮罩，最上面是内容
        card.addView(mapCover, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        card.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        content.isClickable = false
        content.isFocusable = false
    }

    /** v1.3.11 胶囊↔卡片一体化形变：按屏幕空间恒定圆角换算局部椭圆圆角，内容随形变渐显/渐隐 */
    fun setMorph(scaleX: Float, scaleY: Float, screenRadiusPx: Float, contentAlpha: Float) {
        val rx = screenRadiusPx / scaleX.coerceAtLeast(0.01f)
        val ry = screenRadiusPx / scaleY.coerceAtLeast(0.01f)
        card.setMorphClip(true, rx, ry)
        content.alpha = contentAlpha.coerceIn(0f, 1f)
    }

    fun clearMorph() {
        card.setMorphClip(false)
        content.alpha = 1f
    }

    /** 被动轻点（卡片本身不可点击）：交给 Controller 的 onOpenHost 处理 */
    fun dispatchClick() {
        cardClick()
    }

    /**
     * v1.3.59 被动轻点带坐标：命中时钟控制按钮时优先触发按钮，否则走整卡点击。
     * 卡片不消费系统触摸，按钮手势由被动路径按屏幕坐标命中，避免打开宿主。
     */
    fun dispatchClickAt(rawX: Float, rawY: Float) {
        // 免打扰三行开关：整行命中，行间紧密排列不做外扩，避免互相抢点击
        for (v in listOfNotNull(dndAlarmRow, dndAlarmSwitch, dndReminderRow, dndReminderSwitch, dndMediaRow, dndMediaSwitch)) {
            if (v.visibility != View.VISIBLE || v.width <= 0) continue
            val loc = IntArray(2)
            try { v.getLocationOnScreen(loc) } catch (_: Throwable) { continue }
            val sx = v.scaleX.coerceAtLeast(0.01f)
            val sy = v.scaleY.coerceAtLeast(0.01f)
            val left = loc[0].toFloat()
            val top = loc[1].toFloat()
            val right = left + v.width * sx
            val bottom = top + v.height * sy
            if (rawX >= left && rawX <= right && rawY >= top && rawY <= bottom) {
                val target = when (v) {
                    dndAlarmSwitch -> dndAlarmRow
                    dndReminderSwitch -> dndReminderRow
                    dndMediaSwitch -> dndMediaRow
                    else -> v
                }
                if (target?.isEnabled == true) target.performClick()
                return
            }
        }
        val pad = ldp(ctx, 6f)
        for (v in listOfNotNull(naviOpenBtn, clockLapBtn, clockActionBtn, clockCloseBtn, recorderActionBtn, recorderStopBtn, flashlightPowerBtn, hotspotOffBtn, hotspotSettingsBtn, dndOffBtn, dndSettingsBtn)) {
            if (v.visibility != View.VISIBLE || v.width <= 0) continue
            val loc = IntArray(2)
            try { v.getLocationOnScreen(loc) } catch (_: Throwable) { continue }
            val sx = v.scaleX.coerceAtLeast(0.01f)
            val sy = v.scaleY.coerceAtLeast(0.01f)
            val left = loc[0].toFloat()
            val top = loc[1].toFloat()
            val right = left + v.width * sx
            val bottom = top + v.height * sy
            if (rawX >= left - pad && rawX <= right + pad && rawY >= top - pad && rawY <= bottom + pad) {
                // v1.3.60：时钟控制按钮点击完全静音（不播放系统 click 音效）；禁用态直接吞掉点击
                if (v.isEnabled) {
                    v.performClick()
                }
                return
            }
        }
        // v1.3.88 手电筒滑杆：轻点直接跳到对应亮度
        if (isPointInFlashlightSlider(rawX, rawY)) {
            dragFlashlightSliderTo(rawX)
            return
        }
        cardClick()
    }

    private fun applyColors() {
        textDark = Island.isDarkForeground
        fg = if (textDark) Color.argb(242, 20, 24, 32) else Color.argb(246, 255, 255, 255)
        fgSub = if (textDark) Color.argb(170, 20, 24, 32) else Color.argb(190, 255, 255, 255)
        card.setTextDark(textDark)
        syncClockColors()
        syncRecorderColors()
        syncFlashlightColors()
        syncHotspotColors()
        syncDndColors()
    }

    private fun navLiveKey(c: IslandCard?): String? {
        val l = c?.live ?: return null
        if (!l.isNav) return null
        return l.pkg.ifBlank { l.key }
    }

    private fun signature(c: IslandCard, index: Int, total: Int): String = buildString {
        // 导航实况在列表中位置变化（别的通知插队）不重建整卡，避免地图 Surface 被拆掉重连
        if (navLiveKey(c) != null) append("nav|") else append(index).append('/').append(total).append('|')
        append(c.id).append('|').append(c.tier).append('|')
        // 时钟/录音计时每秒更新，不在签名里触发整页重建，由 update() 原地刷新时间文本
        val pkg = c.notif?.sbn?.packageName
        val clockCard = pkg == "com.hihonor.deskclock"
        val recorderCard = pkg == RecorderSupport.PKG
        val flashlightCard = c.flashlight != null
        val hotspotCard = c.isHotspot
        val dndCard = c.isDnd
        if (flashlightCard) append("fl|").append(c.flashlight?.on)
        else if (hotspotCard) append("hs|").append(c.notif?.sbn?.key)
        else if (dndCard) append("dnd|").append(c.notif?.sbn?.key)
        else if (!clockCard && !recorderCard && c.live == null && c.feed == null) append(c.title).append('|').append(c.subtitle).append('|')
        else if (clockCard) append("clk|").append(c.title).append('|').append(c.clock?.countDown == true)
        else append("rec|").append(c.recorder?.paused == true).append('|').append(c.secret)
        val f = c.feed
        if (f != null) append(f.hashCode())
        val l = c.live
        if (l != null) {
            append(l.key).append(l.isNav)
            // v1.6.0 导航实况的转向指令/剩余里程每几秒变化：不参与签名，避免整卡重建导致地图 Surface 被拆掉重连（闪一下才出图）
            if (!l.isNav) append(l.title).append(l.subtitle)
        }
        val n = c.notif
        if (n != null) {
            append(n.sbn.key)
            // 热点/免打扰通知正文随状态刷新，不进入签名，改由 update() 原地更新指标/开关
            val liveNav = c.live?.isNav == true
            if (!hotspotCard && !dndCard && !liveNav) append(n.title).append(n.text)
        }
    }

    /** v1.6.4 原地刷新当前绑定卡片（保持 index/total 不变，避免亮屏瞬间误触发整卡重建拆掉地图 Surface） */
    fun refreshBound(cardData: IslandCard) {
        update(cardData, boundIndex, boundTotal)
    }

    fun bind(cardData: IslandCard, index: Int, total: Int) {
        applyColors()
        naviHosted = false
        mapCover.visibility = View.GONE
        card.setBareGlassMode(cardData.feed?.type == "nav" || cardData.live?.isNav == true)
        boundCard = cardData
        boundIndex = index
        boundTotal = total
        boundSig = signature(cardData, index, total)
        naviSlot?.let { oldSlot -> try { cb.onNaviMapDetach(oldSlot) } catch (_: Throwable) {} }
        naviSlot = null
        naviOpenBtn = null; naviInstructionTv = null; naviSubTv = null; naviArrow = null
        content.removeAllViews()
        musicProgress = null; musicElapsed = null; musicTotal = null; musicStateTv = null
        musicPlayBtn = null; musicPlayDrawable = null; musicArtTag = ""
        extraLineCount = 0; genericHasProgress = false
        genericTitleTv = null; genericSubTv = null; genericClockTimeTv = null; lastClockTime = ""
        clockDial = null; clockTimeTv = null; clockFracTv = null; clockStatusTv = null; clockStatusDot = null
        clockTitleTv = null; clockRightTv = null; clockBadge = null; clockGlyph = null; clockFraction = 0f
        clockFinished = false; clockActionBtn = null; clockLapBtn = null; clockCloseBtn = null
        clockActionIcon = null; clockLapIcon = null; clockCloseIcon = null
        recorderBadge = null; recorderAppIcon = null; recorderTitleTv = null; recorderTimeTv = null
        recorderStatusTv = null; recorderStatusDot = null; recorderHeaderDot = null; recorderRightTv = null
        recorderWave = null; recorderActionBtn = null; recorderActionIcon = null
        recorderStopBtn = null; recorderStopIcon = null; recorderPaused = false
        flashlightPercentTv = null; flashlightSlider = null; flashlightPowerBtn = null
        flashlightPowerIcon = null; flashlightPowerLabel = null
        flashlightLowIcon = null; flashlightHighIcon = null; flashlightLowTv = null; flashlightHighTv = null
        flashlightDragging = false
        hotspotTitleTv = null; hotspotSubTv = null; hotspotSharedNumTv = null; hotspotSharedUnitTv = null
        hotspotSharedLabelTv = null; hotspotSpeedNumTv = null; hotspotSpeedUnitTv = null; hotspotSpeedLabelTv = null
        hotspotSpark = null; hotspotDurationTv = null; hotspotDevicesTv = null
        hotspotOffBtn = null; hotspotSettingsBtn = null; hotspotOffIcon = null; hotspotSettingsIcon = null
        hotspotOffLabel = null; hotspotSettingsLabel = null
        dndTitleTv = null; dndSubTv = null; dndStatusPill = null; dndStatusTv = null; dndStatusDot = null
        dndAlarmRow = null; dndReminderRow = null; dndMediaRow = null
        dndAlarmSwitch = null; dndReminderSwitch = null; dndMediaSwitch = null
        dndAlarmLabelTv = null; dndReminderLabelTv = null; dndMediaLabelTv = null
        dndPanelBg = null; dndOffBtn = null; dndOffIcon = null; dndOffLabel = null
        dndSettingsBtn = null; dndSettingsIcon = null; dndSettingsLabel = null; dndSettingsArrow = null
        dndDivider1 = null; dndDivider2 = null
        dndRuleId = null
        pageGlass = null; pageHero = null; pageTimeTv = null; pageScrim = null
        val feed = cardData.feed
        when {
            feed != null && feed.type == "nav" -> buildNav(feed, index, total)
            cardData.tier == CardTier.MUSIC && cardData.media != null -> buildMusic(cardData)
            cardData.notif?.sbn?.packageName == "com.hihonor.deskclock" -> buildClockLive(cardData, index, total)
            cardData.notif?.sbn?.packageName == RecorderSupport.PKG -> buildRecorderLive(cardData, index, total)
            cardData.flashlight != null -> buildFlashlightLive(cardData, index, total)
            cardData.isHotspot -> buildHotspotLive(cardData, index, total)
            cardData.isDnd -> buildDndLive(cardData, index, total)
            feed != null -> buildFeedLive(cardData, feed, index, total)
            cardData.live != null -> buildDynamicLive(cardData, cardData.live, index, total)
            else -> buildGenericLive(cardData, index, total)
        }
        if (cardData.tier == CardTier.MUSIC) updateMusicProgress(cardData)
    }

    /** tick 每 400ms 调用：内容签名变化才重建；音乐进度/播放态原地刷新 */
    fun update(cardData: IslandCard, index: Int, total: Int) {
        applyColors()
        val oldCard = boundCard
        val newNavKey = navLiveKey(cardData)
        val sameNav = newNavKey != null && newNavKey == navLiveKey(oldCard)
        boundCard = cardData
        pageTimeTv?.let { tv ->
            val t = formatLockTime()
            if (tv.text?.toString() != t) tv.text = t
        }
        val sig = signature(cardData, index, total)
        val needBind = sig != boundSig || index != boundIndex || total != boundTotal
        boundIndex = index
        boundTotal = total
        if (needBind) {
            if (sameNav) {
                // 同一地图的导航卡原地刷新，保留已就绪的地图 Surface 和底部控制条，避免闪一下/卡顿
                boundSig = sig
                refreshNavLive(cardData.live!!)
                return
            }
            bind(cardData, index, total)
            return
        }
        val pkgNow = cardData.notif?.sbn?.packageName
        if (pkgNow == "com.hihonor.deskclock") {
            refreshClockText(SystemClock.elapsedRealtime())
        } else if (pkgNow == RecorderSupport.PKG) {
            refreshRecorderText(SystemClock.elapsedRealtime())
        } else if (cardData.flashlight != null) {
            refreshFlashlight()
        } else if (cardData.isHotspot) {
            refreshHotspot(cardData)
        } else if (cardData.isDnd) {
            refreshDnd()
        }
        cardData.live?.takeIf { it.isNav }?.let { refreshNavLive(it) }
        if (cardData.tier == CardTier.MUSIC) updateMusicProgress(cardData)
    }

    private fun clockPrimaryColor(): Int =
        if (textDark) Color.argb(242, 20, 24, 32) else Color.argb(248, 255, 255, 255)

    private fun clockSecondaryColor(): Int =
        if (textDark) Color.argb(178, 20, 24, 32) else Color.argb(172, 255, 255, 255)

    private fun clockBadgeBg(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (textDark) Color.argb(30, 0, 0, 0) else Color.argb(28, 255, 255, 255))
        setStroke(
            ldp(ctx, 0.9f).toInt().coerceAtLeast(1),
            if (textDark) Color.argb(58, 0, 0, 0) else Color.argb(78, 255, 255, 255)
        )
    }

    private fun clockStatusDotBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(
            when {
                active -> Color.argb(238, 143, 223, 115)
                textDark -> Color.argb(96, 20, 24, 32)
                else -> Color.argb(112, 255, 255, 255)
            }
        )
    }

    private fun syncClockColors() {
        val primary = clockPrimaryColor()
        clockTitleTv?.setTextColor(primary)
        clockTimeTv?.setTextColor(primary)
        clockFracTv?.setTextColor(withAlpha(primary, 0.74f))
        clockStatusTv?.setTextColor(if (clockStatusRunning) primary else withAlpha(primary, 0.70f))
        clockRightTv?.setTextColor(clockSecondaryColor())
        clockGlyph?.setTintColor(primary)
        clockBadge?.background = clockBadgeBg()
        clockStatusDot?.background = clockStatusDotBg(clockStatusRunning)
        clockDial?.setClockData(clockCountDown, clockFraction, clockStatusRunning, textDark)
        // v1.3.59 展开卡片控制按钮：运行/暂停图标、复位可用态
        val running = clockStatusRunning
        clockActionIcon?.let { ic ->
            ic.setTintColor(primary)
            ic.setPlaying(running)
        }
        val actionOn = !clockFinished
        clockActionBtn?.let { b ->
            b.isEnabled = actionOn
            b.alpha = if (actionOn) 1f else 0.30f
            b.contentDescription = if (clockFinished) "已结束" else if (running) "暂停" else "继续"
        }
        // v1.3.60：秒表左侧改为间隔（计次），仅运行中可用；右侧新增直接关闭按钮（倒计时/秒表均有）
        clockLapIcon?.setTintColor(primary)
        clockLapBtn?.let { b ->
            val on = !clockCountDown && running && !clockFinished
            b.isEnabled = on
            b.alpha = if (on) 1f else 0.30f
            b.contentDescription = "间隔"
        }
        clockCloseIcon?.setTintColor(primary)
        clockCloseBtn?.let { b ->
            b.isEnabled = true
            b.alpha = 0.88f
            b.contentDescription = if (clockCountDown) "关闭倒计时" else "关闭秒表"
        }
    }

    private fun recorderStatusDotBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(
            when {
                active -> Color.rgb(255, 74, 61)
                textDark -> Color.argb(96, 20, 24, 32)
                else -> Color.argb(132, 255, 255, 255)
            }
        )
    }

    private fun syncRecorderColors() {
        val primary = clockPrimaryColor()
        recorderTitleTv?.setTextColor(primary)
        recorderTimeTv?.setTextColor(primary)
        recorderStatusTv?.setTextColor(if (recorderPaused) withAlpha(primary, 0.68f) else primary)
        recorderRightTv?.setTextColor(clockSecondaryColor())
        recorderStatusDot?.background = recorderStatusDotBg(!recorderPaused)
        recorderHeaderDot?.background = recorderStatusDotBg(!recorderPaused)
        recorderActionIcon?.let { ic ->
            ic.setTintColor(primary)
            ic.setPlaying(!recorderPaused)
        }
        recorderActionBtn?.let { b ->
            b.isEnabled = true
            b.alpha = 1f
            b.contentDescription = if (recorderPaused) "继续" else "暂停"
        }
        recorderStopIcon?.setTintColor(Color.WHITE)
        recorderStopBtn?.let { b ->
            b.isEnabled = true
            b.alpha = 1f
            b.contentDescription = "结束录音"
        }
        recorderWave?.let { w ->
            w.setColors(
                bar = if (textDark) Color.argb(204, 20, 24, 32) else Color.argb(216, 255, 255, 255),
                accent = if (textDark) Color.rgb(230, 68, 54) else Color.rgb(255, 74, 61)
            )
            w.setRunning(!recorderPaused)
        }
    }

    private fun syncFlashlightColors() {
        val primary = clockPrimaryColor()
        val dim = withAlpha(primary, 0.64f)
        flashlightPercentTv?.setTextColor(primary)
        flashlightPowerLabel?.setTextColor(withAlpha(primary, 0.84f))
        flashlightLowTv?.setTextColor(dim)
        flashlightHighTv?.setTextColor(dim)
        flashlightLowIcon?.setTintColor(dim)
        flashlightHighIcon?.setTintColor(dim)
        flashlightPowerIcon?.setTintColor(primary)
        flashlightPowerBtn?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ldp(ctx, 18f)
            setColor(if (textDark) Color.argb(26, 0, 0, 0) else Color.argb(46, 255, 255, 255))
            setStroke(
                ldpI(ctx, 1).coerceAtLeast(1),
                if (textDark) Color.argb(60, 0, 0, 0) else Color.argb(88, 255, 255, 255)
            )
        }
        flashlightSlider?.setStyleColors(
            fillTop = Color.rgb(248, 244, 238),
            fillBottom = Color.rgb(233, 229, 223),
            empty = if (textDark) Color.argb(58, 0, 0, 0) else Color.argb(84, 12, 8, 12),
            stroke = if (textDark) Color.argb(46, 0, 0, 0) else Color.argb(54, 255, 255, 255),
        )
    }

    private fun flashlightPercentText(percent: Int): CharSequence {
        val p = percent.coerceIn(1, 100)
        val sb = SpannableStringBuilder(p.toString())
        val start = sb.length
        sb.append("%")
        sb.setSpan(RelativeSizeSpan(0.64f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    /** v1.3.88 手电筒亮度原地刷新：只更新百分比文字与滑杆填充，不重建整页 */
    fun refreshFlashlight(): Boolean {
        val c = boundCard
        if (c == null || c.flashlight == null) return false
        val info = FlashlightSupport.state
        val pct = info.percent.coerceIn(1, 100)
        flashlightPercentTv?.let { tv ->
            val want = "$pct%"
            if (tv.text?.toString() != want) tv.text = flashlightPercentText(pct)
            tv.contentDescription = "亮度 $pct%"
        }
        if (!flashlightDragging) flashlightSlider?.setProgressFraction(pct / 100f)
        syncFlashlightColors()
        return info.on
    }

    fun isPointInFlashlightSlider(rawX: Float, rawY: Float): Boolean {
        val s = flashlightSlider ?: return false
        if (boundCard?.flashlight == null || s.visibility != View.VISIBLE || s.width <= 0) return false
        val loc = IntArray(2)
        try { s.getLocationOnScreen(loc) } catch (_: Throwable) { return false }
        val padX = ldp(ctx, 16f)
        val padY = ldp(ctx, 26f)
        return rawX >= loc[0] - padX && rawX <= loc[0] + s.width + padX &&
            rawY >= loc[1] - padY && rawY <= loc[1] + s.height + padY
    }

    /** v1.3.88 滑杆拖动/点按：按屏幕横坐标映射百分比，立即刷新本地 UI 并通知 SystemUI 调光 */
    fun dragFlashlightSliderTo(rawX: Float) {
        val s = flashlightSlider ?: return
        val c = boundCard ?: return
        if (c.flashlight == null || s.width <= 0) return
        val loc = IntArray(2)
        try { s.getLocationOnScreen(loc) } catch (_: Throwable) { return }
        val f = ((rawX - loc[0].toFloat()) / s.width.toFloat()).coerceIn(0f, 1f)
        val pct = (f * 100f).roundToInt().coerceIn(1, 100)
        flashlightDragging = true
        s.setProgressFraction(pct / 100f)
        flashlightPercentTv?.let { tv ->
            tv.text = flashlightPercentText(pct)
            tv.contentDescription = "亮度 $pct%"
        }
        cb.onFlashlightBrightness(c, pct)
    }

    fun endFlashlightSliderDrag() {
        flashlightDragging = false
        refreshFlashlight()
    }

    private fun fitClockTimeText(tv: TextView, text: String) {
        if (text.isEmpty()) return
        // v1.3.30 主数据（MM:SS）改放表盘内侧，宽度必须约束在刻度内圈之内，避免压到进度弧
        val dialPx = clockDial?.let { min(it.width, it.height) }?.takeIf { it > 0 } ?: ldpI(ctx, 190)
        val maxW = (dialPx * 0.76f).coerceAtLeast(ldpI(ctx, 92).toFloat())
        val base = when {
            text.length <= 4 -> 54f
            text.length <= 5 -> 48f
            text.length <= 6 -> 42f
            text.length <= 7 -> 36f
            else -> 30f
        }
        val candidates = floatArrayOf(base, base - 3f, base - 6f, base - 9f, base - 12f, base - 15f, base - 18f)
        var chosen = candidates.last()
        for (sp in candidates) {
            tv.textSize = sp
            if (tv.paint.measureText(text) <= maxW) { chosen = sp; break }
        }
        tv.textSize = chosen
    }

    private fun fitClockFracText(tv: TextView, text: String) {
        if (text.isEmpty()) return
        val mainSp = clockTimeTv?.textSize?.let { it / ctx.resources.displayMetrics.scaledDensity } ?: 48f
        tv.textSize = (mainSp * 0.44f).coerceIn(17f, 24f)
    }

    private fun clockFractionFromText(text: String, countDown: Boolean): Float {
        val t = text.trim()
        val frac = Regex("(\\d{1,2})[.,](\\d{1,2})$").find(t)
        if (!countDown && frac != null) {
            val base = frac.groupValues[1].toFloatOrNull() ?: return 0f
            val cs = frac.groupValues[2].padEnd(2, '0').take(2).toFloatOrNull() ?: 0f
            return ((base + cs / 100f) / 60f).coerceIn(0f, 1f)
        }
        val m = Regex("(\\d{1,2})(?:[.,]\\d+)?$").find(t) ?: return 0f
        val sec = m.groupValues[1].toFloatOrNull() ?: return 0f
        return (sec / 60f).coerceIn(0f, 1f)
    }

    /** v1.3.25 原地刷新展开大卡里的荣耀时钟秒表/倒计时完整时间；v1.3.29 同步表盘弧线与状态 */
    fun refreshClockText(now: Long = SystemClock.elapsedRealtime()): Boolean {
        val card = boundCard ?: return false
        if (card.notif?.sbn?.packageName != "com.hihonor.deskclock") return false
        val key = card.notif?.sbn?.key ?: card.id
        val shown = DeskClockText.display(key, card.clock, card.subtitle, now)
        if (shown.isNotEmpty()) lastClockTime = shown
        val title = card.title
        genericTitleTv?.let { tv -> if (tv.text?.toString() != title) tv.text = title }
        genericSubTv?.let { tv -> if (shown.isNotEmpty() && tv.text?.toString() != shown) tv.text = shown }
        genericClockTimeTv?.let { tv -> if (shown.isNotEmpty() && tv.text?.toString() != shown) tv.text = shown }

        val clock = card.clock
        val countDown = clock?.countDown == true || title.contains("倒计时")
        clockCountDown = countDown
        val running = clock != null && clock.chronometerVisible && clock.base > 0L
        var statusText: String
        var active = running
        var newFraction = clockFraction
        if (clock == null) {
            statusText = if (countDown) "正在倒计时" else "正在计时"
            active = true
            if (newFraction <= 0f) newFraction = clockFractionFromText(shown, countDown)
        } else if (running) {
            if (countDown) {
                val remain = clock.base - now
                if (remain <= 0L) {
                    statusText = "时间到"
                    active = false
                    newFraction = 0f
                } else {
                    statusText = "正在倒计时"
                    newFraction = ((remain % 60000L).toFloat() / 60000f).coerceIn(0f, 1f)
                }
            } else {
                val elapsed = (now - clock.base).coerceAtLeast(0L)
                statusText = "正在计时"
                newFraction = ((elapsed % 60000L).toFloat() / 60000f).coerceIn(0f, 1f)
            }
        } else {
            statusText = "已暂停"
            active = false
            if (newFraction <= 0f) newFraction = clockFractionFromText(shown, countDown)
        }
        clockFraction = newFraction
        clockStatusRunning = active
        clockFinished = countDown && statusText == "时间到" 
        // v1.3.30 秒表 `MM:SS.cc` 拆分：主数据 MM:SS 大号加粗居中，百分秒作为小号副数据显示在下方，保证不越出表盘刻度
        val fracMatch = Regex("^(.+?)([.,]\\d{1,2})$").find(shown)
        val mainShown = fracMatch?.groupValues?.get(1) ?: shown
        val fracShown = fracMatch?.groupValues?.get(2) ?: ""
        clockTimeTv?.let { tv ->
            if (tv.text?.toString() != mainShown) {
                tv.setTextColor(clockPrimaryColor())
                tv.text = mainShown
            }
            fitClockTimeText(tv, mainShown)
        }
        clockFracTv?.let { tv ->
            if (fracShown.isEmpty()) {
                if (tv.visibility != View.GONE) tv.visibility = View.GONE
            } else {
                if (tv.visibility != View.VISIBLE) tv.visibility = View.VISIBLE
                if (tv.text?.toString() != fracShown) tv.text = fracShown
                fitClockFracText(tv, fracShown)
            }
        }
        clockStatusTv?.let { tv ->
            if (tv.text?.toString() != statusText) tv.text = statusText
        }
        syncClockColors()
        return true
    }

    /** v1.3.63 原地刷新录音展开卡片的计时、状态、按钮与声波；通知行状态即时读取，暂停/继续无需重建 */
    fun refreshRecorderText(now: Long = SystemClock.elapsedRealtime()): Boolean {
        val card = boundCard ?: return false
        if (card.notif?.sbn?.packageName != RecorderSupport.PKG) return false
        val secret = card.secret
        val info = if (secret) null else (RecorderSupport.read(card.notif?.rowView) ?: card.recorder)
        val paused = if (secret) false else info?.paused == true
        val shown = if (secret) "" else RecorderSupport.display(info, card.subtitle, now).ifEmpty { "00:00" }
        recorderPaused = paused
        recorderTimeTv?.let { tv ->
            if (shown.isNotEmpty() && tv.text?.toString() != shown) tv.text = shown
        }
        recorderTitleTv?.let { tv ->
            val t = if (paused) "已暂停" else "录音中"
            if (tv.text?.toString() != t) tv.text = t
        }
        recorderStatusTv?.let { tv ->
            val t = if (paused) "已暂停" else "正在录音"
            if (tv.text?.toString() != t) tv.text = t
        }
        syncRecorderColors()
        return true
    }

    /** v1.2.7 ColorOS 锁屏岛式分层入场：主卡与毛玻璃信息卡轻微错峰上浮 */
    fun playPageEnterAnimation() {
        // 内联大卡没有全屏页 hero/glass 分层；由 Controller 对整卡做缩放淡入
        val hero = pageHero ?: return
        val glass = pageGlass ?: return
        try {
            hero.animate().cancel()
            glass.animate().cancel()
            hero.alpha = 0f
            hero.translationY = ldp(ctx, 16f)
            hero.scaleX = 0.965f
            hero.scaleY = 0.965f
            glass.alpha = 0f
            glass.translationY = ldp(ctx, 28f)
            val ip = android.view.animation.PathInterpolator(0.18f, 1f, 0.3f, 1f)
            hero.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(40L).setDuration(360L).setInterpolator(ip).start()
            glass.animate().alpha(1f).translationY(0f)
                .setStartDelay(95L).setDuration(400L).setInterpolator(ip).start()
        } catch (_: Throwable) {}
    }

    fun resetPageTransforms() {
        try {
            pageHero?.animate()?.cancel()
            pageGlass?.animate()?.cancel()
            pageHero?.let { it.alpha = 1f; it.translationY = 0f; it.scaleX = 1f; it.scaleY = 1f }
            pageGlass?.let { it.alpha = 1f; it.translationY = 0f }
        } catch (_: Throwable) {}
    }

    fun currentBoundId(): String? = boundCard?.id

    /** 当前导航卡的真实地图宿主是否仍贴在卡片容器上 */
    fun isNaviHosted(): Boolean = naviHosted && naviSlot === card

    /** 形变期间显示/隐藏地图遮罩（地图 Surface 全程保持可见，不销毁 Surface 避免重贴 SurfacePackage 后黑图） */
    fun showMapCover(show: Boolean) {
        val want = if (show) View.VISIBLE else View.GONE
        if (mapCover.visibility != want) mapCover.visibility = want
    }

    /** 当前绑定卡片的推荐高度（dp），由 Controller.positionLiveCard 读取后与可用空间取小 */
    fun preferredHeightDp(): Int {
        val c = boundCard ?: return 340
        if (c.flashlight != null) return 300
        if (c.isHotspot) return 276
        if (c.isDnd) return 254
        if (c.tier == CardTier.MUSIC && c.media != null) return 364
        val f = c.feed
        if (f != null) return when (f.type) {
            "nav" -> 458
            "delivery", "ride", "flight" -> 340
            else -> 316
        }
        if (c.live != null) return if (c.live.isNav) 400 else 282 + extraLineCount * 23
        if (c.notif?.sbn?.packageName == RecorderSupport.PKG) return 338
        return 278 + extraLineCount * 23 + (if (genericHasProgress) 26 else 0)
    }

    // ===================== v1.2.0 音乐锁屏同款全屏实况页 =====================
    private fun formatLockTime(): String =
        SimpleDateFormat("HH:mm  M月d日 EEE", Locale.CHINA).format(Date())

    private fun shadeColor(color: Int, f: Float, base: Int = 10): Int {
        val r = (base + Color.red(color) * f).toInt().coerceIn(0, 255)
        val g = (base + Color.green(color) * f).toInt().coerceIn(0, 255)
        val b = (base + Color.blue(color) * f + 6).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun cardClick() {
        // 导航卡只认「打开导航」按钮：误触地图/卡片空白区域不再收起卡片页或跳转宿主
        val c = boundCard ?: return
        if (c.feed?.type == "nav" || c.live?.isNav == true) return
        cb.onOpenHost(c)
    }

    private fun buildPage(cardData: IslandCard, index: Int, total: Int) {
        val dm = ctx.resources.displayMetrics
        val screenHdp = (dm.heightPixels / dm.density).toInt().coerceAtLeast(680)
        // v1.2.2 全屏页自 y=0 起铺（顶部沉浸）：保持时间/主卡在屏幕上的绝对位置不变，仅把毛玻璃遮罩延伸到状态栏区域
        // v1.2.7 精确样式：顶部大号单行时间 → 大圆角地图主卡 → 毛玻璃信息卡
        val heroTop = 160
        val heroH = (screenHdp * 0.43f).toInt().coerceIn(315, 352)
        val glassTop = heroTop + heroH + 18

        val page = FrameLayout(ctx)
        val scrim = View(ctx).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x3D000000, 0x56000000, 0x64000000, 0x4C000000, 0x00000000)
            )
        }
        pageScrim = scrim
        page.addView(scrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val timeTv = liveLabel(ctx, formatLockTime(), 30f, Color.WHITE, medium = true).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.01f
            setShadowLayer(6f, 0f, 1f, 0x55000000)
        }
        pageTimeTv = timeTv
        page.addView(timeTv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 42)).apply {
            gravity = Gravity.TOP
            topMargin = ldpI(ctx, 84)
        })

        val hero = FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 30f)
                setColor(0x33000000)
            }
            clipToOutline = true
            outlineProvider = roundOutlineProvider(ldp(ctx, 30f))
            isClickable = true
            setOnClickListener { cardClick() }
        }
        pageHero = hero
        page.addView(hero, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, heroH)).apply {
            gravity = Gravity.TOP
            topMargin = ldpI(ctx, heroTop)
            leftMargin = ldpI(ctx, 16)
            rightMargin = ldpI(ctx, 16)
        })

        val glass = LiveGlassCardView(ctx).apply {
            cornerRadiusPx = ldp(ctx, 28f)
            setTextDark(false)
            isClickable = true
            setOnClickListener { cardClick() }
        }
        pageGlass = glass
        page.addView(glass, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP
            topMargin = ldpI(ctx, glassTop)
            leftMargin = ldpI(ctx, 16)
            rightMargin = ldpI(ctx, 16)
        })

        val feed = cardData.feed
        when {
            cardData.tier == CardTier.MUSIC && cardData.media != null -> {
                buildPageMusicHero(cardData)
                buildPageMusicGlass(cardData, index, total)
            }
            feed != null -> {
                buildPageFeedHero(cardData, feed)
                buildPageFeedGlass(cardData, feed, index, total)
            }
            cardData.live != null -> {
                buildPageDynamicHero(cardData, cardData.live)
                buildPageDynamicGlass(cardData, cardData.live, index, total)
            }
            else -> {
                buildPageGenericHero(cardData)
                buildPageGenericGlass(cardData, index, total)
            }
        }
        content.addView(page, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun buildPageMusicHero(cardData: IslandCard) {
        val hero = pageHero ?: return
        val bmp = cardData.media?.let { loadAlbumBitmap(ctx, it) }
        if (bmp != null) {
            val art = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(bmp)
            }
            hero.addView(art, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        } else {
            hero.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF2A3142.toInt(), 0xFF1A1F2B.toInt(), 0xFF10131A.toInt())
            ).apply { cornerRadius = ldp(ctx, 28f) }
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val ic = bigIconDrawable(cardData, null)
                setImageDrawable(ic)
                background = GradientDrawable().apply { cornerRadius = ldp(ctx, 34f); setColor(0x26FFFFFF) }
                setPadding(ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26))
            }
            hero.addView(iv, FrameLayout.LayoutParams(ldpI(ctx, 156), ldpI(ctx, 156), Gravity.CENTER))
        }
    }

    private fun buildPageMusicGlass(cardData: IslandCard, index: Int, total: Int) {
        val playing = cardData.media?.playbackState?.state == PlaybackState.STATE_PLAYING
        musicPlaying = playing
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 12), ldpI(ctx, 20), ldpI(ctx, 12))
        }
        col.addView(
            liveLabel(ctx, cardData.title.ifEmpty { "正在播放" }, 20f, Color.WHITE, medium = true).apply {
                gravity = Gravity.CENTER
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        col.addView(
            liveLabel(ctx, cardData.subtitle, 13.5f, Color.argb(190, 255, 255, 255)).apply {
                gravity = Gravity.CENTER
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ldpI(ctx, 2), 0, 0)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        val prog = ProgressLineView(ctx).apply { accent = 0xFF4C9BFF.toInt() }
        musicProgress = prog
        col.addView(prog, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 20)).apply {
            topMargin = ldpI(ctx, 8)
        })
        val times = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val el = liveLabel(ctx, "00:00", 11f, Color.argb(170, 255, 255, 255))
        val tot = liveLabel(ctx, "00:00", 11f, Color.argb(170, 255, 255, 255))
        musicElapsed = el; musicTotal = tot
        times.addView(el, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        times.addView(tot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(times, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val ctrl = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, ldpI(ctx, 8), 0, ldpI(ctx, 2))
        }
        fun btn(drawable: Drawable, sizeDp: Int, bgAlpha: Int, onClick: () -> Unit): ImageView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(bgAlpha, 255, 255, 255)) }
            setPadding(ldpI(ctx, 10), ldpI(ctx, 10), ldpI(ctx, 10), ldpI(ctx, 10))
            setImageDrawable(drawable)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
        val prev = btn(SkipDrawable(false), 44, 30) { boundCard?.let { cb.onSkip(it, false) } }
        val play = btn(PlayPauseDrawable(playing), 54, 56) { boundCard?.let { cb.onTogglePlay(it) } }
        val next = btn(SkipDrawable(true), 44, 30) { boundCard?.let { cb.onSkip(it, true) } }
        musicPlayBtn = play
        musicPlayDrawable = play.drawable as? PlayPauseDrawable
        ctrl.addView(prev, LinearLayout.LayoutParams(ldpI(ctx, 44), ldpI(ctx, 44)))
        ctrl.addView(play, LinearLayout.LayoutParams(ldpI(ctx, 54), ldpI(ctx, 54)).apply {
            leftMargin = ldpI(ctx, 22); rightMargin = ldpI(ctx, 22)
        })
        ctrl.addView(next, LinearLayout.LayoutParams(ldpI(ctx, 44), ldpI(ctx, 44)))
        col.addView(ctrl, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val hint = (if (total > 1) "${index + 1}/$total · " else "") + "点按封面进入音乐锁屏"
        col.addView(
            liveLabel(ctx, hint, 10.5f, Color.argb(135, 255, 255, 255)).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ldpI(ctx, 4)
            }
        )
        pageGlass?.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    // ---------- 外部实况全屏页（配送/行程/航班/通用） ----------
    private fun buildHeroGlyphTile(icon: Drawable?, accent: Int) {
        val hero = pageHero ?: return
        hero.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(shadeColor(accent, 0.42f, 16), shadeColor(accent, 0.20f, 12), 0xFF0F121A.toInt())
        ).apply { cornerRadius = ldp(ctx, 28f) }
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            if (icon != null) setImageDrawable(icon) else setImageDrawable(FeedGlyphDrawable("generic", accent))
            background = GradientDrawable().apply { cornerRadius = ldp(ctx, 30f); setColor(0x2AFFFFFF) }
            setPadding(ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26))
        }
        hero.addView(iv, FrameLayout.LayoutParams(ldpI(ctx, 132), ldpI(ctx, 132), Gravity.CENTER))
    }

    private fun buildPageFeedHero(cardData: IslandCard, feed: LiveFeed.Feed) {
        buildHeroGlyphTile(bigIconDrawable(cardData, feed), feedAccent(feed))
    }

    private fun buildPageDynamicHero(cardData: IslandCard, live: DynamicLiveItem) {
        val accent = if (live.brandColor != 0) live.brandColor else 0xFF5677FC.toInt()
        buildHeroGlyphTile(bigIconDrawable(cardData, null), accent)
    }

    private fun buildPageGenericHero(cardData: IslandCard) {
        if (cardData.notif?.sbn?.packageName == "com.hihonor.deskclock") {
            val valid = cardData.subtitle.takeIf { clockTimeRe.matches(it) }
            if (valid != null) lastClockTime = valid
            val tv = liveLabel(ctx, valid ?: lastClockTime.ifEmpty { "--:--" }, 74f, Color.WHITE, medium = true).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0.02f
                setShadowLayer(8f, 0f, 2f, 0x55000000)
                maxLines = 1
                isSingleLine = true
            }
            genericClockTimeTv = tv
            pageHero?.addView(tv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
            return
        }
        buildHeroGlyphTile(bigIconDrawable(cardData, null), 0xFF5677FC.toInt())
    }

    private fun buildGlassFooter(col: LinearLayout, leftText: String, index: Int, total: Int) {
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 2), ldpI(ctx, 8), ldpI(ctx, 2), 0)
        }
        footer.addView(
            liveLabel(ctx, leftText, 11f, Color.argb(170, 255, 255, 255)).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (total > 1) {
            footer.addView(liveLabel(ctx, "${index + 1}/$total", 10.5f, Color.argb(140, 255, 255, 255)))
        }
        col.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun buildPageFeedGlass(cardData: IslandCard, feed: LiveFeed.Feed, index: Int, total: Int) {
        val accent = feedAccent(feed)
        val appName = feedAppName(ctx, feed)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 14), ldpI(ctx, 18), ldpI(ctx, 12))
        }
        col.addView(
            liveLabel(ctx, feed.title.ifEmpty { feed.kindLabel + "进行中" }, 20f, Color.WHITE, medium = true).apply {
                gravity = Gravity.CENTER
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        val sub = feed.subtitle.ifEmpty { feed.badge }
        if (sub.isNotEmpty()) {
            col.addView(
                liveLabel(ctx, sub, 13.5f, Color.argb(190, 255, 255, 255)).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ldpI(ctx, 3), 0, 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        if (feed.steps.isNotEmpty()) {
            val stepper = StepperView(ctx)
            stepper.setData(feed.steps, feed.stepIndex.coerceIn(0, feed.steps.size - 1), accent, false)
            col.addView(stepper, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 58)).apply {
                topMargin = ldpI(ctx, 10)
            })
        } else if (feed.progress in 0..100) {
            val prog = ProgressLineView(ctx).apply { this.accent = accent; setFraction(feed.progress / 100f) }
            col.addView(prog, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 20)).apply {
                topMargin = ldpI(ctx, 12)
            })
        }
        var lineTop = ldpI(ctx, 8)
        for (line in feed.lines.take(2)) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val dot = View(ctx).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 12.5f, Color.argb(235, 255, 255, 255)).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = lineTop
            })
            lineTop = ldpI(ctx, 6)
        }
        buildGlassFooter(col, appName, index, total)
        pageGlass?.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun buildPageDynamicGlass(cardData: IslandCard, live: DynamicLiveItem, index: Int, total: Int) {
        val appName = liveAppLabel(ctx, live.pkg).ifEmpty { "实况" }
        val accent = if (live.brandColor != 0) live.brandColor else 0xFF5677FC.toInt()
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 14), ldpI(ctx, 18), ldpI(ctx, 12))
        }
        val titleRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ldpI(ctx, 2), 0, ldpI(ctx, 2), 0) }
        val icon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            (liveAppIcon(ctx, live.pkg) ?: FeedGlyphDrawable("generic", accent)).let { setImageDrawable(it) }
        }
        titleRow.addView(icon, LinearLayout.LayoutParams(ldpI(ctx, 34), ldpI(ctx, 34)).apply { rightMargin = ldpI(ctx, 10) })
        val tc = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        tc.addView(
            liveLabel(ctx, live.title.ifEmpty { appName }, 19f, Color.WHITE, medium = true).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        if (live.subtitle.isNotEmpty()) {
            tc.addView(
                liveLabel(ctx, live.subtitle, 13f, Color.argb(190, 255, 255, 255)).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ldpI(ctx, 2), 0, 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        titleRow.addView(tc, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(titleRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val extras = collectVisibleTexts(live.cardView, 12).filter {
            it.isNotEmpty() && it != live.title && it != live.subtitle && it != appName && !it.contains(appName) && it.length in 2..28
        }.distinct().take(2)
        extraLineCount = extras.size
        var lineTop = ldpI(ctx, 10)
        for (line in extras) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ldpI(ctx, 2), 0, ldpI(ctx, 2), 0) }
            val dot = View(ctx).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) } }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 12.5f, Color.argb(235, 255, 255, 255)).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = lineTop
            })
            lineTop = ldpI(ctx, 6)
        }
        buildGlassFooter(col, appName, index, total)
        pageGlass?.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun buildPageGenericGlass(cardData: IslandCard, index: Int, total: Int) {
        val appName = liveAppLabel(ctx, cardData.pkg).ifEmpty { "实况" }
        val accent = 0xFF5677FC.toInt()
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 14), ldpI(ctx, 18), ldpI(ctx, 12))
        }
        val titleTv = liveLabel(ctx, cardData.title.ifEmpty { appName }, 20f, Color.WHITE, medium = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        genericTitleTv = titleTv
        col.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val isClockCard = cardData.notif?.sbn?.packageName == "com.hihonor.deskclock"
        val displaySub = if (isClockCard) {
            val valid = cardData.subtitle.takeIf { clockTimeRe.matches(it) }
            if (valid != null) { lastClockTime = valid; valid }
            else lastClockTime.ifEmpty { cardData.subtitle }
        } else cardData.subtitle
        if (displaySub.isNotEmpty()) {
            val subTv = liveLabel(ctx, displaySub, 13.5f, Color.argb(190, 255, 255, 255)).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ldpI(ctx, 3), 0, 0)
            }
            genericSubTv = subTv
            col.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val n = try { cardData.notif?.sbn?.notification } catch (_: Throwable) { null }
        val extras = try { n?.extras } catch (_: Throwable) { null }
        val lines = ArrayList<String>()
        fun addLine(s: CharSequence?) {
            val t = s?.toString()?.trim() ?: return
            if (t.isEmpty() || t == cardData.title || t == cardData.subtitle || t == appName) return
            if (t.length > 56) return
            if (!lines.contains(t)) lines.add(t)
        }
        try {
            addLine(extras?.getCharSequence(Notification.EXTRA_BIG_TEXT))
            extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { addLine(it) }
            addLine(extras?.getCharSequence(Notification.EXTRA_SUB_TEXT))
            addLine(extras?.getCharSequence(Notification.EXTRA_INFO_TEXT))
            addLine(extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        } catch (_: Throwable) {}
        val shown = lines.take(2)
        extraLineCount = shown.size
        val prog = try { extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1 } catch (_: Throwable) { -1 }
        val progMax = try { extras?.getInt(Notification.EXTRA_PROGRESS_MAX, -1) ?: -1 } catch (_: Throwable) { -1 }
        genericHasProgress = !isClockCard && prog >= 0 && progMax > 0
        if (genericHasProgress) {
            val pv = ProgressLineView(ctx).apply { this.accent = accent; setFraction((prog.toFloat() / progMax).coerceIn(0f, 1f)) }
            col.addView(pv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 20)).apply {
                topMargin = ldpI(ctx, 10)
            })
        }
        var lineTop = ldpI(ctx, 9)
        for (line in shown) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(ldpI(ctx, 2), 0, ldpI(ctx, 2), 0) }
            val dot = View(ctx).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) } }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 12.5f, Color.argb(235, 255, 255, 255)).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            col.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = lineTop
            })
            lineTop = ldpI(ctx, 6)
        }
        buildGlassFooter(col, appName, index, total)
        pageGlass?.addView(col, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    // ===================== 全屏实况页 END =====================

    // ----- 荣耀时钟：秒表 / 倒计时专属展开页（v1.3.29）-----
    private fun buildClockLive(cardData: IslandCard, index: Int, total: Int) {
        val title = cardData.title.ifEmpty { "时钟" }
        val countDown = cardData.clock?.countDown == true || title.contains("倒计时")
        clockCountDown = countDown
        val primary = clockPrimaryColor()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 12), ldpI(ctx, 20), ldpI(ctx, 10))
        }

        // 顶栏：延续胶囊语的系统线性图标 + 磨砂圆底托 + 绿点标题
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val badgeSize = ldpI(ctx, 34)
        val glyph = ClockGlyphDrawable(countDown, primary)
        clockGlyph = glyph
        val badge = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(ldpI(ctx, 6), ldpI(ctx, 6), ldpI(ctx, 6), ldpI(ctx, 6))
            background = clockBadgeBg()
            setImageDrawable(glyph)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
            }
            clipToOutline = true
        }
        clockBadge = badge
        header.addView(badge, LinearLayout.LayoutParams(badgeSize, badgeSize))

        val titleRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dot = View(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(238, 143, 223, 115)) }
        }
        titleRow.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)))
        val titleTv = liveLabel(ctx, title, 16f, primary, medium = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        clockTitleTv = titleTv
        titleRow.addView(titleTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 6) })
        header.addView(titleRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 10) })
        header.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        root.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 中央磨砂表盘 + 大号加粗 tnum 时间
        val dialBox = FrameLayout(ctx)
        val dial = ClockDialView(ctx)
        clockDial = dial
        dialBox.addView(dial, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        val centerCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val timeTv = liveLabel(ctx, "", 48f, primary).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            letterSpacing = 0f
        }
        clockTimeTv = timeTv
        centerCol.addView(timeTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val fracTv = liveLabel(ctx, "", 21f, withAlpha(primary, 0.74f)).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            letterSpacing = 0.02f
            visibility = View.GONE
        }
        clockFracTv = fracTv
        centerCol.addView(fracTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ldpI(ctx, -1) })
        dialBox.addView(centerCol, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        dial.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                timeTv.post {
                    if (clockTimeTv === timeTv) {
                        clockTimeTv?.let { fitClockTimeText(it, it.text?.toString() ?: "") }
                        clockFracTv?.let { fitClockFracText(it, it.text?.toString() ?: "") }
                    }
                }
            }
        }
        root.addView(dialBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = ldpI(ctx, 2); bottomMargin = ldpI(ctx, 2) })

        // v1.3.59 控制行：左侧状态（绿点 + 正在计时/已暂停/…），右侧圆形毛玻璃控制按钮
        val ctrlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusGroup = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sdot = View(ctx).apply { background = clockStatusDotBg(true) }
        clockStatusDot = sdot
        statusGroup.addView(sdot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)))
        val statusTv = liveLabel(ctx, "", 13f, primary, medium = true)
        clockStatusTv = statusTv
        statusGroup.addView(statusTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 6) })
        ctrlRow.addView(statusGroup, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        ctrlRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

        fun clockCtrlBtn(
            icon: Drawable,
            bgAlpha: Int,
            strokeAlpha: Int,
            padDp: Int,
            onClick: () -> Unit
        ): ImageView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(bgAlpha, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(strokeAlpha, 255, 255, 255))
            }
            setPadding(ldpI(ctx, padDp), ldpI(ctx, padDp), ldpI(ctx, padDp), ldpI(ctx, padDp))
            setImageDrawable(icon)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            setOnClickListener { onClick() }
        }
        if (!countDown) {
            val lapIcon = ClockLapDrawable()
            clockLapIcon = lapIcon
            val lapBtn = clockCtrlBtn(lapIcon, 32, 76, 11) {
                boundCard?.let { cb.onClockLap(it) }
            }
            clockLapBtn = lapBtn
            ctrlRow.addView(lapBtn, LinearLayout.LayoutParams(ldpI(ctx, 42), ldpI(ctx, 42)))
        }
        val actionIcon = PlayPauseDrawable(true)
        clockActionIcon = actionIcon
        val actionBtn = clockCtrlBtn(actionIcon, 48, 108, 10) {
            boundCard?.let { cb.onClockToggle(it) }
        }
        clockActionBtn = actionBtn
        ctrlRow.addView(actionBtn, LinearLayout.LayoutParams(ldpI(ctx, 42), ldpI(ctx, 42)).apply {
            if (!countDown) leftMargin = ldpI(ctx, 9)
        })
        val closeIcon = ClockCloseDrawable()
        clockCloseIcon = closeIcon
        val closeBtn = clockCtrlBtn(closeIcon, 22, 64, 10) {
            boundCard?.let { cb.onClockClose(it) }
        }
        clockCloseBtn = closeBtn
        ctrlRow.addView(closeBtn, LinearLayout.LayoutParams(ldpI(ctx, 36), ldpI(ctx, 36)).apply {
            leftMargin = ldpI(ctx, 9)
        })
        root.addView(ctrlRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ldpI(ctx, 2) })
        root.addView(buildHintRow(index, total), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(root, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        refreshClockText(SystemClock.elapsedRealtime())
    }

    // ----- v1.3.63 荣耀录音机：独立实况胶囊展开卡片 -----
    private fun buildRecorderLive(cardData: IslandCard, index: Int, total: Int) {
        val primary = clockPrimaryColor()
        recorderPaused = cardData.recorder?.paused == true
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 12), ldpI(ctx, 20), ldpI(ctx, 10))
        }

        // 顶栏：系统录音应用图标 + 红点状态标题
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badgeSize = ldpI(ctx, 36)
        val icon = RecorderSupport.loadAppIcon(ctx)
        recorderAppIcon = icon
        val badge = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(icon ?: RecorderGlyphDrawable(primary, recorderPaused))
            background = null
            setPadding(0, 0, 0, 0)
        }
        recorderBadge = badge
        header.addView(badge, LinearLayout.LayoutParams(badgeSize, badgeSize))

        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hdot = View(ctx).apply { background = recorderStatusDotBg(!recorderPaused) }
        recorderHeaderDot = hdot
        titleRow.addView(hdot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)))
        val titleTv = liveLabel(ctx, if (recorderPaused) "已暂停" else "录音中", 16f, primary, medium = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        recorderTitleTv = titleTv
        titleRow.addView(titleTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 6) })
        header.addView(titleRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 10) })
        header.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        root.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 中央大号计时 + 实时声波（暂停冻结）
        val centerBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val timeTv = liveLabel(ctx, "00:00", 52f, primary).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            letterSpacing = 0f
        }
        recorderTimeTv = timeTv
        centerBox.addView(timeTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ldpI(ctx, 4) })
        // v1.3.68 展开卡片波形改为系统录音机原生风格：细圆角竖条 + 橙→粉→紫→蓝渐变 + 真实峰值实时起伏
        val wave = RecorderWaveView(ctx, barCount = 46, accentStart = 46, nativeStyle = true).apply {
            isFocusable = false; isClickable = false
        }
        recorderWave = wave
        centerBox.addView(wave, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 88)
        ).apply {
            topMargin = ldpI(ctx, 8)
            leftMargin = ldpI(ctx, 0)
            rightMargin = ldpI(ctx, 0)
        })
        root.addView(centerBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 底部控制行：左侧录音状态，右侧毛玻璃暂停/继续圆钮 + 红色停止圆钮
        val ctrlRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusGroup = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sdot = View(ctx).apply { background = recorderStatusDotBg(!recorderPaused) }
        recorderStatusDot = sdot
        statusGroup.addView(sdot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)))
        val statusTv = liveLabel(ctx, if (recorderPaused) "已暂停" else "正在录音", 13f, primary, medium = true)
        recorderStatusTv = statusTv
        statusGroup.addView(statusTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = ldpI(ctx, 6) })
        ctrlRow.addView(statusGroup, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        ctrlRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

        val actionIcon = PlayPauseDrawable(true)
        recorderActionIcon = actionIcon
        val actionBtn = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(48, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(108, 255, 255, 255))
            }
            setPadding(ldpI(ctx, 11), ldpI(ctx, 11), ldpI(ctx, 11), ldpI(ctx, 11))
            setImageDrawable(actionIcon)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            setOnClickListener { boundCard?.let { cb.onRecorderToggle(it) } }
        }
        recorderActionBtn = actionBtn
        ctrlRow.addView(actionBtn, LinearLayout.LayoutParams(ldpI(ctx, 44), ldpI(ctx, 44)))

        val stopIcon = RecorderStopDrawable(Color.WHITE)
        recorderStopIcon = stopIcon
        val stopBtn = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(255, 74, 61))
            }
            setPadding(ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7))
            setImageDrawable(stopIcon)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            setOnClickListener { boundCard?.let { cb.onRecorderStop(it) } }
        }
        recorderStopBtn = stopBtn
        ctrlRow.addView(stopBtn, LinearLayout.LayoutParams(ldpI(ctx, 46), ldpI(ctx, 46)).apply {
            leftMargin = ldpI(ctx, 10)
        })
        root.addView(ctrlRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ldpI(ctx, 2) })
        root.addView(buildHintRow(index, total), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(root, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        syncRecorderColors()
        refreshRecorderText(SystemClock.elapsedRealtime())
    }

    // ----- v1.3.89 手电筒：对齐秒表卡尺寸的紧凑亮度展开卡片（约 300dp） -----
    private fun buildFlashlightLive(cardData: IslandCard, index: Int, total: Int) {
        val primary = clockPrimaryColor()
        val info = FlashlightSupport.state
        val pct = info.percent.coerceIn(1, 100)
        flashlightDragging = false
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 15), ldpI(ctx, 18), ldpI(ctx, 14))
        }

        // 顶部标题行：白底琥珀手电筒徽章 + 琥珀点 + 手电筒已开启
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(246, 242, 236))
                setStroke(Math.max(1, ldp(ctx, 0.8f).toInt()), Color.argb(52, 0, 0, 0))
            }
            val sysFlash = FlashlightSupport.loadSystemFlashlightIcon(ctx, Color.rgb(243, 178, 52))
            if (sysFlash != null) setImageDrawable(sysFlash) else setImageDrawable(FlashlightGlyphDrawable(Color.rgb(243, 178, 52)))
            isClickable = false
            isFocusable = false
            contentDescription = null
        }
        header.addView(badge, LinearLayout.LayoutParams(ldpI(ctx, 32), ldpI(ctx, 32)))
        val hdot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(246, 186, 62))
            }
            isClickable = false
        }
        header.addView(hdot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)).apply { leftMargin = ldpI(ctx, 8) })
        val titleTv = liveLabel(ctx, "手电筒已开启", 15.5f, primary, medium = true).apply {
            includeFontPadding = false
            maxLines = 1
            letterSpacing = 0.01f
            setPadding(ldpI(ctx, 6), 0, 0, 0)
        }
        header.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))

        // 大号百分比
        val pctTv = liveLabel(ctx, "", 58f, primary).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = true
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = (-0.02f)
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            text = flashlightPercentText(pct)
            contentDescription = "亮度 $pct%"
        }
        flashlightPercentTv = pctTv
        root.addView(
            pctTv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ldpI(ctx, 2)
            }
        )

        val hintTv = liveLabel(ctx, "左右滑动调节亮度", 11f, withAlpha(primary, 0.66f)).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        root.addView(
            hintTv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ldpI(ctx, 1)
            }
        )

        val slider = FlashlightSliderView(ctx).apply {
            setProgressFraction(pct / 100f)
        }
        flashlightSlider = slider
        root.addView(
            slider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 48)).apply {
                leftMargin = ldpI(ctx, 4)
                rightMargin = ldpI(ctx, 4)
                topMargin = ldpI(ctx, 8)
            }
        )

        val dim = withAlpha(primary, 0.66f)
        fun sunGroup(high: Boolean, text: String): LinearLayout {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val glyph = SunGlyphDrawable(dim, high)
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(glyph)
                isClickable = false
                isFocusable = false
            }
            if (high) flashlightHighIcon = glyph else flashlightLowIcon = glyph
            row.addView(iv, LinearLayout.LayoutParams(ldpI(ctx, 13), ldpI(ctx, 13)))
            val tv = liveLabel(ctx, text, 10.5f, dim).apply {
                includeFontPadding = false
                setPadding(ldpI(ctx, 4), 0, 0, 0)
            }
            if (high) flashlightHighTv = tv else flashlightLowTv = tv
            row.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return row
        }
        val labelRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        labelRow.addView(sunGroup(false, "低亮"), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        labelRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        labelRow.addView(sunGroup(true, "高亮"), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(
            labelRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ldpI(ctx, 6)
                rightMargin = ldpI(ctx, 6)
                topMargin = ldpI(ctx, 4)
            }
        )

        // 弹性留白，把底部状态与关闭按钮压到卡片下沿
        root.addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))

        // 底部行：左侧状态 + 右侧胶囊电源按钮
        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sdot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(246, 186, 62))
            }
            isClickable = false
        }
        bottomRow.addView(sdot, LinearLayout.LayoutParams(ldpI(ctx, 7), ldpI(ctx, 7)))
        val statusTv = liveLabel(ctx, "正在照明", 13f, primary, medium = true).apply {
            includeFontPadding = false
            setPadding(ldpI(ctx, 6), 0, 0, 0)
        }
        bottomRow.addView(statusTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        bottomRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

        val powerGlyph = PowerGlyphDrawable(primary)
        val powerLabel = liveLabel(ctx, "关闭手电筒", 12f, withAlpha(primary, 0.88f), medium = true).apply {
            includeFontPadding = false
        }
        val powerBtn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 11), 0, ldpI(ctx, 13), 0)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            contentDescription = "关闭手电筒"
            setOnClickListener { boundCard?.let { cb.onFlashlightOff(it) } }
        }
        powerBtn.addView(
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(powerGlyph)
                isClickable = false
                isFocusable = false
            },
            LinearLayout.LayoutParams(ldpI(ctx, 16), ldpI(ctx, 16))
        )
        powerBtn.addView(
            powerLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ldpI(ctx, 5)
            }
        )
        flashlightPowerBtn = powerBtn
        flashlightPowerIcon = powerGlyph
        flashlightPowerLabel = powerLabel
        bottomRow.addView(
            powerBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ldpI(ctx, 36))
        )
        root.addView(bottomRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 38)))

        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        syncFlashlightColors()
        refreshFlashlight()
    }

    // ----- 头部行 -----
    private fun buildHeader(leftIcon: Drawable?, leftText: String, rightText: String): LinearLayout {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 8), ldpI(ctx, 2), ldpI(ctx, 8), ldpI(ctx, 0))
        }
        val iv = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        if (leftIcon != null) iv.setImageDrawable(leftIcon) else iv.visibility = View.GONE
        header.addView(iv, LinearLayout.LayoutParams(ldpI(ctx, 20), ldpI(ctx, 20)))
        header.addView(
            liveLabel(ctx, leftText, 12.5f, fgSub, medium = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 7) }
        )
        if (rightText.isNotEmpty()) {
            header.addView(liveLabel(ctx, rightText, 11.5f, withAlpha(fgSub, 0.92f)))
        }
        return header
    }

    private fun buildHintRow(index: Int, total: Int): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (total <= 1) {
            row.visibility = View.GONE
            return row
        }
        row.setPadding(0, ldpI(ctx, 8), 0, 0)
        row.addView(liveLabel(ctx, "${index + 1}/$total · 左右滑动切换", 10.5f, withAlpha(fgSub, 0.72f)))
        return row
    }

    /** v1.3.86 导航展开卡新增的克制胶囊按钮：沿用原卡片内容与版式，只多一个「打开导航」入口 */
    private fun buildOpenNavButton(): TextView {
        return liveLabel(ctx, "打开导航", 12f, fg, medium = true).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(ldpI(ctx, 14), ldpI(ctx, 7), ldpI(ctx, 14), ldpI(ctx, 7))
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 17f)
                setColor(Color.argb(38, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(104, 255, 255, 255))
            }
            isClickable = true
            isFocusable = false
            setOnClickListener { boundCard?.let { cb.onOpenNavigation(it) } }
        }
    }

    // ----- 导航（车道级版面）-----
    private fun buildNav(feed: LiveFeed.Feed, index: Int, total: Int) {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 12), ldpI(ctx, 12), ldpI(ctx, 12), ldpI(ctx, 10))
        }
        val accent = feedAccent(feed)
        val appName = feedAppName(ctx, feed)
        val icon = liveAppIcon(ctx, feed.pkg) ?: FeedGlyphDrawable("nav", accent)
        val rightText = feed.badge.ifEmpty { if (feed.eta.isNotEmpty()) "预计 ${feed.eta} 到达" else "" }
        root.addView(buildHeader(icon, "$appName · 导航中", rightText), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val map = NavMapView(ctx).apply {
            setData(feed)
            minimumHeight = ldpI(ctx, 88)
        }
        root.addView(
            map,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = ldpI(ctx, 8); bottomMargin = ldpI(ctx, 8)
            }
        )

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = ldp(ctx, 18f); setColor(0x7E0A1018) }
            setPadding(ldpI(ctx, 12), ldpI(ctx, 10), ldpI(ctx, 12), ldpI(ctx, 9))
        }
        val insRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val arrow = TurnArrowView(ctx).apply { kind = feed.arrow; arrowColor = Color.WHITE }
        insRow.addView(arrow, LinearLayout.LayoutParams(ldpI(ctx, 46), ldpI(ctx, 46)))
        val insCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        insCol.addView(
            liveLabel(ctx, feed.instruction.ifEmpty { "导航中" }, 18f, Color.WHITE, medium = true).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
        )
        if (feed.road.isNotEmpty()) {
            insCol.addView(
                liveLabel(ctx, feed.road, 12.5f, Color.argb(190, 255, 255, 255)).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ldpI(ctx, 2), 0, 0)
                }
            )
        }
        insRow.addView(insCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 10) })
        panel.addView(insRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        if (feed.lanes.isNotEmpty()) {
            val lanes = LaneView(ctx).apply { setData(feed.lanes, feed.activeLane, accent, false) }
            panel.addView(
                lanes,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 30)).apply { topMargin = ldpI(ctx, 5) }
            )
        }
        root.addView(panel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 8), ldpI(ctx, 8), ldpI(ctx, 8), 0)
        }
        val remain = listOf(
            feed.remainDistance,
            feed.remainTime,
            if (feed.eta.isNotEmpty()) "${feed.eta} 到达" else ""
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        footer.addView(
            liveLabel(ctx, remain.ifEmpty { "实时导航" }, 11.5f, withAlpha(fgSub, 0.9f)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (total > 1) {
            footer.addView(liveLabel(ctx, "${index + 1}/$total", 10.5f, withAlpha(fgSub, 0.68f)))
        }

        // v1.3.86 仅在原卡片底部新增「打开导航」入口，不改动其它内容
        root.addView(
            buildOpenNavButton(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ldpI(ctx, 8)
            }
        )
        footer.setPadding(ldpI(ctx, 8), ldpI(ctx, 4), ldpI(ctx, 8), ldpI(ctx, 4))
        root.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    // ----- 音乐 -----
    private fun buildMusic(cardData: IslandCard) {
        val appName = liveAppLabel(ctx, cardData.pkg)
        val icon = liveAppIcon(ctx, cardData.pkg)
        val playing = cardData.media?.playbackState?.state == PlaybackState.STATE_PLAYING
        musicPlaying = playing

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 16), ldpI(ctx, 20), ldpI(ctx, 12))
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val hIcon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        if (icon != null) hIcon.setImageDrawable(icon) else hIcon.visibility = View.GONE
        header.addView(hIcon, LinearLayout.LayoutParams(ldpI(ctx, 20), ldpI(ctx, 20)))
        header.addView(
            liveLabel(ctx, appName, 12.5f, fgSub, medium = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 7) }
        )
        val stateTv = liveLabel(ctx, if (playing) "正在播放" else "已暂停", 11.5f, withAlpha(fgSub, 0.92f))
        musicStateTv = stateTv
        header.addView(stateTv)
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ldpI(ctx, 14), 0, 0)
        }
        val art = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = roundOutlineProvider(ldp(ctx, 20f))
            clipToOutline = true
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 20f); setColor(Color.argb(40, 255, 255, 255))
            }
            setPadding(0, 0, 0, 0)
        }
        body.addView(art, LinearLayout.LayoutParams(ldpI(ctx, 104), ldpI(ctx, 104)))
        val bmp = cardData.media?.let { loadAlbumBitmap(ctx, it) }
        if (bmp != null) {
            art.setPadding(0, 0, 0, 0); art.setImageBitmap(bmp)
        } else {
            val glyph = FeedGlyphDrawable("music", feedAccent(LiveFeed.Feed(type = "generic")))
            art.setPadding(ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26), ldpI(ctx, 26)); art.setImageDrawable(glyph)
        }

        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.setPadding(ldpI(ctx, 16), 0, 0, 0)
        col.addView(
            liveLabel(ctx, cardData.title.ifEmpty { "正在播放" }, 18.5f, fg, medium = true).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        col.addView(
            liveLabel(ctx, cardData.subtitle, 13f, fgSub).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ldpI(ctx, 4), 0, 0)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        col.addView(View(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val prog = ProgressLineView(ctx).apply { accent = 0xFF4C9BFF.toInt() }
        musicProgress = prog
        col.addView(prog, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 18)))
        val times = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val el = liveLabel(ctx, "00:00", 11f, withAlpha(fgSub, 0.9f))
        val tot = liveLabel(ctx, "00:00", 11f, withAlpha(fgSub, 0.9f))
        musicElapsed = el; musicTotal = tot
        times.addView(el, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        times.addView(tot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(times, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        body.addView(col, LinearLayout.LayoutParams(0, ldpI(ctx, 104), 1f))
        root.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val ctrl = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, ldpI(ctx, 6), 0, 0)
        }
        fun ctrlBtn(drawable: Drawable, sizeDp: Int, bgAlpha: Int, onClick: () -> Unit): ImageView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(bgAlpha, 255, 255, 255)) }
            setPadding(ldpI(ctx, 10), ldpI(ctx, 10), ldpI(ctx, 10), ldpI(ctx, 10))
            setImageDrawable(drawable)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
        val prev = ctrlBtn(SkipDrawable(false), 44, 34) { boundCard?.let { cb.onSkip(it, false) } }
        val play = ctrlBtn(PlayPauseDrawable(playing), 56, 56) { boundCard?.let { cb.onTogglePlay(it) } }
        val next = ctrlBtn(SkipDrawable(true), 44, 34) { boundCard?.let { cb.onSkip(it, true) } }
        musicPlayBtn = play
        musicPlayDrawable = play.drawable as? PlayPauseDrawable
        ctrl.addView(prev, LinearLayout.LayoutParams(ldpI(ctx, 44), ldpI(ctx, 44)))
        ctrl.addView(play, LinearLayout.LayoutParams(ldpI(ctx, 56), ldpI(ctx, 56)).apply { leftMargin = ldpI(ctx, 18); rightMargin = ldpI(ctx, 18) })
        ctrl.addView(next, LinearLayout.LayoutParams(ldpI(ctx, 44), ldpI(ctx, 44)))
        root.addView(ctrl, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(buildHintRow(boundIndex, boundTotal), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun updateMusicProgress(cardData: IslandCard) {
        val m = cardData.media ?: return
        val dur = (m.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        val pos = mediaPositionMs(m)
        musicProgress?.setFraction(if (dur > 0) pos.toFloat() / dur else 0f)
        musicElapsed?.text = formatTime(pos)
        musicTotal?.text = formatTime(dur)
        val playing = m.playbackState?.state == PlaybackState.STATE_PLAYING
        if (playing != musicPlaying) {
            musicPlaying = playing
            musicPlayDrawable?.setPlaying(playing)
            musicStateTv?.text = if (playing) "正在播放" else "已暂停"
        }
    }

    private fun bigIconDrawable(card: IslandCard, feed: LiveFeed.Feed?): Drawable? {
        val live = card.live
        if (feed != null) {
            liveAppIcon(ctx, feed.pkg)?.let { return it }
            return FeedGlyphDrawable(feed.type, feedAccent(feed))
        }
        if (live != null) {
            // 与胶囊同源：优先 DynamicCardView 卡片内的实况图标（v1.0.0 用的是服务小图标，与胶囊不一致）
            try { Island.extractCardViewIconDrawable(live.cardView)?.let { return it } } catch (_: Throwable) {}
            try {
                val ic = live.icon
                if (ic != null) ic.loadDrawable(ctx)?.let { return it }
            } catch (_: Throwable) {}
            liveAppIcon(ctx, live.pkg)?.let { return it }
            return FeedGlyphDrawable("generic", if (live.brandColor != 0) live.brandColor else 0xFF5677FC.toInt())
        }
        val notif = card.notif
        if (notif != null) {
            // 1) 通知 smallIcon 单色字形 + 品牌色圆角底：与胶囊里的小图标（通知图标）一致，
            //    修复 v1.0.0 直接拿 largeIcon（如 YOYO 的紫色圆形图标）导致大卡/胶囊图标对不上的问题
            try {
                val n = notif.sbn.notification
                val accent = n.color.takeIf { it != 0 } ?: 0xFF2F7BF6.toInt()
                val small = n.smallIcon
                if (small != null) {
                    val d = small.loadDrawable(ctx)
                    if (d != null) return GlyphBadgeDrawable(d, accent)
                }
                // 2) 没有 smallIcon 时才退回通知大图标
                val ex = n.extras
                val ic: Icon? = ex?.getParcelable(Notification.EXTRA_LARGE_ICON_BIG, Icon::class.java)
                    ?: ex?.getParcelable(Notification.EXTRA_LARGE_ICON, Icon::class.java)
                if (ic != null) ic.loadDrawable(ctx)?.let { return it }
                @Suppress("DEPRECATION")
                val bmp: Bitmap? = n.largeIcon
                if (bmp != null) return android.graphics.drawable.BitmapDrawable(ctx.resources, bmp)
            } catch (_: Throwable) {}
        }
        liveAppIcon(ctx, card.pkg)?.let { return it }
        return FeedGlyphDrawable("generic", 0xFF5677FC.toInt())
    }

    // ----- 外部实况：配送 / 行程 / 航班 / 通用 -----
    private fun buildFeedLive(card: IslandCard, feed: LiveFeed.Feed, index: Int, total: Int) {
        val accent = feedAccent(feed)
        val appName = feedAppName(ctx, feed)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 16), ldpI(ctx, 20), ldpI(ctx, 12))
        }
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hIcon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        (liveAppIcon(ctx, feed.pkg) ?: FeedGlyphDrawable(feed.type, accent)).let { hIcon.setImageDrawable(it) }
        header.addView(hIcon, LinearLayout.LayoutParams(ldpI(ctx, 22), ldpI(ctx, 22)))
        val headerLabel = if (appName.contains(feed.kindLabel)) appName else "$appName · ${feed.kindLabel}"
        header.addView(
            liveLabel(ctx, headerLabel, 12.5f, fgSub, medium = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 7) }
        )
        if (feed.badge.isNotEmpty()) header.addView(liveLabel(ctx, feed.badge, 11.5f, withAlpha(fgSub, 0.92f)))
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ldpI(ctx, 14), 0, 0)
        }
        val big = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        big.setImageDrawable(bigIconDrawable(card, feed))
        hero.addView(big, LinearLayout.LayoutParams(ldpI(ctx, 64), ldpI(ctx, 64)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.setPadding(ldpI(ctx, 14), 0, 0, 0)
        col.addView(
            liveLabel(ctx, feed.title.ifEmpty { feed.kindLabel + "进行中" }, 21f, fg, medium = true).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        if (feed.subtitle.isNotEmpty()) {
            col.addView(
                liveLabel(ctx, feed.subtitle, 13.5f, fgSub).apply {
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ldpI(ctx, 4), 0, 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        hero.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(hero, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        if (feed.steps.isNotEmpty()) {
            val stepper = StepperView(ctx)
            stepper.setData(feed.steps, feed.stepIndex.coerceIn(0, feed.steps.size - 1), accent, textDark)
            root.addView(
                stepper,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 62)).apply { topMargin = ldpI(ctx, 16) }
            )
        } else if (feed.progress in 0..100) {
            val prog = ProgressLineView(ctx).apply { this.accent = accent; setFraction(feed.progress / 100f) }
            root.addView(
                prog,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 20)).apply { topMargin = ldpI(ctx, 16) }
            )
        }

        var lineTop = ldpI(ctx, 10)
        for (line in feed.lines.take(3)) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val dot = View(ctx).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 13f, withAlpha(fg, 0.92f)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = lineTop })
            lineTop = ldpI(ctx, 8)
        }
        root.addView(View(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildHintRow(index, total), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun naviInstructionOf(live: DynamicLiveItem, appName: String): String {
        val rawTexts = try { collectVisibleTexts(live.cardView, 24) } catch (_: Throwable) { emptyList() }
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val title = live.title.trim()
        val subtitle = live.subtitle.trim()
        return when {
            subtitle.isNotEmpty() && subtitle != appName && !subtitle.contains("导航详情") -> subtitle
            title.isNotEmpty() && title != appName -> title
            else -> rawTexts.firstOrNull { t ->
                t != appName && (t.contains("直行") || t.contains("左") || t.contains("右") ||
                    t.contains("掉头") || t.contains("到达") || t.contains("靠"))
            } ?: "导航中"
        }
    }

    private fun naviArrowKindOf(instruction: String): String = when {
        instruction.contains("掉头") -> "uturn"
        instruction.contains("左") -> "left"
        instruction.contains("右") -> "right"
        else -> "straight"
    }

    /** v1.6.0 导航实况原地刷新转向文案（不重建卡片、不重连地图 Surface） */
    private fun refreshNavLive(live: DynamicLiveItem) {
        try {
            val appName = liveAppLabel(ctx, live.pkg).ifEmpty { "地图" }
            val instruction = naviInstructionOf(live, appName)
            naviInstructionTv?.let { if (it.text?.toString() != instruction) it.text = instruction }
            naviArrow?.kind = naviArrowKindOf(instruction)
            val rawTexts = try { collectVisibleTexts(live.cardView, 24) } catch (_: Throwable) { emptyList() }
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val title = live.title.trim()
            val subtitle = live.subtitle.trim()
            val statTexts = rawTexts.filter {
                it != instruction && it != title && it != subtitle && it != appName &&
                    !it.contains("导航详情") && !it.contains("打开导航") &&
                    !it.contains("建议") && !it.contains("实况") &&
                    (it.contains("剩余") || it.contains("公里") || it.contains("米") ||
                        it.contains("分钟") || it.contains("小时") || it.contains("到达"))
            }.distinct().take(2)
            val subLine = statTexts.joinToString(" · ").ifEmpty { title.takeIf { it.isNotEmpty() && it != appName } ?: "" }
            naviSubTv?.let {
                if (it.text?.toString() != subLine) it.text = subLine
                it.visibility = if (subLine.isEmpty()) View.GONE else View.VISIBLE
            }
        } catch (_: Throwable) {}
    }

    // ----- v1.5.0 荣耀实况导航卡：极窄边框、全幅真实地图 + 底部毛玻璃转向条 -----
    private fun buildDynamicNavLive(card: IslandCard, live: DynamicLiveItem, index: Int, total: Int) {
        val appName = liveAppLabel(ctx, live.pkg).ifEmpty { "地图" }
        val accent = if (live.brandColor != 0) live.brandColor else 0xFF2F7BF6.toInt()
        val root = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }
        val mapSlot = FrameLayout(ctx).apply {
            // v1.6.0 地图未就绪前不再显示深色占位底（避免亮屏/展开时暗底闪一下）；让原生玻璃卡片透出，地图就绪后淡入
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 24f)
                setColor(0x00000000)
            }
            clipChildren = false
        }
        // v1.6.9 地图 SurfaceView 直接常驻卡片 Glass 容器底层（四周留 4dp 玻璃边），不再挂在这个内容占位容器里
        val hosted = try { cb.onNaviMapBind(this.card, card) } catch (_: Throwable) { false }
        if (hosted) {
            naviSlot = this.card
            naviHosted = true
            // 最终版边框：比原始 3dp 略宽一点的窄边（4dp），透出的仍是原生卡片玻璃材质
            root.addView(mapSlot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(ldpI(ctx, 4), ldpI(ctx, 4), ldpI(ctx, 4), ldpI(ctx, 4)) })
        }

        // 从实况卡片文本提取转向指令与剩余里程/时间
        val rawTexts = try { collectVisibleTexts(live.cardView, 24) } catch (_: Throwable) { emptyList() }
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val title = live.title.trim()
        val subtitle = live.subtitle.trim()
        val instruction = naviInstructionOf(live, appName)
        val statTexts = rawTexts.filter {
            it != instruction && it != title && it != subtitle && it != appName &&
                !it.contains("导航详情") && !it.contains("打开导航") &&
                !it.contains("建议") && !it.contains("实况") &&
                (it.contains("剩余") || it.contains("公里") || it.contains("米") ||
                    it.contains("分钟") || it.contains("小时") || it.contains("到达"))
        }.distinct().take(2)
        val stats = statTexts.joinToString(" · ")
        val arrowKind = naviArrowKindOf(instruction)

        if (hosted) {
            val panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = ldp(ctx, 18f)
                    setColor(0xCC0C121A.toInt())
                    setStroke(ldpI(ctx, 1).coerceAtLeast(1), 0x22FFFFFF)
                }
                setPadding(ldpI(ctx, 12), ldpI(ctx, 9), ldpI(ctx, 10), ldpI(ctx, 9))
                isClickable = false
            }
            val arrow = TurnArrowView(ctx).apply {
                kind = arrowKind
                arrowColor = Color.WHITE
            }
            naviArrow = arrow
            panel.addView(arrow, LinearLayout.LayoutParams(ldpI(ctx, 42), ldpI(ctx, 42)))
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ldpI(ctx, 10), 0, ldpI(ctx, 8), 0)
            }
            val insTv = liveLabel(ctx, instruction, 20f, Color.WHITE, medium = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            naviInstructionTv = insTv
            col.addView(insTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            val subLine = stats.ifEmpty { title.takeIf { it.isNotEmpty() && it != appName } ?: "" }
            val subTv = liveLabel(ctx, subLine, 11.5f, Color.argb(214, 255, 255, 255)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, ldpI(ctx, 3), 0, 0)
                visibility = if (subLine.isEmpty()) View.GONE else View.VISIBLE
            }
            naviSubTv = subTv
            col.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            panel.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val openBtn = liveLabel(ctx, "打开导航", 12f, Color.WHITE, medium = true).apply {
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(ldpI(ctx, 13), ldpI(ctx, 7), ldpI(ctx, 13), ldpI(ctx, 7))
                background = GradientDrawable().apply {
                    cornerRadius = ldp(ctx, 15f)
                    setColor(0x6686B7FF)
                    setStroke(ldpI(ctx, 1).coerceAtLeast(1), 0x55FFFFFF)
                }
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    LockIslandHook.diag("live: open nav button clicked pkg=${live.pkg}")
                    boundCard?.let { cb.onOpenNavigation(it) }
                }
            }
            naviOpenBtn = openBtn
            panel.addView(openBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(panel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(ldpI(ctx, 11), 0, ldpI(ctx, 11), ldpI(ctx, 11))
            })
        } else {
            // 宿主不可用时保留简洁文字版式
            val fallback = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ldpI(ctx, 22), ldpI(ctx, 18), ldpI(ctx, 22), ldpI(ctx, 18))
                background = GradientDrawable().apply { cornerRadius = ldp(ctx, 24f); setColor(0xCC121A24.toInt()) }
            }
            fallback.addView(
                liveLabel(ctx, appName, 12.5f, Color.argb(190, 255, 255, 255), medium = true),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            fallback.addView(
                liveLabel(ctx, instruction, 24f, Color.WHITE, medium = true).apply {
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ldpI(ctx, 8), 0, 0)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            if (stats.isNotEmpty()) {
                fallback.addView(
                    liveLabel(ctx, stats, 13f, Color.argb(210, 255, 255, 255)).apply {
                        setPadding(0, ldpI(ctx, 4), 0, 0)
                    },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                )
            }
            root.addView(fallback, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(ldpI(ctx, 4), ldpI(ctx, 4), ldpI(ctx, 4), ldpI(ctx, 4)) })
        }
        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    // ----- 荣耀自研 DynamicCardView 实况（外卖 / 打车 / 航班等）-----
    private fun buildDynamicLive(card: IslandCard, live: DynamicLiveItem, index: Int, total: Int) {
        if (live.isNav) {
            buildDynamicNavLive(card, live, index, total)
            return
        }
        val appName = liveAppLabel(ctx, live.pkg).ifEmpty { "实况" }
        val accent = if (live.brandColor != 0) live.brandColor else 0xFF5677FC.toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 16), ldpI(ctx, 20), ldpI(ctx, 12))
        }
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val hIcon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        (liveAppIcon(ctx, live.pkg) ?: FeedGlyphDrawable("generic", accent)).let { hIcon.setImageDrawable(it) }
        header.addView(hIcon, LinearLayout.LayoutParams(ldpI(ctx, 22), ldpI(ctx, 22)))
        header.addView(
            liveLabel(ctx, "$appName · 实况", 12.5f, fgSub, medium = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 7) }
        )
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ldpI(ctx, 14), 0, 0)
        }
        val big = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        big.setImageDrawable(bigIconDrawable(card, null))
        hero.addView(big, LinearLayout.LayoutParams(ldpI(ctx, 64), ldpI(ctx, 64)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.setPadding(ldpI(ctx, 14), 0, 0, 0)
        col.addView(
            liveLabel(ctx, live.title, 21f, fg, medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        if (live.subtitle.isNotEmpty()) {
            col.addView(
                liveLabel(ctx, live.subtitle, 13.5f, fgSub).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, ldpI(ctx, 4), 0, 0) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        hero.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(hero, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val extras = collectVisibleTexts(live.cardView, 12).filter {
            it.isNotEmpty() && it != live.title && it != live.subtitle && it != appName && !it.contains(appName) && it.length in 2..28
        }.distinct().take(3)
        extraLineCount = extras.size
        var lineTop = ldpI(ctx, 14)
        for (line in extras) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val dot = View(ctx).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) } }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 13f, withAlpha(fg, 0.92f)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = lineTop })
            lineTop = ldpI(ctx, 8)
        }
        root.addView(View(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        if (live.isNav) {
            root.addView(
                buildOpenNavButton(),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = ldpI(ctx, 8)
                }
            )
        }
        root.addView(buildHintRow(index, total), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    // ----- 实况通知（LIVE 档但无 DynamicCardView 的原生通知）-----
    // ===================== v1.3.97 热点/网络共享专属展开卡（方案 A · 信息仪表 + 实时迷你波形） =====================
    private fun buildHotspotLive(card: IslandCard, index: Int, total: Int) {
        val primary = clockPrimaryColor()
        val sub = withAlpha(primary, 0.68f)
        val snap = HotspotSupport.read(card)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 16), ldpI(ctx, 18), ldpI(ctx, 15))
        }

        // 顶部：蓝色圆角方块链环徽章 + 标题/副标题 + 右侧「进行中」状态胶囊
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(ldpI(ctx, 8), ldpI(ctx, 8), ldpI(ctx, 8), ldpI(ctx, 8))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(94, 143, 255), Color.rgb(58, 108, 242))
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ldp(ctx, 10.5f)
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(42, 255, 255, 255))
            }
            setImageDrawable(HotspotGlyphDrawable(Color.WHITE))
            isClickable = false
            isFocusable = false
            contentDescription = null
        }
        header.addView(badge, LinearLayout.LayoutParams(ldpI(ctx, 34), ldpI(ctx, 34)))

        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleTv = liveLabel(ctx, "移动网络共享", 16.5f, primary, medium = true).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            letterSpacing = 0.01f
        }
        hotspotTitleTv = titleTv
        titleCol.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val subTv = liveLabel(ctx, "正在共享移动网络", 11.5f, sub).apply {
            includeFontPadding = false
            maxLines = 1
            setPadding(0, ldpI(ctx, 3), 0, 0)
        }
        hotspotSubTv = subTv
        titleCol.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        header.addView(
            titleCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 10) }
        )

        val statusPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 8), 0, ldpI(ctx, 10), 0)
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 13f)
                setColor(if (textDark) Color.argb(24, 0, 0, 0) else Color.argb(34, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(34, 0, 0, 0) else Color.argb(46, 255, 255, 255))
            }
            isClickable = false
        }
        val green = Color.rgb(157, 230, 107)
        statusPill.addView(View(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(green) }
            isClickable = false
        }, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 5) })
        val statusTv = liveLabel(ctx, "进行中", 10.5f, green, medium = true).apply {
            includeFontPadding = false
        }
        statusPill.addView(statusTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        header.addView(statusPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ldpI(ctx, 25)).apply { leftMargin = ldpI(ctx, 8) })
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))

        // 中部指标：左「本次已共享」，右「实时速率 + 迷你波形」
        val metrics = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val sharedRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val sharedNum = liveLabel(ctx, snap.sharedNum, 27f, primary).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            isSingleLine = true
        }
        hotspotSharedNumTv = sharedNum
        sharedRow.addView(sharedNum, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val sharedUnit = liveLabel(ctx, snap.sharedUnit, 12.5f, withAlpha(primary, 0.92f), medium = true).apply {
            includeFontPadding = false
            isSingleLine = true
        }
        hotspotSharedUnitTv = sharedUnit
        sharedRow.addView(
            sharedUnit,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ldpI(ctx, 4)
                bottomMargin = ldpI(ctx, 3)
            }
        )
        leftCol.addView(sharedRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val sharedLabel = liveLabel(ctx, "本次已共享", 11f, sub).apply {
            includeFontPadding = false
            setPadding(0, ldpI(ctx, 4), 0, 0)
        }
        hotspotSharedLabelTv = sharedLabel
        leftCol.addView(sharedLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        metrics.addView(leftCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val rightArea = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val rightCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val speedRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val speedNum = liveLabel(ctx, "0", 27f, primary).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            try { fontFeatureSettings = "tnum" } catch (_: Throwable) {}
            isSingleLine = true
        }
        hotspotSpeedNumTv = speedNum
        speedRow.addView(speedNum, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val speedUnit = liveLabel(ctx, "KB/s", 12.5f, withAlpha(primary, 0.92f), medium = true).apply {
            includeFontPadding = false
            isSingleLine = true
        }
        hotspotSpeedUnitTv = speedUnit
        speedRow.addView(
            speedUnit,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ldpI(ctx, 4)
                bottomMargin = ldpI(ctx, 3)
            }
        )
        rightCol.addView(speedRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val speedLabel = liveLabel(ctx, "实时速率", 11f, sub).apply {
            includeFontPadding = false
            setPadding(0, ldpI(ctx, 4), 0, 0)
        }
        hotspotSpeedLabelTv = speedLabel
        rightCol.addView(speedLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        rightArea.addView(rightCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val spark = HotspotSparkView(ctx).apply {
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        hotspotSpark = spark
        rightArea.addView(
            spark,
            LinearLayout.LayoutParams(ldpI(ctx, 54), ldpI(ctx, 28)).apply { leftMargin = ldpI(ctx, 4) }
        )
        metrics.addView(rightArea, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.32f))
        root.addView(metrics, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 62)).apply { topMargin = ldpI(ctx, 14) })

        // 小胶囊信息：共享时长 / 已连接设备数
        fun infoChip(text: String): TextView = liveLabel(ctx, text, 11.5f, withAlpha(primary, 0.94f), medium = true).apply {
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(ldpI(ctx, 10), 0, ldpI(ctx, 10), 0)
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 14f)
                setColor(if (textDark) Color.argb(22, 0, 0, 0) else Color.argb(28, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(32, 0, 0, 0) else Color.argb(42, 255, 255, 255))
            }
            isClickable = false
        }
        val chipsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val durationTv = infoChip("共享时长 ${HotspotSupport.formatDuration(0)}")
        hotspotDurationTv = durationTv
        chipsRow.addView(durationTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ldpI(ctx, 28)))
        val devicesTv = infoChip(snap.deviceLabel)
        hotspotDevicesTv = devicesTv
        chipsRow.addView(
            devicesTv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ldpI(ctx, 28)).apply { leftMargin = ldpI(ctx, 8) }
        )
        chipsRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        root.addView(chipsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 28)).apply { topMargin = ldpI(ctx, 11) })

        // 弹性留白，将两个操作按钮压到卡片底部
        root.addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))

        val buttonsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val offIcon = PowerGlyphDrawable(Color.WHITE)
        val offLabel = liveLabel(ctx, "关闭热点", 14f, Color.WHITE, medium = true).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val offBtn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            contentDescription = "关闭热点"
            setOnClickListener { boundCard?.let { cb.onHotspotOff(it) } }
        }
        offBtn.addView(ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(offIcon)
            isClickable = false
            isFocusable = false
        }, LinearLayout.LayoutParams(ldpI(ctx, 18), ldpI(ctx, 18)))
        offBtn.addView(offLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = ldpI(ctx, 6)
        })
        hotspotOffBtn = offBtn
        hotspotOffIcon = offIcon
        hotspotOffLabel = offLabel
        buttonsRow.addView(offBtn, LinearLayout.LayoutParams(0, ldpI(ctx, 45), 1f))

        val gearTint = Color.rgb(76, 78, 86)
        val settingsIcon = GearGlyphDrawable(gearTint)
        val settingsLabel = liveLabel(ctx, "热点设置", 14f, Color.rgb(30, 32, 38), medium = true).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val settingsBtn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            contentDescription = "热点设置"
            setOnClickListener { boundCard?.let { cb.onHotspotSettings(it) } }
        }
        settingsBtn.addView(ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(settingsIcon)
            isClickable = false
            isFocusable = false
        }, LinearLayout.LayoutParams(ldpI(ctx, 18), ldpI(ctx, 18)))
        settingsBtn.addView(settingsLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = ldpI(ctx, 6)
        })
        hotspotSettingsBtn = settingsBtn
        hotspotSettingsIcon = settingsIcon
        hotspotSettingsLabel = settingsLabel
        buttonsRow.addView(settingsBtn, LinearLayout.LayoutParams(0, ldpI(ctx, 45), 1f).apply { leftMargin = ldpI(ctx, 10) })
        root.addView(buttonsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 45)).apply { topMargin = ldpI(ctx, 10) })

        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        syncHotspotColors()
        refreshHotspot(card)
    }

    private fun syncHotspotColors() {
        val primary = clockPrimaryColor()
        val sub = withAlpha(primary, 0.68f)
        hotspotTitleTv?.setTextColor(primary)
        hotspotSubTv?.setTextColor(sub)
        hotspotSharedNumTv?.setTextColor(primary)
        hotspotSharedUnitTv?.setTextColor(withAlpha(primary, 0.92f))
        hotspotSharedLabelTv?.setTextColor(sub)
        hotspotSpeedNumTv?.setTextColor(primary)
        hotspotSpeedUnitTv?.setTextColor(withAlpha(primary, 0.92f))
        hotspotSpeedLabelTv?.setTextColor(sub)
        val chipText = withAlpha(primary, 0.94f)
        hotspotDurationTv?.setTextColor(chipText)
        hotspotDevicesTv?.setTextColor(chipText)
        val chipBg = GradientDrawable().apply {
            cornerRadius = ldp(ctx, 14f)
            setColor(if (textDark) Color.argb(22, 0, 0, 0) else Color.argb(28, 255, 255, 255))
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(32, 0, 0, 0) else Color.argb(42, 255, 255, 255))
        }
        hotspotDurationTv?.background = chipBg
        hotspotDevicesTv?.background = chipBg.constantState?.newDrawable()?.mutate()
        hotspotOffBtn?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(246, 139, 132), Color.rgb(238, 108, 108))
        ).apply {
            cornerRadius = ldp(ctx, 22.5f)
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(64, 255, 255, 255))
        }
        hotspotOffIcon?.setTintColor(Color.WHITE)
        hotspotOffLabel?.setTextColor(Color.WHITE)
        hotspotSettingsBtn?.background = GradientDrawable().apply {
            cornerRadius = ldp(ctx, 22.5f)
            setColor(if (textDark) Color.argb(186, 255, 255, 255) else Color.argb(210, 255, 255, 255))
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(90, 255, 255, 255))
        }
        hotspotSettingsIcon?.setTintColor(Color.rgb(76, 78, 86))
        hotspotSettingsLabel?.setTextColor(Color.rgb(30, 32, 38))
        hotspotSpark?.invalidate()
    }

    /** v1.3.97 热点卡片原地刷新：仅更新指标、共享时长与小波形，不重建整卡 */
    private fun refreshHotspot(card: IslandCard, now: Long = SystemClock.elapsedRealtime()) {
        val st = HotspotSupport.observe(card, now)
        hotspotSharedNumTv?.text = st.sharedNum
        hotspotSharedUnitTv?.text = st.sharedUnit
        hotspotSpeedNumTv?.text = st.speedNum
        hotspotSpeedUnitTv?.text = st.speedUnit
        hotspotDurationTv?.text = "共享时长 ${HotspotSupport.formatDuration(st.durationSec)}"
        hotspotDevicesTv?.text = st.deviceLabel
        hotspotSpark?.setData(st.samples, st.peakBps, textDark)
    }

    // ===================== v1.4.0 情景模式/免打扰专属展开卡（按当前激活情景动态识别 · 三开关 + 紧凑操作） =====================
    private fun buildDndLive(card: IslandCard, index: Int, total: Int) {
        val primary = clockPrimaryColor()
        val sub = withAlpha(primary, 0.68f)
        val scenario = card.title.trim().ifEmpty { "免打扰" }
        val ruleId = DndSupport.ruleIdOf(card.notif?.sbn?.tag)
        val manual = ruleId == DndSupport.MANUAL_RULE
        dndRuleId = ruleId
        val state = DndSupport.read(ctx, ruleId)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 18), ldpI(ctx, 14), ldpI(ctx, 18), ldpI(ctx, 12))
        }

        // 顶部：情景模式对应配色圆角方形徽章（睡眠/工作/个人/自定义/阅读等图标取自通知）+ 标题/副标题 + 右侧「已开启」状态胶囊
        val badgeColors = DndSupport.badgeColors(scenario)
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7), ldpI(ctx, 7))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(badgeColors.first, badgeColors.second)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ldp(ctx, 10.5f)
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(52, 255, 255, 255))
            }
            setImageDrawable(
                DndSupport.loadScenarioIcon(ctx, card.notif?.sbn?.notification)
                    ?: DndMoonGlyphDrawable(Color.WHITE)
            )
            isClickable = false
            isFocusable = false
            contentDescription = null
        }
        header.addView(badge, LinearLayout.LayoutParams(ldpI(ctx, 34), ldpI(ctx, 34)))

        val titleCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = liveLabel(ctx, scenario, 16.5f, primary, medium = true).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            letterSpacing = 0.01f
        }
        dndTitleTv = titleTv
        titleCol.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        dndSubTv = null
        header.addView(
            titleCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ldpI(ctx, 10) }
        )

        val statusPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ldpI(ctx, 8), 0, ldpI(ctx, 10), 0)
            background = GradientDrawable().apply {
                cornerRadius = ldp(ctx, 13f)
                setColor(if (textDark) Color.argb(24, 0, 0, 0) else Color.argb(34, 255, 255, 255))
                setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(34, 0, 0, 0) else Color.argb(46, 255, 255, 255))
            }
            isClickable = false
        }
        val green = Color.rgb(157, 230, 107)
        val statusDot = View(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(green) }
            isClickable = false
        }
        statusPill.addView(statusDot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 5) })
        val statusTv = liveLabel(ctx, "已开启", 10.5f, green, medium = true).apply { includeFontPadding = false }
        statusPill.addView(statusTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        dndStatusPill = statusPill
        dndStatusTv = statusTv
        dndStatusDot = statusDot
        header.addView(statusPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ldpI(ctx, 25)).apply { leftMargin = ldpI(ctx, 8) })
        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))

        // 分组小标题：允许打扰（弱化为分组说明，避免与标题抢层级）
        val sectionTv = liveLabel(ctx, "允许打扰", 12f, withAlpha(primary, 0.64f), medium = true).apply {
            includeFontPadding = false
            letterSpacing = 0.05f
        }
        root.addView(
            sectionTv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ldpI(ctx, 14)
            }
        )

        // 三行官方控制项：整行可点，右侧蓝色小开关反映系统 NotificationManager.Policy 实际状态
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        dndPanelBg = panel
        fun makeRow(
            label: String,
            toggle: DndToggle,
            checked: Boolean,
            onRow: (View) -> Unit,
            onSwitch: (DndSwitchView) -> Unit,
            onLabel: (TextView) -> Unit,
        ): View {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ldpI(ctx, 12), 0, ldpI(ctx, 10), 0)
                isClickable = true
                isFocusable = false
                isSoundEffectsEnabled = false
                contentDescription = label
                setOnClickListener { boundCard?.let { cb.onDndToggle(it, toggle) } }
            }
            val tv = liveLabel(ctx, label, 13.5f, primary, medium = true).apply {
                includeFontPadding = false
                maxLines = 1
            }
            row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sw = DndSwitchView(ctx).apply { setState(checked, textDark) }
            row.addView(sw, LinearLayout.LayoutParams(ldpI(ctx, 33), ldpI(ctx, 19)))
            onLabel(tv)
            onSwitch(sw)
            onRow(row)
            return row
        }
        fun makeDivider(): View = View(ctx).apply {
            setBackgroundColor(if (textDark) Color.argb(24, 0, 0, 0) else Color.argb(26, 255, 255, 255))
        }

        val rowAlarm = makeRow("允许闹钟响铃", DndToggle.ALARMS, state?.alarms == true, { dndAlarmRow = it }, { dndAlarmSwitch = it }, { dndAlarmLabelTv = it })
        val rowReminder = makeRow("允许日程提醒", DndToggle.REMINDERS, state?.reminders == true, { dndReminderRow = it }, { dndReminderSwitch = it }, { dndReminderLabelTv = it })
        val rowMedia = makeRow("允许媒体内容声音", DndToggle.MEDIA, state?.media == true, { dndMediaRow = it }, { dndMediaSwitch = it }, { dndMediaLabelTv = it })
        val div1 = makeDivider()
        val div2 = makeDivider()
        dndDivider1 = div1
        dndDivider2 = div2
        panel.addView(rowAlarm, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))
        panel.addView(div1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
            leftMargin = ldpI(ctx, 12); rightMargin = ldpI(ctx, 12)
        })
        panel.addView(rowReminder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))
        panel.addView(div2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
            leftMargin = ldpI(ctx, 12); rightMargin = ldpI(ctx, 12)
        })
        panel.addView(rowMedia, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 34)))
        root.addView(panel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = ldpI(ctx, 6)
        })

        // 操作区：左侧保持之前大号珊瑚胶囊「关闭免打扰」，右侧改为透明小字「免打扰设置 ›」
        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val offText = if (manual) "关闭免打扰" else "关闭$scenario"
        val settingsText = if (manual) "免打扰设置 ›" else "${scenario}设置 ›"
        val offIcon = PowerGlyphDrawable(Color.WHITE)
        val offLabel = liveLabel(ctx, offText, 14f, Color.WHITE, medium = true).apply {
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = ldpI(ctx, 150)
        }
        val offBtn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            contentDescription = offText
            setOnClickListener { boundCard?.let { cb.onDndOff(it) } }
        }
        offBtn.addView(ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(offIcon)
            isClickable = false
            isFocusable = false
        }, LinearLayout.LayoutParams(ldpI(ctx, 18), ldpI(ctx, 18)))
        offBtn.addView(offLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = ldpI(ctx, 6)
        })
        dndOffBtn = offBtn
        dndOffIcon = offIcon
        dndOffLabel = offLabel
        actionsRow.addView(offBtn, LinearLayout.LayoutParams(0, ldpI(ctx, 45), 1.2f))

        val settingsLabel = liveLabel(ctx, settingsText, 11.5f, withAlpha(primary, 0.74f), medium = false).apply {
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = ldpI(ctx, 150)
        }
        val settingsBtn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            background = null
            isClickable = true
            isFocusable = false
            isSoundEffectsEnabled = false
            contentDescription = if (manual) "免打扰设置" else "${scenario}设置"
            setOnClickListener { boundCard?.let { cb.onDndSettings(it) } }
        }
        settingsBtn.addView(settingsLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        dndSettingsBtn = settingsBtn
        dndSettingsIcon = null
        dndSettingsLabel = settingsLabel
        dndSettingsArrow = null
        actionsRow.addView(settingsBtn, LinearLayout.LayoutParams(0, ldpI(ctx, 45), 1f).apply { leftMargin = ldpI(ctx, 8) })
        root.addView(actionsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 45)).apply {
            topMargin = ldpI(ctx, 10)
        })

        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        syncDndColors()
        refreshDnd()
    }

    private fun syncDndColors() {
        val primary = clockPrimaryColor()
        val sub = withAlpha(primary, 0.68f)
        dndTitleTv?.setTextColor(primary)
        dndSubTv?.setTextColor(sub)
        dndAlarmLabelTv?.setTextColor(primary)
        dndReminderLabelTv?.setTextColor(primary)
        dndMediaLabelTv?.setTextColor(primary)
        dndAlarmSwitch?.setDarkTheme(textDark)
        dndReminderSwitch?.setDarkTheme(textDark)
        dndMediaSwitch?.setDarkTheme(textDark)
        dndPanelBg?.background = GradientDrawable().apply {
            cornerRadius = ldp(ctx, 16f)
            setColor(if (textDark) Color.argb(18, 0, 0, 0) else Color.argb(26, 255, 255, 255))
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(30, 0, 0, 0) else Color.argb(42, 255, 255, 255))
        }
        val divColor = if (textDark) Color.argb(24, 0, 0, 0) else Color.argb(26, 255, 255, 255)
        dndDivider1?.setBackgroundColor(divColor)
        dndDivider2?.setBackgroundColor(divColor)
        val green = if (textDark) Color.rgb(56, 160, 60) else Color.rgb(157, 230, 107)
        dndStatusPill?.background = GradientDrawable().apply {
            cornerRadius = ldp(ctx, 13f)
            setColor(if (textDark) Color.argb(24, 0, 0, 0) else Color.argb(34, 255, 255, 255))
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), if (textDark) Color.argb(34, 0, 0, 0) else Color.argb(46, 255, 255, 255))
        }
        dndStatusDot?.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(green) }
        dndStatusTv?.setTextColor(green)
        dndOffBtn?.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(246, 139, 132), Color.rgb(238, 108, 108))
        ).apply {
            cornerRadius = ldp(ctx, 22.5f)
            setStroke(ldpI(ctx, 1).coerceAtLeast(1), Color.argb(64, 255, 255, 255))
        }
        dndOffIcon?.setTintColor(Color.WHITE)
        dndOffLabel?.setTextColor(Color.WHITE)
        dndSettingsBtn?.background = null
        dndSettingsIcon?.setTintColor(withAlpha(primary, 0.72f))
        dndSettingsLabel?.setTextColor(withAlpha(primary, 0.74f))
        dndSettingsArrow?.setTextColor(withAlpha(primary, 0.72f))
    }

    /** v1.4.0 开关状态原地刷新：直接读取当前情景规则/免打扰策略，系统设置页修改也能同步显示 */
    private fun refreshDnd() {
        val state = DndSupport.read(ctx, dndRuleId ?: DndSupport.MANUAL_RULE) ?: return
        dndAlarmSwitch?.setState(state.alarms, textDark)
        dndReminderSwitch?.setState(state.reminders, textDark)
        dndMediaSwitch?.setState(state.media, textDark)
    }

    private fun buildGenericLive(card: IslandCard, index: Int, total: Int) {
        val appName = liveAppLabel(ctx, card.pkg).ifEmpty { "实况" }
        val accent = 0xFF5677FC.toInt()
        val n = try { card.notif?.sbn?.notification } catch (_: Throwable) { null }
        val extras = try { n?.extras } catch (_: Throwable) { null }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ldpI(ctx, 20), ldpI(ctx, 16), ldpI(ctx, 20), ldpI(ctx, 12))
        }
        root.addView(
            buildHeader(liveAppIcon(ctx, card.pkg) ?: FeedGlyphDrawable("generic", accent), "$appName · 实况", ""),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ldpI(ctx, 14), 0, 0)
        }
        val big = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        big.setImageDrawable(bigIconDrawable(card, null))
        hero.addView(big, LinearLayout.LayoutParams(ldpI(ctx, 64), ldpI(ctx, 64)))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.setPadding(ldpI(ctx, 14), 0, 0, 0)
        val titleTv = liveLabel(ctx, card.title, 21f, fg, medium = true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }
        genericTitleTv = titleTv
        col.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val isClockCard = card.notif?.sbn?.packageName == "com.hihonor.deskclock"
        val subText = if (isClockCard) {
            DeskClockText.display(
                card.notif?.sbn?.key ?: card.id,
                card.clock,
                card.subtitle,
                SystemClock.elapsedRealtime(),
            )
        } else card.subtitle
        if (subText.isNotEmpty()) {
            val subTv = liveLabel(ctx, subText, 13.5f, fgSub).apply {
                maxLines = 3; ellipsize = TextUtils.TruncateAt.END; setPadding(0, ldpI(ctx, 4), 0, 0)
            }
            genericSubTv = subTv
            col.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        hero.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(hero, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 明细：从通知 extras 挖大文本 / 多行文本 / 副标题 / 信息文本（v1.0.0 只取 EXTRA_BIG_TEXT，YOYO 实况卡正文空荡荡）
        val lines = ArrayList<String>()
        fun addLine(s: CharSequence?) {
            val t = s?.toString()?.trim() ?: return
            if (t.isEmpty() || t == card.title || t == card.subtitle || t == appName) return
            if (t.length > 56) return
            if (!lines.contains(t)) lines.add(t)
        }
        try {
            addLine(extras?.getCharSequence(Notification.EXTRA_BIG_TEXT))
            extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { addLine(it) }
            addLine(extras?.getCharSequence(Notification.EXTRA_SUB_TEXT))
            addLine(extras?.getCharSequence(Notification.EXTRA_INFO_TEXT))
            addLine(extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        } catch (_: Throwable) {}
        val shown = lines.take(3)
        extraLineCount = shown.size

        val prog = try { extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1 } catch (_: Throwable) { -1 }
        val progMax = try { extras?.getInt(Notification.EXTRA_PROGRESS_MAX, -1) ?: -1 } catch (_: Throwable) { -1 }
        genericHasProgress = prog >= 0 && progMax > 0
        var lineTop = ldpI(ctx, 14)
        if (genericHasProgress) {
            val pv = ProgressLineView(ctx).apply { this.accent = accent; setFraction((prog.toFloat() / progMax).coerceIn(0f, 1f)) }
            root.addView(pv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ldpI(ctx, 20)).apply { topMargin = ldpI(ctx, 12) })
            lineTop = ldpI(ctx, 8)
        }
        for (line in shown) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val dot = View(ctx).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) } }
            row.addView(dot, LinearLayout.LayoutParams(ldpI(ctx, 6), ldpI(ctx, 6)).apply { rightMargin = ldpI(ctx, 9) })
            row.addView(
                liveLabel(ctx, line, 13f, withAlpha(fg, 0.92f)).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = lineTop })
            lineTop = ldpI(ctx, 8)
        }
        root.addView(View(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildHintRow(index, total), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }
}
