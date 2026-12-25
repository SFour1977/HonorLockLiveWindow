package com.doubao.honorlive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToInt

/** v1.3.88 手电筒独立胶囊状态（与录音/时钟同级的系统实况） */
internal data class FlashlightInfo(
    val on: Boolean = false,
    val percent: Int = 60,
    val level: Int = 0,
    val maxLevel: Int = 1,
    val adjustable: Boolean = false,
    val since: Long = 0L,
) {
    val brightnessText: String get() = "亮度 $percent%"
}

/**
 * 手电筒开关与亮度桥接：
 * 直接复用 Android 14+ 标准 CameraManager Torch API（turnOnTorchWithStrengthLevel / getTorchStrengthLevel），
 * 注册 TorchCallback 后由系统立即回传当前开关与档位，因而无论用户从锁屏快捷键、控制中心还是模块滑杆触发都能保持一致。
 * 亮度百分比与硬件档位线性映射；不支持强度调节的硬件自动降级为固定 100%。
 */
internal object FlashlightSupport {
    const val PKG = "com.android.systemui"

    @Volatile
    var state: FlashlightInfo = FlashlightInfo()
        private set

    private val listeners = CopyOnWriteArraySet<(FlashlightInfo) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var appCtx: Context? = null
    private var manager: CameraManager? = null
    private var cameraId: String? = null
    private var maxLevel = 1
    private var defaultLevel = 1
    private var currentLevel = 0
    private var lastPercent = 60
    private var lastAppliedLevel = -1
    private var lastAppliedAt = 0L
    private var pendingLevel = -1
    private var applyPosted = false
    @Volatile private var torchOn = false
    private var started = false
    private var retryAttempt = 0
    private var strengthLogged = false
    private var strengthFailLogged = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeUnavailable(id: String) {
            if (id != cameraId) return
            torchOn = false
            pendingLevel = -1
            lastAppliedLevel = -1
            diag("torch unavailable camera=$id")
            emit(FlashlightInfo(on = false, percent = lastPercent, level = 0, maxLevel = maxLevel, adjustable = maxLevel > 1))
        }

        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (id != cameraId) return
            torchOn = enabled
            if (!enabled) {
                pendingLevel = -1
                lastAppliedLevel = -1
                diag("torch off")
                emit(FlashlightInfo(on = false, percent = lastPercent, level = 0, maxLevel = maxLevel, adjustable = maxLevel > 1))
                return
            }
            val lv = readTorchLevel(id).takeIf { it > 0 }
                ?: if (maxLevel > 1) (currentLevel.takeIf { it in 1..maxLevel } ?: defaultLevel) else 1
            currentLevel = lv
            val now = SystemClock.elapsedRealtime()
            val pct = if (now - lastAppliedAt < 900L && lv == lastAppliedLevel) lastPercent
                      else levelToPercent(lv)
            lastPercent = pct
            val since = if (state.on) state.since else System.currentTimeMillis()
            diag("torch on level=$lv/$maxLevel -> $pct%")
            emit(FlashlightInfo(on = true, percent = pct, level = lv, maxLevel = maxLevel, adjustable = maxLevel > 1, since = since))
        }

        override fun onTorchStrengthLevelChanged(id: String, newStrengthLevel: Int) {
            if (id != cameraId) return
            currentLevel = newStrengthLevel
            if (!torchOn) return
            val now = SystemClock.elapsedRealtime()
            val pct = if (now - lastAppliedAt < 900L && newStrengthLevel == lastAppliedLevel) lastPercent
                      else levelToPercent(newStrengthLevel)
            lastPercent = pct
            if (state.on) {
                emit(state.copy(percent = pct, level = newStrengthLevel, maxLevel = maxLevel, adjustable = maxLevel > 1))
            } else {
                emit(FlashlightInfo(on = true, percent = pct, level = newStrengthLevel, maxLevel = maxLevel, adjustable = maxLevel > 1, since = System.currentTimeMillis()))
            }
        }
    }

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext ?: ctx
        appCtx = app
        if (retryAttempt == 0) dumpSystemUiClasses(app)
        try {
            setup(app)
        } catch (t: Throwable) {
            diag("start failed: ${t.javaClass.simpleName}: ${t.message}")
            scheduleRetry()
        }
    }

    private fun setup(ctx: Context) {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm == null) {
            diag("CameraManager unavailable")
            scheduleRetry()
            return
        }
        var chosenId: String? = null
        var chosenChars: CameraCharacteristics? = null
        try {
            for (id in cm.cameraIdList) {
                val ch = try { cm.getCameraCharacteristics(id) } catch (_: Throwable) { continue }
                if (ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) continue
                val back = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                if (chosenId == null || back) {
                    chosenId = id
                    chosenChars = ch
                    if (back) break
                }
            }
        } catch (t: Throwable) {
            diag("enumerate cameras failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        val id = chosenId
        val chars = chosenChars
        if (id == null || chars == null) {
            diag("no flash camera found")
            scheduleRetry()
            return
        }
        cameraId = id
        manager = cm
        maxLevel = try {
            (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1).coerceAtLeast(1)
        } catch (_: Throwable) { 1 }
        defaultLevel = try {
            (chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: maxLevel).coerceIn(1, maxLevel)
        } catch (_: Throwable) { maxLevel }
        currentLevel = defaultLevel
        lastPercent = levelToPercent(defaultLevel)
        state = FlashlightInfo(on = false, percent = lastPercent, level = 0, maxLevel = maxLevel, adjustable = maxLevel > 1)
        diag("camera=$id maxLevel=$maxLevel defaultLevel=$defaultLevel adjustable=${maxLevel > 1}")
        try {
            cm.registerTorchCallback(torchCallback, mainHandler)
            retryAttempt = 0
        } catch (t: Throwable) {
            diag("registerTorchCallback failed: ${t.javaClass.simpleName}: ${t.message}")
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        started = false
        if (retryAttempt >= 8) {
            diag("give up start after $retryAttempt retries")
            return
        }
        retryAttempt++
        mainHandler.postDelayed({
            val c = appCtx ?: return@postDelayed
            start(c)
        }, 3000L)
    }

    fun addListener(listener: (FlashlightInfo) -> Unit) {
        listeners.add(listener)
        mainHandler.post {
            try { listener(state) } catch (_: Throwable) {}
        }
    }

    fun removeListener(listener: (FlashlightInfo) -> Unit) {
        listeners.remove(listener)
    }

    /** 滑杆拖动/点按调节亮度：0..100 映射到硬件 1..maxLevel 档，硬件不支持强度时降级为固定亮度 */
    fun setPercent(percent: Int) {
        val p = percent.coerceIn(1, 100)
        lastPercent = p
        val cm = manager
        val id = cameraId
        if (cm == null || id == null || !torchOn) return
        if (maxLevel <= 1) {
            emit(FlashlightInfo(on = true, percent = 100, level = 1, maxLevel = 1, adjustable = false, since = state.since))
            return
        }
        val lv = percentToLevel(p)
        currentLevel = lv
        emit(FlashlightInfo(on = true, percent = p, level = lv, maxLevel = maxLevel, adjustable = true, since = state.since))
        scheduleApplyLevel(lv)
    }

    fun turnOff() {
        val cm = manager
        val id = cameraId
        pendingLevel = -1
        applyPosted = false
        torchOn = false
        lastAppliedLevel = -1
        emit(FlashlightInfo(on = false, percent = lastPercent, level = 0, maxLevel = maxLevel, adjustable = maxLevel > 1))
        if (cm == null || id == null) return
        try {
            cm.setTorchMode(id, false)
            diag("turnOff request sent")
        } catch (t: Throwable) {
            diag("setTorchMode(false) failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun scheduleApplyLevel(level: Int) {
        pendingLevel = level
        if (applyPosted) return
        applyPosted = true
        mainHandler.postDelayed({
            applyPosted = false
            val lv = pendingLevel
            pendingLevel = -1
            if (lv >= 1) applyLevel(lv)
        }, 36L)
    }

    private fun applyLevel(level: Int) {
        val cm = manager ?: return
        val id = cameraId ?: return
        if (!torchOn) return
        try {
            cm.turnOnTorchWithStrengthLevel(id, level.coerceIn(1, maxLevel))
            lastAppliedLevel = level
            lastAppliedAt = SystemClock.elapsedRealtime()
            if (!strengthLogged) {
                strengthLogged = true
                diag("strength apply ok level=$level/$maxLevel")
            }
        } catch (t: Throwable) {
            if (!strengthFailLogged) {
                strengthFailLogged = true
                diag("strength apply failed level=$level/$maxLevel: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun readTorchLevel(id: String): Int {
        val cm = manager ?: return 0
        return try {
            cm.getTorchStrengthLevel(id)
        } catch (t: Throwable) {
            if (!strengthFailLogged) {
                strengthFailLogged = true
                diag("getTorchStrengthLevel failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            0
        }
    }

    private fun percentToLevel(percent: Int): Int {
        if (maxLevel <= 1) return 1
        return (percent * maxLevel / 100f).roundToInt().coerceIn(1, maxLevel)
    }

    private fun levelToPercent(level: Int): Int {
        if (maxLevel <= 1) return 100
        return (level * 100f / maxLevel).roundToInt().coerceIn(1, 100)
    }

    private fun emit(info: FlashlightInfo) {
        if (state == info) return
        state = info
        for (l in listeners) {
            try { l(info) } catch (_: Throwable) {}
        }
    }

    private fun diag(msg: String) {
        try { LockIslandHook.diag("flashlight: $msg") } catch (_: Throwable) {}
    }

    /** v1.6.15 直接读取 SystemUI 自带的手电筒矢量图标（flakelight_capsule_icon_on），与系统锁屏/胶囊样式一致 */
    fun loadSystemFlashlightIcon(ctx: Context, tint: Int? = null): Drawable? {
        val names = listOf("flashlight_capsule_icon_on", "flashlight_card_left_icon_on")
        try {
            val res = ctx.resources
            for (name in names) {
                var id = try { res.getIdentifier(name, "drawable", "com.android.systemui") } catch (_: Throwable) { 0 }
                if (id == 0) id = try { res.getIdentifier(name, "drawable", ctx.packageName) } catch (_: Throwable) { 0 }
                if (id == 0) continue
                val d = try { ctx.getDrawable(id) } catch (_: Throwable) { null }
                    ?: try { res.getDrawable(id, null) } catch (_: Throwable) { null }
                if (d != null) {
                    if (tint != null) { try { d.setTint(tint) } catch (_: Throwable) {} }
                    diag("system icon loaded name=$name")
                    return d
                }
            }
        } catch (_: Throwable) {}
        diag("system icon unavailable -> fallback glyph")
        return null
    }

    /** 启动时记录 SystemUI 手电筒相关类结构，便于在真机日志中核对厂商亮度实现 */
    private fun dumpSystemUiClasses(ctx: Context) {
        for (name in listOf(
            "com.android.systemui.FlashlightQsBrightnessActivity",
            "com.android.systemui.statusbar.policy.FlashlightControllerImpl",
            "com.android.systemui.statusbar.policy.FlashlightController",
        )) {
            try {
                val cls = Class.forName(name, false, ctx.classLoader)
                val methods = try { cls.declaredMethods.map { it.name }.distinct().take(24) } catch (_: Throwable) { emptyList() }
                val fields = try { cls.declaredFields.map { it.name }.distinct().take(20) } catch (_: Throwable) { emptyList() }
                diag("class $name methods=$methods fields=$fields")
            } catch (_: Throwable) {}
        }
    }
}

/** 手电筒矢量图标：与确认效果图一致的宽灯头 + 收腰握柄 + 中孔造型 */
internal class FlashlightGlyphDrawable(private var tint: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.FILL
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val head = Path()
    private val body = Path()
    private val hole = RectF()

    fun setTintColor(color: Int) {
        if (tint != color) {
            tint = color
            paint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val sx = b.width() / 24f
        val sy = b.height() / 24f
        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.scale(sx, sy)

        head.reset()
        head.addRoundRect(RectF(4.5f, 1.9f, 19.5f, 6.1f), 1.7f, 1.7f, Path.Direction.CW)
        body.reset()
        body.moveTo(7.3f, 6.0f)
        body.lineTo(16.7f, 6.0f)
        body.lineTo(15.2f, 10.2f)
        body.lineTo(15.1f, 19.0f)
        body.cubicTo(15.1f, 20.7f, 13.8f, 21.9f, 12.1f, 21.9f)
        body.cubicTo(10.4f, 21.9f, 9.1f, 20.7f, 9.1f, 19.0f)
        body.lineTo(9.0f, 10.2f)
        body.close()

        val layer = canvas.saveLayer(0f, 0f, 24f, 24f, null)
        canvas.drawPath(head, paint)
        canvas.drawPath(body, paint)
        clearPaint.color = Color.TRANSPARENT
        hole.set(11.0f, 13.0f, 13.0f, 17.9f)
        canvas.drawRoundRect(hole, 1.0f, 1.0f, clearPaint)
        canvas.restoreToCount(layer)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 原生风格电源键图标 */
internal class PowerGlyphDrawable(private var tint: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeWidth = 2.15f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arcRect = RectF(4.2f, 4.2f, 19.8f, 19.8f)

    fun setTintColor(color: Int) {
        if (tint != color) {
            tint = color
            paint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.scale(b.width() / 24f, b.height() / 24f)
        canvas.drawArc(arcRect, -58f, 296f, false, paint)
        canvas.drawLine(12f, 3.1f, 12f, 11.6f, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 滑杆下方低亮/高亮太阳图标 */
internal class SunGlyphDrawable(private var tint: Int, private val high: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        strokeCap = Paint.Cap.ROUND
    }

    fun setTintColor(color: Int) {
        if (tint != color) {
            tint = color
            paint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.scale(b.width() / 24f, b.height() / 24f)
        if (high) {
            paint.style = Paint.Style.FILL
            paint.strokeWidth = 0f
            canvas.drawCircle(12f, 12f, 3.7f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.9f
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f
            canvas.drawCircle(12f, 12f, 3.4f, paint)
            paint.strokeWidth = 1.7f
        }
        for (i in 0 until 8) {
            val a = Math.toRadians((i * 45).toDouble())
            val c = Math.cos(a).toFloat()
            val s = Math.sin(a).toFloat()
            canvas.drawLine(12f + c * 6.6f, 12f + s * 6.6f, 12f + c * 9.2f, 12f + s * 9.2f, paint)
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 系统手电筒亮度页同款横向大胶囊滑杆：左亮右暗，平直分界，无凸起圆钮 */
internal class FlashlightSliderView(ctx: Context) : View(ctx) {
    private val density = resources.displayMetrics.density
    private val pillPath = Path()
    private val pillRect = RectF()
    private val strokeRect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.1f
    }
    private var fraction = 0.6f
    private var fillTop = Color.rgb(248, 244, 238)
    private var fillBottom = Color.rgb(233, 229, 223)
    private var emptyColor = Color.argb(84, 12, 8, 12)
    private var strokeColor = Color.argb(54, 255, 255, 255)
    var onFractionChanged: ((Float, Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = false
        contentDescription = "手电筒亮度"
    }

    fun setProgressFraction(value: Float, fromUser: Boolean = false) {
        val f = value.coerceIn(0.01f, 1f)
        if (abs(f - fraction) > 0.0005f) {
            fraction = f
            invalidate()
            if (fromUser) onFractionChanged?.invoke(f, false)
        }
    }

    fun setStyleColors(fillTop: Int, fillBottom: Int, empty: Int, stroke: Int) {
        if (this.fillTop != fillTop || this.fillBottom != fillBottom || emptyColor != empty || strokeColor != stroke) {
            this.fillTop = fillTop
            this.fillBottom = fillBottom
            emptyColor = empty
            strokeColor = stroke
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        pillRect.set(0f, 0f, w, h)
        pillPath.reset()
        pillPath.addRoundRect(pillRect, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(pillPath)
        emptyPaint.color = emptyColor
        canvas.drawRect(0f, 0f, w, h, emptyPaint)
        val fw = w * fraction.coerceIn(0f, 1f)
        if (fw > 0f) {
            fillPaint.shader = LinearGradient(0f, 0f, 0f, h, fillTop, fillBottom, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, fw, h, fillPaint)
        }
        canvas.restore()

        val sw = strokePaint.strokeWidth
        strokeRect.set(sw / 2f, sw / 2f, w - sw / 2f, h - sw / 2f)
        strokePaint.color = strokeColor
        canvas.drawRoundRect(strokeRect, (h - sw) / 2f, (h - sw) / 2f, strokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val f = (event.x / width.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                setProgressFraction(f, fromUser = true)
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val f = (event.x / width.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                setProgressFraction(f, fromUser = true)
                onFractionChanged?.invoke(fraction, true)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}