package com.doubao.honorlive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.TextView
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.pow
import kotlin.math.sin

/** v1.3.63 荣耀录音机常驻通知状态（com.hihonor.soundrecorder） */
internal data class RecorderInfo(
    val paused: Boolean,
    val base: Long,
    val text: String,
    val seconds: Long,
)

/** 从录音机通知行读取运行/暂停状态与计时，供胶囊、展开卡、50ms ticker 共用 */
internal object RecorderSupport {
    const val PKG = "com.hihonor.soundrecorder"
    val timeRe = Regex("^\\d{1,2}[:：]\\d{2}(?::\\d{2})?$")

    fun isRecorderPkg(pkg: String?): Boolean = pkg == PKG

    /** 当前系统录音机应用图标（胶囊/展开卡共用，随系统图标变化同步） */
    fun loadAppIcon(ctx: Context): Drawable? {
        return try {
            ctx.packageManager.getApplicationIcon(PKG)
        } catch (_: Throwable) {
            try { ctx.packageManager.getApplicationIcon("com.android.soundrecorder") } catch (_: Throwable) { null }
        }
    }

    fun parseSeconds(text: String): Long? {
        val t = text.trim().replace('：', ':')
        if (!timeRe.matches(t)) return null
        val parts = t.split(':')
        val a = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val b = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return if (parts.size >= 3) {
            val c = parts[2].toLongOrNull() ?: return null
            a * 3600L + b * 60L + c
        } else {
            a * 60L + b
        }
    }

    fun format(totalSeconds: Long): String {
        val t = totalSeconds.coerceAtLeast(0L)
        val h = t / 3600L
        val m = (t % 3600L) / 60L
        val s = t % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun read(row: View?): RecorderInfo? {
        if (row == null) return null
        var chrono: Chronometer? = null
        var pauseTv: TextView? = null
        var timeTv: TextView? = null
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is Chronometer && chrono == null) {
                chrono = v
                return
            }
            if (v is TextView) {
                val entry = try { v.resources.getResourceEntryName(v.id) } catch (_: Throwable) { "" }
                val txt = try { v.text?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
                if (txt.isNotEmpty()) {
                    if (entry == "tv_pause_time" || entry == "chronometer") {
                        if (pauseTv == null) pauseTv = v
                    } else if (timeRe.matches(txt) && timeTv == null) {
                        timeTv = v
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                    if (chrono != null) return
                }
            }
        }
        try { walk(row) } catch (_: Throwable) {}
        val ch = chrono
        if (ch != null) {
            val base = try { ch.base } catch (_: Throwable) { -1L }
            val txt = try { ch.text?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
            val sec = parseSeconds(txt) ?: if (base > 0L) ((SystemClock.elapsedRealtime() - base).coerceAtLeast(0L) / 1000L) else 0L
            return RecorderInfo(paused = false, base = base, text = format(sec), seconds = sec)
        }
        val pausedText = try { pauseTv?.text?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
            .ifEmpty { try { timeTv?.text?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" } }
        if (pausedText.isEmpty()) return null
        val sec = parseSeconds(pausedText) ?: return null
        return RecorderInfo(paused = true, base = -1L, text = format(sec), seconds = sec)
    }

    fun display(info: RecorderInfo?, fallback: String = "", now: Long = SystemClock.elapsedRealtime()): String {
        if (info == null) return fallback
        if (!info.paused && info.base > 0L) {
            val sec = ((now - info.base).coerceAtLeast(0L)) / 1000L
            return format(sec)
        }
        val normalized = parseSeconds(info.text)?.let { format(it) }
        if (normalized != null) return normalized
        if (info.seconds > 0L) return format(info.seconds)
        return fallback
    }
}

/** v1.3.68 录音实时幅度总线：soundrecorder 进程 hook 音频字节后通过显式广播把峰值归一化值送到 SystemUI。
 *  未收到实时数据（作用域未勾选/未在录音）时，视图回退到原有装饰动画。 */
internal object RecorderAmp {
    const val ACTION = "com.doubao.honorlive.action.RECORDER_AMP"
    const val EXTRA_RAW = "raw"
    private const val CAP = 96
    private const val LIVE_WINDOW_MS = 700L
    private const val RESET_GAP_MS = 450L
    private const val HISTORY_MS = 260L
    private val history = FloatArray(CAP)
    private var count = 0
    @Volatile private var lastAt = 0L

    @Synchronized
    fun pushRaw(raw: Float) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt > RESET_GAP_MS) count = 0
        lastAt = now
        val v = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
        if (count >= CAP) {
            System.arraycopy(history, 1, history, 0, CAP - 1)
            history[CAP - 1] = v
        } else {
            history[count++] = v
        }
    }

    fun hasLive(now: Long = SystemClock.elapsedRealtime()): Boolean {
        val t = lastAt
        return t > 0L && now - t in 0..LIVE_WINDOW_MS
    }

    /** 取最近 maxSamples 个采样写入 out（旧→新），返回实际数量 */
    @Synchronized
    fun copyWindow(out: FloatArray, maxSamples: Int): Int {
        if (count <= 0 || maxSamples <= 0) return 0
        val take = min(min(count, maxSamples), out.size)
        val from = count - take
        for (j in 0 until take) out[j] = history[from + j]
        return take
    }

    @Synchronized
    fun reset() {
        count = 0
        lastAt = 0L
    }
}

/** 录音胶囊/展开卡左侧系统线性图标：麦克风 + 双侧声波 */
internal class RecorderGlyphDrawable(
    tintColor: Int = Color.argb(245, 255, 255, 255),
    private val paused: Boolean = false,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private var alphaMul = 255

    fun setTintColor(color: Int) {
        if (fill.color != color || stroke.color != color) {
            fill.color = color
            stroke.color = color
            invalidateSelf()
        }
    }

    fun setPaused(p: Boolean) {
        if (paused != p) invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val s = min(w, h)
        val cx = b.exactCenterX()
        val cy = b.exactCenterY() + s * 0.015f
        val sw = s * 0.072f
        stroke.strokeWidth = sw

        // 麦克风头（实心圆角胶囊）
        rect.set(cx - s * 0.105f, cy - s * 0.365f, cx + s * 0.105f, cy + s * 0.085f)
        canvas.drawRoundRect(rect, s * 0.105f, s * 0.105f, fill)

        // U 形支架 + 底座
        rect.set(cx - s * 0.225f, cy - s * 0.155f, cx + s * 0.225f, cy + s * 0.250f)
        canvas.drawArc(rect, 0f, 180f, false, stroke)
        canvas.drawLine(cx, cy + s * 0.250f, cx, cy + s * 0.390f, stroke)
        canvas.drawLine(cx - s * 0.115f, cy + s * 0.390f, cx + s * 0.115f, cy + s * 0.390f, stroke)

        // 两侧声波短条（暂停态弱化）
        val alphaBefore = fill.alpha
        val wavePaint = Paint(stroke).apply {
            alpha = if (paused) (alphaBefore * 0.45f).toInt() else alphaBefore
        }
        val vy = cy - s * 0.045f
        canvas.drawLine(cx - s * 0.345f, vy - s * 0.095f, cx - s * 0.345f, vy + s * 0.095f, wavePaint)
        canvas.drawLine(cx + s * 0.345f, vy - s * 0.095f, cx + s * 0.345f, vy + s * 0.095f, wavePaint)
        canvas.drawLine(cx - s * 0.445f, vy - s * 0.052f, cx - s * 0.445f, vy + s * 0.052f, wavePaint)
        canvas.drawLine(cx + s * 0.445f, vy - s * 0.052f, cx + s * 0.445f, vy + s * 0.052f, wavePaint)
    }

    override fun setAlpha(alpha: Int) {
        alphaMul = alpha.coerceIn(0, 255)
        fill.alpha = alphaMul
        stroke.alpha = alphaMul
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 录音停止按钮：白色圆角方块 */
internal class RecorderStopDrawable(tintColor: Int = Color.WHITE) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    fun setTintColor(color: Int) {
        if (fill.color != color) { fill.color = color; invalidateSelf() }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val s = min(w, h)
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val half = s * 0.205f
        val r = s * 0.085f
        rect.set(cx - half, cy - half, cx + half, cy + half)
        canvas.drawRoundRect(rect, r, r, fill)
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { fill.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 录音展开卡片/胶囊迷你实时声波：
 *  - 默认紧凑风格：白色竖条 + 右侧红色强调（胶囊左侧/展开可复用）
 *  - nativeStyle：仿系统录音机细圆角竖条 + 橙→粉→紫→蓝横向渐变（展开卡片）
 *  收到 soundrecorder 实时幅度时按真实峰值起伏（静音为小圆点），未收到时回退装饰动画；暂停冻结。 */
internal class RecorderWaveView(
    context: Context,
    private val barCount: Int = 42,
    private val accentStart: Int = 31,
    private val nativeStyle: Boolean = false,
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private var phase = 0f
    private var running = true
    private var accentColor = Color.rgb(255, 74, 61)
    private var barColor = Color.argb(214, 255, 255, 255)
    private var pausedDim = false
    private var gradient: LinearGradient? = null
    private var gradientW = 0
    private val liveVals = FloatArray(64)

    private val ticker = object : Runnable {
        override fun run() {
            if (!running || !isAttachedToWindow) return
            phase += 0.26f
            invalidate()
            handler.postDelayed(this, 42L)
        }
    }

    fun setColors(bar: Int, accent: Int) {
        if (barColor != bar || accentColor != accent) {
            barColor = bar
            accentColor = accent
            invalidate()
        }
    }

    fun setRunning(run: Boolean) {
        if (running == run) return
        running = run
        pausedDim = !run
        handler.removeCallbacks(ticker)
        if (run && isAttachedToWindow) handler.post(ticker) else invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(ticker)
        if (running) handler.post(ticker) else invalidate()
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    private fun ensureGradient(w: Float) {
        val iw = w.toInt().coerceAtLeast(1)
        if (gradient == null || gradientW != iw) {
            gradientW = iw
            val colors = intArrayOf(
                0xFFFFB25C.toInt(),
                0xFFFF8A6B.toInt(),
                0xFFE67DB8.toInt(),
                0xFF9D7CFF.toInt(),
                0xFF59A6FF.toInt(),
            )
            gradient = LinearGradient(
                0f, 0f, w, 0f, colors, floatArrayOf(0f, 0.26f, 0.49f, 0.73f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val n = barCount.coerceAtLeast(3)
        val padH = dp(if (nativeStyle) 2f else 1.2f)
        val usable = (w - padH * 2f).coerceAtLeast(1f)
        val slot = usable / n
        val barW = if (nativeStyle) {
            (slot * 0.50f).coerceIn(dp(2.0f), dp(3.4f))
        } else if (n <= 16) {
            (slot * 0.56f).coerceIn(dp(1.8f), dp(3.0f))
        } else {
            (slot * 0.46f).coerceIn(dp(1.6f), dp(3.2f))
        }
        val maxH = h * if (nativeStyle) 0.94f else 0.90f
        val cy = h * 0.5f
        val accentFrom = accentStart.coerceIn(0, n)
        val dimMul = if (pausedDim) (if (nativeStyle) 0.55f else 0.62f) else 1f
        val now = SystemClock.elapsedRealtime()
        val live = RecorderAmp.hasLive(now)
        val liveN = if (live) RecorderAmp.copyWindow(liveVals, n) else 0
        if (nativeStyle) {
            ensureGradient(w)
            paint.shader = gradient
            paint.color = Color.WHITE
        } else {
            paint.shader = null
        }
        for (i in 0 until n) {
            val t = (i + 0.5f) / n
            val env = sin((t * PI).toFloat()).coerceIn(0f, 1f).pow(1.15f)
            val wobble = 0.5f + 0.5f * abs(
                sin(phase * 0.92f + i * 0.56f) * 0.62f +
                sin(phase * 0.43f + i * 0.23f + 1.4f) * 0.38f
            )
            val fallbackAmp = (0.16f + 0.84f * env) * (0.34f + 0.66f * wobble)
            val raw = if (live) {
                val srcIdx = liveN - n + i
                if (srcIdx in 0 until liveN) liveVals[srcIdx] else 0f
            } else -1f
            val amp = if (raw >= 0f) {
                // 峰值归一化后走感知曲线，让轻声也能明显起伏、大声尖锐拉满
                (sqrt(raw) * 1.24f).coerceIn(0f, 1f)
            } else {
                fallbackAmp
            }
            val minH = if (nativeStyle) barW else dp(if (n <= 16) 2.0f else 3.0f)
            val bh = (maxH * amp).coerceAtLeast(minH)
            val cx = padH + slot * (i + 0.5f)
            rect.set(cx - barW * 0.5f, cy - bh * 0.5f, cx + barW * 0.5f, cy + bh * 0.5f)
            if (nativeStyle) {
                paint.alpha = (255 * dimMul).toInt().coerceIn(0, 255)
            } else if (i >= accentFrom) {
                paint.color = accentColor
                paint.alpha = (238 * dimMul).toInt().coerceIn(0, 255)
            } else {
                paint.color = barColor
                paint.alpha = (((barColor ushr 24) and 0xFF) * dimMul).toInt().coerceIn(0, 255)
            }
            canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, paint)
        }
    }

    private fun dp(v: Float): Float = v * density
}
