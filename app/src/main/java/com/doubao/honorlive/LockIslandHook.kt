package com.doubao.honorlive

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.AndroidAppHelper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.lang.reflect.Field
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 荣耀锁屏岛 v0.5.0。
 * 所有 Hook 点均由 Magic7 Pro (MagicOS 11.0.0.125) SystemUI.apk 反编译与真机日志实证：
 * - NotificationShadeWindowView / NotificationPanelView / NotificationStackScrollLayout
 * - StatusBarStateControllerImpl.setState (0=SHADE 1=KEYGUARD 2=SHADE_LOCKED 3=FS_USRSW)
 * - HnColumeContainer 同级控中/通知中心节点：
 *   HnControlCenterScrollView / HnControlCenterHeader / HnNotificationCenterHeader
 * - 底部快捷区：BottomToolsParentLayout / FlashlightToolLayout / BottomToolsLayout
 * - 时钟避让全链路统一拦截（常驻：收起态不避让、展开态平滑避让）：
 *   HwNotificationAreaCounterImpl.updateTopPosition / HwStackScrollAlgorithmImpl.getNtfTopPosition /
 *   KgInfoViewContainer.isClockNeedScaleInLockScreen & onTopPositionChanged
 * - 锁屏通知指纹避让双点拦截（默认开启「关闭锁屏通知指纹避让」，可在设置页自由开关）：
 *   HwNotificationAreaCounterImpl.countUpperTypeBottom(int, int) & setArea(int, int, boolean)
 * - 音乐锁屏：HnMediaControlPanelImpl (bindPlayer / enterMusicKeyGuard) & MusicKeyguardController (changeMode / forceExitMusicKeyguard)
 * - 荣耀实况卡片（外卖/打车/航班等）：DynamicCardView + NotificationCenterCardManager.dynamicCardMap
 *   (InteractionDynamicCardRecord.displayInfo.capsuleInfo.capsuleData / NotificationDynamicCardRecord.sbn)
 * - 锁屏通知下滑折叠与“数量”胶囊接管：
 *   HwStackScrollAlgorithmImpl.onKeyguardStackDragReleaseTouch / updateKeyguardNtfState
 *   KeyguardNotificationCountView (applyViewState / setAlpha / onTouchEvent)
 *
 * v0.5.0 实况通知接入、下滑收起替换“数量”与音乐锁屏全面接管：
 * 1. 接入荣耀自研 DynamicCardView 实况通知（外卖/打车/航班等）至「音乐 > 实况 > 普通」队列：
 *    主标题展示实时进度，副标题展示来源与状态，左图自动提取实况图标，点胶囊展开原厂通知列表（含完整实况卡）；
 * 2. 展开系统通知后向下滑动触发原厂“数量”折叠时，拦截并平滑收起回锁屏岛，同时移除点空白处收起（避免误触）；
 * 3. 全场景屏蔽原厂 KeyguardNotificationCountView（● N 个通知）；
 * 4. 音乐锁屏界面底部由锁屏岛接管，仅展示「非音乐通知」（实况 > 普通，无则自动隐藏），点击退出音乐锁屏并直接展开通知列表。
 */
class LockIslandHook : IXposedHookLoadPackage {
    companion object {
        private const val TAG = "[LockIsland]"
        val LOG_FILE = File("/sdcard/Download/lockisland_probe.log")
        const val WINDOW_CLASS = "com.android.systemui.statusbar.phone.NotificationShadeWindowView"
        const val PANEL_CLASS = "com.android.systemui.statusbar.phone.NotificationPanelView"
        const val STACK_CLASS = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"
        const val HW_STACK_CLASS = "com.android.systemui.statusbar.notification.stack.HwNotificationStackScrollLayoutImpl"
        const val EXPANDABLE_VIEW_CLASS = "com.android.systemui.statusbar.notification.row.ExpandableView"
        const val STATE_CLASS = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
        const val AREA_COUNTER_CLASS = "com.android.systemui.statusbar.notification.HwNotificationAreaCounterImpl"
        const val STACK_ALGO_CLASS = "com.android.systemui.statusbar.notification.HwStackScrollAlgorithmImpl"
        const val COUNT_VIEW_CLASS = "com.android.systemui.statusbar.notification.keyguard.KeyguardNotificationCountView"
        const val KG_INFO_CONTAINER_CLASS = "com.hihonor.keyguard.view.widget.KgInfoViewContainer"
        const val CLOCK_VIEW_PARENT_CLASS = "com.hihonor.keyguard.view.widget.ClockViewParent"
        const val MARGIN_RECORDER_CLASS = "com.hihonor.keyguard.amazinglockscreen.MarginRecorder"
        const val MEDIA_PANEL_CLASS = "com.android.systemui.media.HnMediaControlPanelImpl"
        const val MUSIC_KEYGUARD_CLASS = "com.hihonor.keyguard.MusicKeyguardController"
        const val KEYGUARD_BLUR_UTILS_CLASS = "com.hihonor.keyguard.util.KeyguardBlurUtils"
        const val VIEW_BLUR_CLASS = "com.hihonor.keyguard.support.ViewBlur"
        const val TRANSPARENCY_UTILS_CLASS = "com.hihonor.keyguard.util.SystemUIEffectsTransparencyUtils"
        const val KEYGUARD_ENGINE_MGR_CLASS = "com.hihonor.keyguard.colorpick.KeyguardEngineManager"
        const val BACKPLANE_PROVIDER_CLASS = "com.hihonor.keyguard.colorpick.viewdataprovider.BottomToolBackplaneDataProvider"
        const val ICON_PROVIDER_CLASS = "com.hihonor.keyguard.colorpick.viewdataprovider.BottomToolIconDataProvider"
        const val DYNAMIC_CARD_VIEW_CLASS = "com.hihonor.systemui.dynamicserver.view.DynamicCardView"
        const val DYNAMIC_CARD_MANAGER_CLASS = "com.hihonor.systemui.dynamicserver.manager.NotificationCenterCardManager"
        const val INTERACTION_CARD_RECORD_CLASS = "com.hihonor.systemui.dynamicserver.record.InteractionDynamicCardRecord"
        const val NOTIF_CARD_RECORD_CLASS = "com.hihonor.systemui.dynamicserver.record.NotificationDynamicCardRecord"
        const val WALLPAPER_EDITOR_PKG = "com.hihonor.wallpapereditor"
        const val DESKCLOCK_PKG = "com.hihonor.deskclock"
        const val FINGERPRINT_MANAGER_EX_CLASS = "com.hihonor.android.hardware.fingerprint.FingerprintManagerEx"
        const val FINGERPRINT_MANAGER_CLASS = "android.hardware.fingerprint.FingerprintManager"

        @Volatile var statusBarState = -1
        @Volatile var systemUiClassLoader: ClassLoader? = null
        @Volatile var keyguardViewManagerRef: WeakReference<Any>? = null

        fun diag(msg: String) {
            try { XposedBridge.log("$TAG $msg") } catch (_: Throwable) {}
            try { synchronized(LOG_FILE) { LOG_FILE.appendText("$TAG $msg\n") } } catch (_: Throwable) {}
        }
    }

    private fun findDeclaredDispatchTouch(cls: Class<*>): Class<*>? {
        var c: Class<*>? = cls
        while (c != null && c.name.startsWith("com.android.systemui.")) {
            try {
                c.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                return c
            } catch (_: NoSuchMethodException) {}
            c = c.superclass
        }
        return null
    }

    /**
     * v1.3.62：荣耀时钟的 raw/timer_tick 循环滴答最终都汇入 TimerMediaPlayer（j.y）的两个入口：
     * - j.y.h()：SoundPool.play（首次播放；SoundPool 加载完成回调 j.v.onLoadComplete 也会直接调它）
     * - j.y.l()：SoundPool.resume（暂停后恢复）
     * 除了 MultiTimerService 会先查 b0.x0.e() 再调 h()/l()，计时页 Fragment（multitimer.f）的
     * 刷新/onHiddenChanged 路径会绕过 x0.e() 直接调 h()/l()，所以只拦 x0.e() 仍会在锁屏
     * 卡片点击「继续」后响铃。这里保留 x0.e() 拦截的同时，始终在 keyguard 锁住时拦住
     * j.y.h()/j.y.l()（含 SoundPool 加载完成回调发出的 h()）；解锁后在时钟 App 内正常播放滴答。
     * 仅 hook DeskClock 进程，不影响 SystemUI 卡片点击。
     */
    private fun hookDeskClock(lpparam: XC_LoadPackage.LoadPackageParam) {
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded in $DESKCLOCK_PKG ===")
        var lastLogAt = 0L
        fun isKeyguardShowing(): Boolean {
            return try {
                val app = android.app.AndroidAppHelper.currentApplication()
                val km = app?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                km != null && (km.isKeyguardLocked || km.isDeviceLocked)
            } catch (_: Throwable) { false }
        }
        try {
            val cls = XposedHelpers.findClass("b0.x0", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(cls, "e", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (isKeyguardShowing()) {
                        p.result = false
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastLogAt > 800L) {
                            lastLogAt = now
                            diag("probe[dc]: x0.e() suppressed under keyguard (timer tick muted)")
                        }
                    }
                }
            })
            diag("probe[dc]: b0.x0.e hooked")
        } catch (t: Throwable) {
            diag("probe[dc]: b0.x0.e hook failed: ${t.message}")
        }
        // 无论 x0.e 是否 hook 成功，都始终拦截 TimerMediaPlayer 的 tick 播放/恢复入口（仅在锁屏时）
        try {
            val timerCls = XposedHelpers.findClass("j.y", lpparam.classLoader)
            for (m in listOf("h", "l")) {
                try {
                    XposedHelpers.findAndHookMethod(timerCls, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            if (isKeyguardShowing()) {
                                p.result = null
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastLogAt > 800L) {
                                    lastLogAt = now
                                    diag("probe[dc]: j.y.$m() suppressed under keyguard (timer tick muted)")
                                }
                            }
                        }
                    })
                    diag("probe[dc]: j.y.$m hooked")
                } catch (t2: Throwable) {
                    diag("probe[dc]: j.y.$m hook failed: ${t2.message}")
                }
            }
        } catch (t: Throwable) {
            diag("probe[dc]: j.y hook failed: ${t.message}")
        }
    }

    private fun hookWallpaperEditor(lpparam: XC_LoadPackage.LoadPackageParam) {
        val initCfg = Config.read()
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded in $WALLPAPER_EDITOR_PKG (noFpAvoid=${initCfg.disableFingerprintAvoidance}) ===")
        var cachedCfg = initCfg
        var lastReadMs = System.currentTimeMillis()
        fun shouldBypassFp(): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastReadMs > 500L) {
                cachedCfg = Config.read()
                lastReadMs = now
            }
            return cachedCfg.enabled && cachedCfg.disableFingerprintAvoidance
        }

        // 仅在壁纸/锁屏编辑器进程内拦截 hasEnrolledFingerprints，
        // 让 com.hihonor.gallery.wallpaper.clock.q0.g() 走无指纹避让分支，不影响系统真实指纹解锁与「指纹样式」入口
        try {
            val fpExCls = XposedHelpers.findClass(FINGERPRINT_MANAGER_EX_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(fpExCls, "hasEnrolledFingerprints", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (shouldBypassFp()) {
                        p.result = false
                    }
                }
            })
            diag("probe[we]: FingerprintManagerEx.hasEnrolledFingerprints hooked")
        } catch (t: Throwable) {
            diag("probe[we]: FingerprintManagerEx hook skipped: ${t.message}")
        }

        try {
            val fpCls = XposedHelpers.findClass(FINGERPRINT_MANAGER_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(fpCls, "hasEnrolledFingerprints", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (shouldBypassFp()) {
                        p.result = false
                    }
                }
            })
            diag("probe[we]: FingerprintManager.hasEnrolledFingerprints hooked")
        } catch (t: Throwable) {
            diag("probe[we]: FingerprintManager hook skipped: ${t.message}")
        }
    }

    // v1.3.68 录音实时幅度：soundrecorder 进程内 hook 原始 PCM 回调，峰值由独立工作线程广播给 SystemUI
    @Volatile private var srAudioFormat: Int = 2
    @Volatile private var srLatestRaw: Float = 0f
    @Volatile private var srLastDataAt: Long = 0L
    @Volatile private var srAppCtx: Context? = null
    private var srSendLogCount: Int = 0
    private var srWorkerStarted: Boolean = false

    private fun hookSoundRecorder(lpparam: XC_LoadPackage.LoadPackageParam) {
        diag("=== HonorLockIsland recorder amp hook v${BuildConfig.VERSION_NAME} in ${lpparam.packageName} ===")
        // 独立发送线程：避免在音频回调线程上做广播 Binder 调用，同时保证停止/暂停后自动断流
        if (!srWorkerStarted) {
            srWorkerStarted = true
            Thread({
                while (true) {
                    try { Thread.sleep(42L) } catch (_: InterruptedException) {}
                    val now = SystemClock.elapsedRealtime()
                    if (now - srLastDataAt <= 180L) {
                        val ctx = srAppCtx ?: AndroidAppHelper.currentApplication()?.also { srAppCtx = it }
                        if (ctx != null) {
                            try {
                                ctx.sendBroadcast(
                                    Intent(RecorderAmp.ACTION)
                                        .setPackage("com.android.systemui")
                                        .putExtra(RecorderAmp.EXTRA_RAW, srLatestRaw)
                                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                                )
                                if (srSendLogCount < 3) {
                                    srSendLogCount++
                                    diag("rec-amp: send raw=$srLatestRaw fmt=$srAudioFormat")
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }, "hlw-rec-amp").apply {
                isDaemon = true
                start()
            }
        }
        try {
            val ar = XposedHelpers.findClass("com.hihonor.soundrecorder.audiorecord.AudioRecorder", lpparam.classLoader)
            XposedBridge.hookAllMethods(ar, "createAudio", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val fmt = p.args?.getOrNull(3) as? Int
                    if (fmt != null) srAudioFormat = fmt
                    diag("rec-amp: createAudio args=${p.args?.joinToString(",") { it?.toString() ?: "null" }} fmt=$srAudioFormat")
                }
            })
            diag("rec-amp: AudioRecorder.createAudio hooked")
        } catch (t: Throwable) {
            diag("rec-amp: AudioRecorder hook skipped: ${t.message}")
        }
        try {
            val rec = XposedHelpers.findClass("com.hihonor.soundrecorder.detail.record.Recorder\$1", lpparam.classLoader)
            XposedBridge.hookAllMethods(rec, "recordOfByte", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val args = p.args ?: return
                    val buf = args.getOrNull(0) as? ByteArray ?: return
                    val off = ((args.getOrNull(1) as? Int) ?: 0).coerceIn(0, buf.size)
                    val want = (args.getOrNull(2) as? Int) ?: (buf.size - off)
                    val len = want.coerceIn(0, buf.size - off)
                    if (len <= 1) return
                    // 音频线程只做峰值计算与 volatile 写入，广播交给 hlw-rec-amp 线程
                    val raw = peakNormalized(buf, off, len, srAudioFormat)
                    srLatestRaw = raw
                    srLastDataAt = SystemClock.elapsedRealtime()
                }
            })
            diag("rec-amp: Recorder\$1.recordOfByte hooked")
        } catch (t: Throwable) {
            diag("rec-amp: Recorder\$1 hook skipped: ${t.message}")
        }
    }

    private fun peakNormalized(b: ByteArray, off: Int, len: Int, format: Int): Float {
        return try {
            when (format) {
                4 -> { // ENCODING_PCM_FLOAT
                    val fb = ByteBuffer.wrap(b, off, len).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    var peak = 0f
                    while (fb.hasRemaining()) {
                        val a = abs(fb.get())
                        if (a > peak) peak = a
                    }
                    peak.coerceIn(0f, 1f)
                }
                21 -> { // ENCODING_PCM_24BIT_PACKED 3 字节小端有符号
                    var peak = 0
                    var i = off
                    val end = off + len - 2
                    while (i < end) {
                        val u = ((b[i + 2].toInt() and 0xFF) shl 16) or
                                ((b[i + 1].toInt() and 0xFF) shl 8) or
                                (b[i].toInt() and 0xFF)
                        val a = if ((u and 0x800000) != 0) 0x1000000 - u else u
                        if (a > peak) peak = a
                        i += 3
                    }
                    (peak / 8388608f).coerceIn(0f, 1f)
                }
                22 -> { // ENCODING_PCM_32BIT 4 字节小端有符号
                    var peak = 0L
                    var i = off
                    val end = off + len - 3
                    while (i < end) {
                        val v = (b[i].toInt() and 0xFF) or
                                ((b[i + 1].toInt() and 0xFF) shl 8) or
                                ((b[i + 2].toInt() and 0xFF) shl 16) or
                                (b[i + 3].toInt() shl 24)
                        val a = kotlin.math.abs(v.toLong())
                        if (a > peak) peak = a
                        i += 4
                    }
                    (peak / 2147483648f).coerceIn(0f, 1f)
                }
                1 -> { // 8-bit
                    var peak = 0
                    var i = off
                    val end = off + len
                    while (i < end) {
                        val a = abs((b[i].toInt() and 0xFF) - 128)
                        if (a > peak) peak = a
                        i++
                    }
                    (peak / 128f).coerceIn(0f, 1f)
                }
                else -> { // 16-bit little-endian PCM
                    var peak = 0
                    var i = off
                    val end = off + len - 1
                    while (i < end) {
                        val v = (b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)
                        val a = abs(v.toShort().toInt())
                        if (a > peak) peak = a
                        i += 2
                    }
                    (peak / 32768f).coerceIn(0f, 1f)
                }
            }
        } catch (_: Throwable) {
            0f
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == WALLPAPER_EDITOR_PKG) {
            hookWallpaperEditor(lpparam)
            return
        }
        if (lpparam.packageName == DESKCLOCK_PKG) {
            hookDeskClock(lpparam)
            return
        }
        if (lpparam.packageName == RecorderSupport.PKG) {
            hookSoundRecorder(lpparam)
            return
        }
        if (lpparam.packageName == ImmersiveNaviHost.PKG_BAIDU || lpparam.packageName == ImmersiveNaviHost.PKG_AMAP) {
            ImmersiveNaviAppHooks.hook(lpparam)
            return
        }
        if (lpparam.packageName != "com.android.systemui") return
        systemUiClassLoader = lpparam.classLoader
        Island.globalCfg = Config.read()
        diag("=== HonorLockIsland v${BuildConfig.VERSION_NAME} loaded (noFpAvoid=${Island.globalCfg.disableFingerprintAvoidance}) ===")

        // 1. 状态门控
        try {
            val cls = XposedHelpers.findClass(STATE_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                cls, "setState", Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val nextState = p.args[0] as Int
                        statusBarState = nextState
                        Island.onStateEntering(nextState)
                    }
                    override fun afterHookedMethod(p: MethodHookParam) {
                        statusBarState = p.args[0] as Int
                        Island.onStateChanged()
                    }
                }
            )
            diag("probe: state controller hooked")
        } catch (t: Throwable) { diag("probe: state controller missing: ${t.message}") }

        // 2. 窗口顶层触摸分流
        var touchHooked = false
        for (targetName in listOf(WINDOW_CLASS, PANEL_CLASS)) {
            if (touchHooked) break
            try {
                val cls = XposedHelpers.findClass(targetName, lpparam.classLoader)
                val owner = findDeclaredDispatchTouch(cls)
                if (owner != null) {
                    XposedHelpers.findAndHookMethod(
                        owner, "dispatchTouchEvent", MotionEvent::class.java,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(p: MethodHookParam) {
                                val ev = p.args[0] as? MotionEvent ?: return
                                val host = p.thisObject as? View ?: return
                                if (Island.dispatchTouchIfHit(host, ev)) {
                                    p.result = true
                                    return
                                }
                                if (Island.observeExpandedStackTouch(ev)) {
                                    p.result = true
                                }
                            }
                        }
                    )
                    touchHooked = true
                    diag("probe: touch dispatch hooked on ${owner.name}")
                }
            } catch (t: Throwable) {
                diag("probe: touch hook skipped for $targetName: ${t.message}")
            }
        }

        // 2.1 v1.3.25 禁掉原系统锁屏底部上滑呼出的工具/组件面板（InfoCenterView / ToolBoxView 提升入口）
        try {
            val infoCls = XposedHelpers.findClass("com.hihonor.keyguard.view.widget.InfoCenterView", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                infoCls, "isInterestedEvent", MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        p.result = false
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                infoCls, "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val v = p.thisObject as? View ?: return
                        try { v.visibility = View.GONE } catch (_: Throwable) {}
                    }
                }
            )
            diag("probe: native bottom lift InfoCenterView hidden + touch disabled")
        } catch (t: Throwable) {
            diag("probe: InfoCenterView hook skipped: ${t.message}")
        }

        // 2.2 v1.3.26 杂志锁屏底部工具面板实际宿主是 MagazineDetailView（bottom_panel_magazine），
        // 仅拦截底部上滑热区与已展开控制区的触摸，保留中部/横向杂志壁纸滑动。
        try {
            val magCls = XposedHelpers.findClass("com.android.keyguard.hwlockscreen.magazine.MagazineDetailView", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                magCls, "isInterestedEvent", MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val ev = p.args[0] as? MotionEvent ?: return
                        if (ev.actionMasked != MotionEvent.ACTION_DOWN) return
                        val v = p.thisObject as? View ?: return
                        val h = v.height
                        if (h <= 0) return
                        var liftH = 0
                        try {
                            val adapter = XposedHelpers.getObjectField(v, "mAdapterNoAnimation")
                            if (adapter != null) {
                                liftH = (XposedHelpers.callMethod(adapter, "getLiftRespondHeight") as? Int) ?: 0
                            }
                        } catch (_: Throwable) {}
                        val density = v.resources.displayMetrics.density
                        val bottomZone = h - liftH - (50f * density).toInt()
                        var inControl = false
                        try {
                            val ctrl = XposedHelpers.getObjectField(v, "mMagazineControlView") as? View
                            if (ctrl != null && ctrl.visibility == View.VISIBLE && ctrl.width > 0 && ctrl.height > 0) {
                                val loc = IntArray(2)
                                ctrl.getLocationOnScreen(loc)
                                inControl = ev.rawX >= loc[0] && ev.rawX <= loc[0] + ctrl.width &&
                                        ev.rawY >= loc[1] && ev.rawY <= loc[1] + ctrl.height
                            }
                        } catch (_: Throwable) {}
                        if (ev.y >= bottomZone || inControl) {
                            p.result = false
                            diag("probe: magazine bottom lift blocked y=${ev.y.toInt()} h=$h liftH=$liftH inCtrl=$inControl")
                        }
                    }
                }
            )
            diag("probe: native magazine bottom panel touch disabled")
        } catch (t: Throwable) {
            diag("probe: MagazineDetailView hook skipped: ${t.message}")
        }

        // 3. 锁屏通知区：时钟避让 + 屏下指纹避让双点拦截
        try {
            val areaCls = XposedHelpers.findClass(AREA_COUNTER_CLASS, lpparam.classLoader)
            XposedBridge.hookAllConstructors(areaCls, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    Island.bindAreaCounter(p.thisObject)
                }
            })
            XposedHelpers.findAndHookMethod(
                areaCls,
                "updateTopPosition",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onUpdateTopPosition(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                areaCls,
                "countUpperTypeBottom",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onCountUpperTypeBottom(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                areaCls,
                "setArea",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onSetArea(p)
                    }
                }
            )
            diag("probe: HwNotificationAreaCounterImpl hooks installed (top + countUpperTypeBottom + setArea)")
        } catch (t: Throwable) {
            diag("probe: area counter hook failed: ${t.message}")
        }

        try {
            val algoCls = XposedHelpers.findClass(STACK_ALGO_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                algoCls,
                "getNtfTopPosition",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onGetNtfTopPosition(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                algoCls,
                "onKeyguardStackDragReleaseTouch",
                Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onKeyguardStackDragReleaseTouch(p)
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                algoCls,
                "updateKeyguardNtfState",
                Int::class.javaPrimitiveType,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.bindStackAlgo(p.thisObject)
                        Island.onUpdateKeyguardNtfState(p)
                    }
                }
            )
            try {
                val expViewCls = XposedHelpers.findClass(EXPANDABLE_VIEW_CLASS, lpparam.classLoader)
                XposedHelpers.findAndHookMethod(
                    algoCls,
                    "isResidentRowForNumber",
                    expViewCls,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) {
                            val row = p.args[0] as? View ?: return
                            if (Island.shouldFoldNonMediaRowInMusicKeyguard(row)) {
                                p.result = false
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                diag("probe: isResidentRowForNumber hook failed: ${t.message}")
            }
            diag("probe: HwStackScrollAlgorithmImpl hooks installed (top + dragRelease + updateNtfState + residentRow)")
        } catch (t: Throwable) {
            diag("probe: stack algo hook failed: ${t.message}")
        }

        try {
            val hwStackCls = XposedHelpers.findClass(HW_STACK_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                hwStackCls,
                "isNtfFullyFolded",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressClockScaleNow()) {
                            p.result = true
                        }
                    }
                }
            )
            diag("probe: HwNotificationStackScrollLayoutImpl.isNtfFullyFolded hooked")
        } catch (t: Throwable) {
            diag("probe: isNtfFullyFolded hook failed: ${t.message}")
        }

        try {
            val countCls = XposedHelpers.findClass(COUNT_VIEW_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                countCls,
                "setAlpha",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressNativeCountView()) {
                            p.args[0] = 0f
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                countCls,
                "applyViewState",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val v = p.thisObject as? View ?: return
                        if (Island.shouldSuppressNativeCountView()) {
                            v.alpha = 0f
                            v.visibility = View.INVISIBLE
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                countCls,
                "onTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressNativeCountView()) {
                            p.result = false
                        }
                    }
                }
            )
            diag("probe: KeyguardNotificationCountView suppression hooks installed")
        } catch (t: Throwable) {
            diag("probe: KeyguardNotificationCountView hook failed: ${t.message}")
        }

        try {
            val kgInfoCls = XposedHelpers.findClass(KG_INFO_CONTAINER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "isClockNeedScaleInLockScreen",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (Island.shouldSuppressClockScaleNow()) {
                            p.result = false
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "getCoefficientInLockScreen",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        if (!Island.shouldSuppressClockScaleNow()) return
                        try {
                            val clock = XposedHelpers.getObjectField(p.thisObject, "mClockViewContainer")
                            if (clock != null) {
                                val custom = XposedHelpers.callMethod(clock, "getCoefficientCustom") as? Float
                                if (custom != null) p.result = custom
                            }
                        } catch (_: Throwable) {}
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "getClockResetTranslationY",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val isInFsa = p.args.getOrNull(1) as? Boolean ?: false
                        if (!isInFsa && Island.shouldSuppressClockScaleNow()) {
                            p.result = 0f
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                kgInfoCls,
                "onTopPositionChanged",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onKgInfoTopPositionChanged(p)
                    }
                }
            )
            diag("probe: KgInfoViewContainer clock scale, NoLimitZoom coeff, transY & top hooks installed")
        } catch (t: Throwable) {
            diag("probe: KgInfoViewContainer hook failed: ${t.message}")
        }

        // 3b. 锁屏时钟与百变主题指纹避让解除（不影响实际屏下指纹图标与解锁功能）
        try {
            val clockParentCls = XposedHelpers.findClass(CLOCK_VIEW_PARENT_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                clockParentCls,
                "getPositionY",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        Island.onClockGetPositionY(p)
                    }
                }
            )
            diag("probe: ClockViewParent.getPositionY fingerprint-clamp bypass hooked")
        } catch (t: Throwable) {
            diag("probe: ClockViewParent hook failed: ${t.message}")
        }

        try {
            val marginCls = XposedHelpers.findClass(MARGIN_RECORDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                marginCls,
                "addFingerArea",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        val cfg = Island.globalCfg
                        if (cfg.enabled && cfg.disableFingerprintAvoidance) {
                            p.result = null
                        }
                    }
                }
            )
            diag("probe: MarginRecorder.addFingerArea bypass hooked")
        } catch (t: Throwable) {
            diag("probe: MarginRecorder hook skipped: ${t.message}")
        }

        // 4. 音乐锁屏模式切换拦截
        try {
            val mkCls = XposedHelpers.findClass(MUSIC_KEYGUARD_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(mkCls, "changeMode", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val modeName = p.args.firstOrNull()?.toString() ?: return
                    Island.mkEnterBlockedCall.remove()
                    // v1.3.18 展开大卡常驻时点播放键，系统会自动进入音乐锁屏导致背景页/时钟来回切换闪烁；这里直接拦截进入
                    if (modeName != "NORMAL" && Island.shouldBlockMusicKeyguardEnter()) {
                        p.result = null
                        Island.mkEnterBlockedCall.set(true)
                        LockIslandHook.diag("mk: blocked enter $modeName while live card sticky")
                        return
                    }
                    Island.onMusicKeyguardModeChanging(modeName)
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (Island.mkEnterBlockedCall.get() == true) {
                        // v1.3.18 被拦截的调用 after 回调仍会执行，不能把 musicKeyguardActive 置 true / 触发 NORMAL 收尾
                        Island.mkEnterBlockedCall.remove()
                        return
                    }
                    val modeName = p.args.firstOrNull()?.toString() ?: return
                    Island.onMusicKeyguardModeChanged(modeName)
                }
            })
            Island.musicKeyguardHooked = true
            diag("probe: MusicKeyguardController.changeMode hooked")
        } catch (t: Throwable) {
            diag("probe: MusicKeyguardController hook failed: ${t.message}")
        }

        // 5. 捕获荣耀原生媒体面板
        try {
            val mediaCls = XposedHelpers.findClass(MEDIA_PANEL_CLASS, lpparam.classLoader)
            XposedBridge.hookAllMethods(mediaCls, "bindPlayer", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val data = p.args.firstOrNull()
                    Island.onMediaPanelBound(p.thisObject, data)
                }
            })
            diag("probe: HnMediaControlPanelImpl.bindPlayer hooked")
        } catch (t: Throwable) {
            diag("probe: media panel hook failed: ${t.message}")
        }

        // 5b. 同步荣耀锁屏底部快捷按钮（手电筒/相机）的实时壁纸/音乐封面取色与前景色
        try {
            val bpCls = XposedHelpers.findClass(BACKPLANE_PROVIDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                bpCls,
                "onColorUpdated",
                Any::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val reason = p.args[1] as? Int ?: 0
                        if (reason == 100) return
                        Island.onBottomToolBackplaneColorUpdated(p.args[0])
                    }
                }
            )
            val iconCls = XposedHelpers.findClass(ICON_PROVIDER_CLASS, lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                iconCls,
                "onColorUpdated",
                Any::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val reason = p.args[1] as? Int ?: 0
                        if (reason == 100) return
                        Island.onBottomToolIconColorUpdated(p.args[0])
                    }
                }
            )
            diag("probe: BottomTool color-pick sync hooks installed")
        } catch (t: Throwable) {
            diag("probe: BottomTool color-pick hook skipped: ${t.message}")
        }

        // 5d. 捕获原生锁屏管理器：展开页上滑锁屏时拉起系统密码输入界面
        try {
            val skvmCls = XposedHelpers.findClass("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager", lpparam.classLoader)
            XposedBridge.hookAllConstructors(skvmCls, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    keyguardViewManagerRef = WeakReference(p.thisObject)
                    diag("probe: StatusBarKeyguardViewManager captured ${p.thisObject.javaClass.simpleName}")
                }
            })
            diag("probe: StatusBarKeyguardViewManager constructor hooked")
        } catch (t: Throwable) { diag("probe: StatusBarKeyguardViewManager hook failed: ${t.message}") }

        // 6. 通知栈挂载点
        try {
            val stackCls = XposedHelpers.findClass(STACK_CLASS, lpparam.classLoader)
            diag("probe: stack class found")
            XposedHelpers.findAndHookMethod(
                stackCls, "onAttachedToWindow",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val stack = p.thisObject as? ViewGroup ?: return
                        Island.attach(stack)
                    }
                }
            )
        } catch (t: Throwable) { diag("probe: stack class missing: ${t.message}") }
    }
}

/** v1.3.25 荣耀时钟通知行里的真实 Chronometer 状态（秒表 / 倒计时） */
internal data class DeskClockInfo(
    val base: Long,
    val countDown: Boolean,
    val chronometerVisible: Boolean,
)

/** v1.3.25 秒表/倒计时完整时间格式化：胶囊、展开大卡共用，运行态实时计算 */
internal object DeskClockText {
    val timeRe = Regex("^\\d{1,2}[:：]\\d{2}([:：]\\d{2})?([.,]\\d{1,2})?$")
    private val clockTimeRe = Regex("^(\\d{1,2})[:：](\\d{2})(?:[:：](\\d{2}))?(?:[.,](\\d{1,2}))?$")
    private val lastRunning = ConcurrentHashMap<String, String>()

    fun isModeText(t: String): Boolean =
        t.length in 2..6 && (t.contains("秒表") || t.contains("计时") || t.contains("倒计时") ||
            t.contains("闹钟") || t.contains("时钟"))

    fun titleOf(clock: DeskClockInfo?, texts: List<String>): String {
        val mode = texts.firstOrNull { isModeText(it) }
        if (mode != null) return mode
        return when {
            clock?.countDown == true -> "倒计时"
            clock != null -> "秒表"
            else -> "时钟"
        }
    }

    fun formatStopwatch(elapsedMs: Long): String {
        val t = elapsedMs.coerceAtLeast(0L)
        val totalSec = t / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val cs = (t % 1000L) / 10L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, cs)
        else String.format(Locale.US, "%02d:%02d.%02d", m, s, cs)
    }

    fun formatCountdown(remainingMs: Long): String {
        // 与 Android Chronometer 原生倒计时一致：向下取整，避免暂停/继续切换时比原生多 1 秒再回退
        val totalSec = if (remainingMs <= 0L) 0L else remainingMs / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun wholeSecondKey(text: String): String {
        val m = clockTimeRe.matchEntire(text.trim()) ?: return text
        val a = m.groupValues[1].toLongOrNull() ?: return text
        val b = m.groupValues[2].toLongOrNull() ?: return text
        val c = m.groupValues[3]
        val total = if (c.isEmpty()) a * 60L + b else a * 3600L + b * 60L + (c.toLongOrNull() ?: 0L)
        return total.toString()
    }

    /** 运行态按 Chronometer base 实时计算；暂停态优先沿用最后一次毫秒读数，否则用通知行可见整秒文本 */
    fun display(key: String, clock: DeskClockInfo?, fallbackText: String, now: Long = SystemClock.elapsedRealtime()): String {
        val info = clock ?: return fallbackText
        if (info.chronometerVisible && info.base > 0L) {
            val text = if (info.countDown) formatCountdown(info.base - now) else formatStopwatch(now - info.base)
            lastRunning[key] = text
            return text
        }
        val paused = fallbackText.trim().takeIf { timeRe.matches(it) } ?: ""
        val cached = lastRunning[key]
        if (paused.isNotEmpty() && cached != null && wholeSecondKey(cached) == wholeSecondKey(paused)) return cached
        if (paused.isNotEmpty()) return paused
        return cached ?: fallbackText.ifEmpty { "正在运行" }
    }
}

internal enum class CardTier(val priority: Int) {
    MUSIC(0),   // 1. 音乐通知
    LIVE(1),    // 2. 实况通知
    NORMAL(2),  // 3. 普通通知
}

internal data class NotifItem(
    val sbn: StatusBarNotification,
    val rowView: View?,
    val rowRedacted: Boolean?,
    /** v1.2.7 自定义通知布局（如荣耀时钟秒表/计时器）无 extras 标题正文，从实际通知行提取可见文字 */
    val customTexts: List<String> = emptyList(),
    /** v1.3.25 荣耀时钟通知里的 Chronometer 原始状态 */
    val clock: DeskClockInfo? = null,
    /** v1.3.63 荣耀录音机常驻通知的计时/暂停状态 */
    val recorder: RecorderInfo? = null,
) {
    val title: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
    val text: String get() = sbn.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""

    fun isMediaTransport(): Boolean {
        val n = sbn.notification
        if (n.category == Notification.CATEGORY_TRANSPORT) return true
        return try {
            @Suppress("DEPRECATION")
            n.extras?.get("android.mediaSession") != null
        } catch (_: Throwable) { false }
    }

    fun isLiveNotification(): Boolean {
        val n = sbn.notification
        val extras = n.extras
        if ((n.flags and 0x00080000) != 0) return true
        try {
            val promoted = XposedHelpers.callMethod(n, "hasPromotableCharacteristics") as? Boolean
            if (promoted == true) return true
        } catch (_: Throwable) {}
        if (extras != null) {
            try {
                for (k in extras.keySet()) {
                    val lk = k.lowercase()
                    if (lk.contains("capsule") || lk.contains("smart_island") ||
                        lk.contains("live_notification") || lk.contains("promoted_ongoing")
                    ) {
                        return true
                    }
                }
                if (extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) ||
                    extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
                ) return true
            } catch (_: Throwable) {}
        }
        when (n.category) {
            Notification.CATEGORY_NAVIGATION,
            Notification.CATEGORY_CALL,
            Notification.CATEGORY_ALARM,
            Notification.CATEGORY_STOPWATCH,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_WORKOUT,
            Notification.CATEGORY_LOCATION_SHARING -> return true
        }
        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        if (ongoing && extras != null) {
            val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            if (max > 0) return true
        }
        return false
    }
}

internal data class DynamicLiveItem(
    val key: String,
    val pkg: String,
    val title: String,
    val subtitle: String,
    val postTime: Long,
    val cardView: View?,
    val icon: android.graphics.drawable.Icon?,
    val brandColor: Int,
    val backingSbnKey: String? = null,
    /** v1.3.86 原生动态实况服务名/导航标识与原始可见文本，供折叠导航胶囊方案 C 解析 */
    val serviceName: String = "",
    val isNav: Boolean = false,
    val rawTexts: List<String> = emptyList(),
    val contentIntent: PendingIntent? = null,
)

internal data class NavCollapsedInfo(
    val road: String,
    val detail: String,
)

internal fun looksLikeNavigationService(
    pkg: String,
    appName: String,
    serviceName: String,
    category: String? = null,
): Boolean {
    if (category == Notification.CATEGORY_NAVIGATION) return true
    val p = pkg.lowercase(Locale.ROOT)
    if (p == "com.autonavi.minimap" || p == "com.baidu.baidumap" || p == "com.tencent.map" ||
        p == "com.google.android.apps.maps" || p.contains("autonavi") || p.contains("baidumap")
    ) return true
    val text = "$appName $serviceName".lowercase(Locale.ROOT)
    return text.contains("导航") || text.contains("地图") || text.contains("navigation") || text.contains("maps")
}

internal fun looksLikeNavigationTexts(rawParts: List<String>): Boolean {
    // v1.7.0 Rust 核心特别版：高频导航文本判定走 native（预编译正则），失败回退 Kotlin
    RustCore.looksLikeNavTexts(rawParts)?.let { return it }
    return looksLikeNavigationTextsKotlin(rawParts)
}

internal fun looksLikeNavigationTextsKotlin(rawParts: List<String>): Boolean {
    val timeRe = Regex("^(?:剩余|还需|约)?\\s*(?:\\d+\\s*(?:小时|分钟|分|秒)\\s*)+$")
    val distRe = Regex("^(?:剩余|还需|约)?\\s*\\d+(?:\\.\\d+)?\\s*(?:公里|千米|km|米|m)$", RegexOption.IGNORE_CASE)
    val etaRe = Regex("^(?:预计|约)?\\s*(\\d{1,2})[:：](\\d{2})\\s*(?:到达|到)?$")
    var hasTime = false
    var hasDist = false
    var hasEta = false
    for (raw in rawParts) {
        val segs = raw.split('·', '•', '|', '，', ',', ';', '；').map { it.trim() } + raw.trim()
        for (seg in segs) {
            if (seg.isEmpty()) continue
            val c = seg.replace(Regex("\\s+"), "")
            when {
                etaRe.matchEntire(c) != null -> hasEta = true
                timeRe.matches(c) -> hasTime = true
                distRe.matches(c) -> hasDist = true
            }
        }
    }
    return listOf(hasTime, hasDist, hasEta).count { it } >= 2
}

/**
 * v1.3.86 导航胶囊方案 C：
 * 将导航实况里的道路名与「剩余时间 / 距离 / 预计到达」从原始文本中拆出。
 * 只有真实存在的字段才会展示，缺项自动省略，不编造数据。
 */
internal fun parseNavCollapsedInfo(
    title: String,
    appName: String,
    rawParts: List<String>,
    fallbackSubtitle: String = "",
): NavCollapsedInfo {
    // v1.7.0 Rust 核心特别版：导航胶囊拆词/时分秒/距离/ETA 解析与正则在 native 预编译，失败回退 Kotlin
    RustCore.navParse(title, appName, rawParts, fallbackSubtitle)?.let { return it }
    return parseNavCollapsedInfoKotlin(title, appName, rawParts, fallbackSubtitle)
}

internal fun parseNavCollapsedInfoKotlin(
    title: String,
    appName: String,
    rawParts: List<String>,
    fallbackSubtitle: String = "",
): NavCollapsedInfo {
    val timeRe = Regex("^(?:剩余|还需|约)?\\s*(?:\\d+\\s*(?:小时|分钟|分|秒)\\s*)+$")
    val distRe = Regex("^(?:剩余|还需|约)?\\s*\\d+(?:\\.\\d+)?\\s*(?:公里|千米|km|米|m)$", RegexOption.IGNORE_CASE)
    val etaRe = Regex("^(?:预计|约)?\\s*(\\d{1,2})[:：](\\d{2})\\s*(?:到达|到)?$")
    val labelWords = setOf(
        "剩余时间", "剩余距离", "预计到达", "预计到达时间", "当前道路", "导航中",
        "实时更新", "打开导航", "剩余", "距离", "时间", "到达",
    )
    val titleTrim = title.trim()
    val times = ArrayList<String>()
    val dists = ArrayList<String>()
    val etas = ArrayList<String>()
    val roads = ArrayList<String>()

    fun cleanAppPrefix(raw: String): String {
        var t = raw.trim()
        if (appName.isNotEmpty()) {
            for (sep in listOf(" · ", "·", " ")) {
                val prefix = appName + sep
                if (t.startsWith(prefix, ignoreCase = true)) {
                    t = t.substring(prefix.length).trim()
                    break
                }
            }
        }
        return t
    }

    fun isRoadLike(t: String): Boolean {
        if (t.isEmpty() || t == titleTrim || t.equals(appName, true) || labelWords.contains(t)) return false
        if (t.contains("地图") || t.contains("导航") || t.contains("YOYO", ignoreCase = true)) return false
        if (t.contains("剩余") || t.contains("预计") || t.contains("到达")) return false
        if (t.length !in 2..24 || t.matches(Regex("^[\\d\\s.%:：]+$"))) return false
        val c = t.replace(Regex("\\s+"), "")
        if (timeRe.matches(c) || distRe.matches(c) || etaRe.matchEntire(c) != null) return false
        return true
    }

    fun addSegment(raw: String) {
        var t = raw.trim().trim('·', '•', '|', '，', ',', ';', '；', ' ', '\t').trim()
        if (t.isEmpty()) return
        t = cleanAppPrefix(t)
        if (t.isEmpty() || t == titleTrim || t.equals(appName, true)) return
        val compact = t.replace(Regex("\\s+"), "")
        val eta = etaRe.matchEntire(compact)
        if (eta != null) {
            val hh = eta.groupValues[1].padStart(2, '0')
            val mm = eta.groupValues[2]
            val value = "$hh:${mm}到达"
            if (!etas.contains(value)) etas.add(value)
            return
        }
        if (timeRe.matches(compact)) {
            val v = compact.removePrefix("剩余").removePrefix("还需").removePrefix("约")
            if (v.isNotEmpty() && !times.contains(v)) times.add(v)
            return
        }
        if (distRe.matches(compact)) {
            val v = compact.removePrefix("剩余").removePrefix("还需").removePrefix("约")
            if (v.isNotEmpty() && !dists.contains(v)) dists.add(v)
            return
        }
        if (isRoadLike(t) && !roads.contains(t)) roads.add(t)
    }

    val allTexts = ArrayList<String>()
    rawParts.filter { it.isNotBlank() }.forEach { allTexts.add(it) }
    if (fallbackSubtitle.isNotBlank()) allTexts.add(fallbackSubtitle)
    for (raw in allTexts) {
        val segs = raw.split('·', '•', '|', '，', ',', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (segs.size > 1) segs.forEach { addSegment(it) } else addSegment(raw)
    }

    val detail = listOfNotNull(times.firstOrNull(), dists.firstOrNull(), etas.firstOrNull())
        .joinToString(" · ")
    var road = ""
    val fallbackCleaned = cleanAppPrefix(fallbackSubtitle)
    val fallbackSegs = fallbackCleaned.split('·', '•', '|', '，', ',', ';', '；')
        .map { it.trim() }.filter { it.isNotEmpty() }
    if (fallbackSegs.size > 1) {
        road = fallbackSegs.firstOrNull { isRoadLike(it) } ?: ""
    } else if (isRoadLike(fallbackCleaned)) {
        road = fallbackCleaned
    }
    if (road.isEmpty()) road = roads.firstOrNull { it != titleTrim } ?: ""
    if (road.equals(appName, ignoreCase = true) || road == titleTrim) road = ""
    return NavCollapsedInfo(road, detail)
}

internal data class IslandCard(
    val id: String,
    val tier: CardTier,
    val pkg: String,
    val title: String,
    val subtitle: String,
    val postTime: Long,
    val media: MediaController? = null,
    val playing: Boolean = false,
    val notif: NotifItem? = null,
    val live: DynamicLiveItem? = null,
    val secret: Boolean = false,
    /** 外部实况通道（feed.json / 广播）注入的实况卡片，对应华为 Live View 的 liveViewData */
    val feed: LiveFeed.Feed? = null,
    /** v1.3.24 多条普通通知聚合胶囊：保存最上面 3 条通知的应用包名，用于叠放原生应用图标 */
    val stackPkgs: List<String>? = null,
    /** v1.3.24 聚合通知包含的全部通知 key，用于新消息到达检测与胶囊刷新 */
    val stackKeys: List<String>? = null,
    /** v1.3.25 荣耀时钟秒表/倒计时动态时间源 */
    val clock: DeskClockInfo? = null,
    /** v1.3.63 荣耀录音机独立实况胶囊动态时间源 */
    val recorder: RecorderInfo? = null,
    /** v1.3.88 手电筒独立实况胶囊动态亮度源 */
    val flashlight: FlashlightInfo? = null,
    /** v1.3.97 热点/网络共享独立实况胶囊：展开页走专用信息仪表卡 */
    val isHotspot: Boolean = false,
    /** v1.3.99 情景模式/免打扰独立实况胶囊：展开页走三开关专用控制卡 */
    val isDnd: Boolean = false,
)

/**
 * 荣耀原生同源液态玻璃胶囊容器：
 * - 接入荣耀原生 GPU 实时背景毛玻璃（KeyguardBlurUtils.drawBlurEffect -> ViewEx.setHnBlurParameters）；
 * - 实时同步两侧手电筒/相机快捷按钮的壁纸/音乐封面取色底色（BottomToolBackplaneDataProvider）与原厂高光折射描边；
 * - 常态零串色（不叠加冷蓝底色或常驻彩光）；手指按压时呈现柔和触点流光，按压左侧封面/图标时绽放取色光晕（单色图标用纯白柔光）。
 */
private class LiquidGlassCapsuleView(
    context: Context,
    var isFrontRole: Boolean = true,
) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val pillRect = RectF()
    private val clipPath = Path()

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var glowX = 0f
    private var glowY = 0f
    private var glowIntensity = 0f
    private var auraBoost = 0f
    private var rimBoost = 0f
    private var auraColor = Color.WHITE
    private var backplaneColor = Island.nativeBackplaneColor
    private var darkForeground = Island.isDarkForeground
    // 原生玻璃等级：0=未启用 1=KeyguardBlurUtils 2=ViewBlur同参layerBackdrop液态玻璃（自带EdgeLight）
    private var nativeBlurMode = 0
    private var nativeBlurSig = ""
    private var glowAnim: ValueAnimator? = null
    private var auraAnim: ValueAnimator? = null
    private var lastW = 0
    private var lastH = 0
    // 回退真玻璃模式：0=未上（渐变兜底） 1=荣耀 HnMaterial 液态玻璃 2=系统区域背景模糊
    private var glassMode = 0
    private var glassSig = ""

    init {
        setWillNotDraw(false)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
            }
        }
        clipToOutline = true
    }

    fun setAccentColor(color: Int) {
        if (auraColor != color) {
            auraColor = color
            if (auraBoost > 0.01f) invalidate()
        }
    }

    fun setThemeColors(backplane: Int, isDarkFg: Boolean) {
        if (backplaneColor != backplane || darkForeground != isDarkFg) {
            backplaneColor = backplane
            darkForeground = isDarkFg
            if (lastW > 0 && lastH > 0) rebuildFallbackShaders(lastW, lastH)
            invalidate()
        }
    }

    /** 实验模式：双胶囊均挂载同款原生真液态玻璃，支持物理角色互换零瞬移；按锁屏态动态切 window/in-window 采样 */
    fun refreshNativeBlur(force: Boolean = false) {
        if (skipBlurOnResize && !force) return
        if (width > 0 && height > 0) {
            val wb = Island.shouldUseWindowBackdrop(context)
            val sig = "${width}x$height:wb=$wb"
            if (!force && ((nativeBlurMode != 0 && sig == nativeBlurSig) ||
                    (nativeBlurMode == 0 && glassMode != 0 && sig == glassSig))) return
            nativeBlurMode = Island.applyNativeGlassBlur(context, this, height / 2)
            if (nativeBlurMode != 0) {
                nativeBlurSig = sig
            } else {
                if (force) glassSig = ""
                applySystemGlass()
            }
            rebuildFallbackShaders(width, height)
            invalidate()
        }
    }

    fun onPressDown(localX: Float, localY: Float, onIconArea: Boolean) {
        if (!isFrontRole) return
        glowX = localX
        glowY = localY
        animateGlow(1f, 110L)
        if (onIconArea) animateAura(1f, 130L)
    }

    fun onPressMove(localX: Float, localY: Float) {
        if (!isFrontRole) return
        glowX = localX
        glowY = localY
        invalidate()
    }

    fun onPressEnd() {
        animateGlow(0f, 240L)
        animateAura(0f, 260L)
    }

    fun setPullHighlight(progress: Float) {
        rimBoost = progress.coerceIn(0f, 1f)
        invalidate()
    }

    private fun animateGlow(target: Float, durationMs: Long) {
        glowAnim?.cancel()
        glowAnim = ValueAnimator.ofFloat(glowIntensity, target).apply {
            duration = durationMs
            addUpdateListener {
                glowIntensity = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun animateAura(target: Float, durationMs: Long) {
        auraAnim?.cancel()
        auraAnim = ValueAnimator.ofFloat(auraBoost, target).apply {
            duration = durationMs
            addUpdateListener {
                auraBoost = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }


    private fun rebuildFallbackShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val fh = h.toFloat()
        val r = Color.red(backplaneColor)
        val g = Color.green(backplaneColor)
        val b = Color.blue(backplaneColor)
        val rawA = Color.alpha(backplaneColor).coerceIn(28, 165)
        // 双卡均挂同款真液态玻璃，底色统一压薄避免重复压暗发灰
        val glassOn = nativeBlurMode != 0 || glassMode != 0
        val a = when {
            nativeBlurMode == 2 -> rawA.coerceAtMost(26)
            glassOn -> rawA.coerceAtMost(48)
            else -> rawA
        }
        bodyPaint.shader = null
        bodyPaint.color = Color.argb(a, r, g, b)
        val sheenA = if (darkForeground) 26 else 22
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, fh * 0.52f,
            intArrayOf(Color.argb(sheenA, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            null,
            Shader.TileMode.CLAMP
        )
    }

    /** v1.3.24 括号内形变期间宽度逐帧变化：跳过逐帧重挂原生材质，结束时 force 刷新一次 */
    var skipBlurOnResize = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w
        lastH = h
        if (skipBlurOnResize) {
            if (w > 0 && h > 0) {
                rebuildFallbackShaders(w, h)
                invalidate()
            }
            return
        }
        if (w > 0 && h > 0) {
            val wb = Island.shouldUseWindowBackdrop(context)
            val sig = "${w}x$h:wb=$wb"
            if (sig != nativeBlurSig || nativeBlurMode == 0) {
                nativeBlurMode = Island.applyNativeGlassBlur(context, this, h / 2)
                if (nativeBlurMode != 0) nativeBlurSig = sig
            }
        }
        rebuildFallbackShaders(w, h)
        if (nativeBlurMode == 0 && w > 0 && h > 0) post { applySystemGlass() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post {
            if (width > 0 && height > 0) {
                val wb = Island.shouldUseWindowBackdrop(context)
                val sig = "${width}x$height:wb=$wb"
                if (sig != nativeBlurSig || nativeBlurMode == 0) {
                    nativeBlurMode = Island.applyNativeGlassBlur(context, this, height / 2)
                    if (nativeBlurMode != 0) nativeBlurSig = sig
                }
            }
            if (nativeBlurMode == 0) applySystemGlass() else {
                rebuildFallbackShaders(width, height); invalidate()
            }
        }
    }

    override fun onDetachedFromWindow() {
        // 材质绑在窗口图层上，脱离后重挂要重新下发
        nativeBlurSig = ""
        glassSig = ""
        // v1.6.17 视图移除时取消按压缩放动画，避免残留 animator 持有已 detach 的视图与回调
        try { glowAnim?.cancel() } catch (_: Throwable) {}
        try { auraAnim?.cancel() } catch (_: Throwable) {}
        glowAnim = null
        auraAnim = null
        glowIntensity = 0f
        auraBoost = 0f
        super.onDetachedFromWindow()
    }

    private fun applySystemGlass() {
        if (width <= 0 || height <= 0 || !isAttachedToWindow) return
        val wb = Island.shouldUseWindowBackdrop(context)
        val sig = "${width}x$height:wb=$wb"
        if (sig == glassSig && glassMode != 0) return
        val radiusPx = height / 2f
        try {
            val m = "com.hihonor.android.graphics.material."
            val a = m + "atomiceffect."
            fun call(o: Any, name: String, types: Array<Class<*>>, vararg args: Any?) {
                o.javaClass.getMethod(name, *types).invoke(o, *args)
            }
            val mat = Class.forName(m + "HnLiquidGlassMaterial").getConstructor().newInstance()
            val blurCls = Class.forName(a + "BlurParamEx")
            val blur = blurCls.getConstructor().newInstance()
            call(blur, "setRadius", arrayOf(Float::class.javaPrimitiveType!!), 60f)
            call(blur, "setSaturation", arrayOf(Float::class.javaPrimitiveType!!), 1.4f)
            call(
                blur, "setBrightnessParams",
                arrayOf(
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!,
                ), 0f, 0f, 0f, 0f,
            )
            call(
                blur, "setMultiMaskColors",
                arrayOf(IntArray::class.java, Array<BlendMode>::class.java),
                intArrayOf(0x26B3B3B3, 0x00FFFFFF),
                arrayOf(BlendMode.LUMINOSITY, BlendMode.PLUS),
            )
            call(mat, "setBlurParamEx", arrayOf(blurCls), blur)
            val glassCls = Class.forName(a + "GlassParamEx")
            val glass = glassCls.getConstructor().newInstance()
            call(glass, "setRefraction", arrayOf(Float::class.javaPrimitiveType!!), 0.3f)
            call(glass, "setThickness", arrayOf(Float::class.javaPrimitiveType!!), 0.6f)
            call(glass, "setDepth", arrayOf(Float::class.javaPrimitiveType!!), 0.5f)
            call(glass, "setDispersion", arrayOf(Float::class.javaPrimitiveType!!), 0.2f)
            call(mat, "setGlassParamEx", arrayOf(glassCls), glass)
            val edgeCls = Class.forName(a + "EdgeLightParamEx")
            val edge = edgeCls.getConstructor().newInstance()
            call(edge, "setAngle", arrayOf(Int::class.javaPrimitiveType!!), 250)
            call(edge, "setThickness", arrayOf(Float::class.javaPrimitiveType!!), 6f)
            call(edge, "setColor", arrayOf(Int::class.javaPrimitiveType!!), 0x4DFFFFFF)
            call(mat, "setEdgeLightParamEx", arrayOf(edgeCls), edge)
            val shapeCls = Class.forName(a + "ShapeParamEx")
            @Suppress("UNCHECKED_CAST")
            val shapeEnum = Class.forName(a + "ShapeParamEx\$Shape") as Class<out Enum<*>>
            val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), radiusPx)
            call(mat, "setShapeParamEx", arrayOf(shapeCls), shape)
            val opt = Class.forName(m + "HnMaterialOpt").getConstructor().newInstance()
            call(opt, "setClearBackground", arrayOf(Boolean::class.javaPrimitiveType!!), true)
            call(opt, "setLayerBackdrop", arrayOf(Boolean::class.javaPrimitiveType!!), wb)
            val mgr = Class.forName(m + "HnMaterialManager")
            mgr.getMethod(
                "setHnMaterial", View::class.java,
                Class.forName(m + "HnMaterial"), opt.javaClass,
            ).invoke(null, this, mat, opt)
            glassMode = 1
            glassSig = sig
            rebuildFallbackShaders(width, height)
            invalidate()
            LockIslandHook.diag("glass: HnMaterial liquid glass applied $sig")
            return
        } catch (t: Throwable) {
            LockIslandHook.diag("glass: HnMaterial failed: ${t.message}")
        }
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE)
                as? android.view.WindowManager
            if (wm == null || !wm.isCrossWindowBlurEnabled) {
                LockIslandHook.diag("glass: cross-window blur disabled, gradient fallback")
                return
            }
            val vri = View::class.java.getMethod("getViewRootImpl").invoke(this)
                ?: return
            val bd = vri.javaClass.getMethod("createBackgroundBlurDrawable")
                .invoke(vri) as Drawable
            bd.javaClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
                .invoke(bd, (60f * density).toInt())
            bd.javaClass.getMethod(
                "setCornerRadius",
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            ).invoke(bd, radiusPx, radiusPx, radiusPx, radiusPx)
            bd.javaClass.getMethod("setColor", Int::class.javaPrimitiveType)
                .invoke(bd, Color.argb(48, 28, 34, 44))
            background = bd
            glassMode = 2
            glassSig = sig
            rebuildFallbackShaders(width, height)
            invalidate()
            LockIslandHook.diag("glass: region background blur applied $sig")
        } catch (t: Throwable) {
            LockIslandHook.diag("glass: region blur failed: ${t.message}")
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (w != lastW || h != lastH) {
            lastW = w; lastH = h
            if (!skipBlurOnResize) {
                val wb = Island.shouldUseWindowBackdrop(context)
                val sig = "${w}x$h:wb=$wb"
                if (sig != nativeBlurSig || nativeBlurMode == 0) {
                    nativeBlurMode = Island.applyNativeGlassBlur(context, this, h / 2)
                    if (nativeBlurMode != 0) nativeBlurSig = sig
                }
            }
            rebuildFallbackShaders(w, h)
            if (nativeBlurMode == 0 && !skipBlurOnResize) post { applySystemGlass() }
        }
        val fw = w.toFloat()
        val fh = h.toFloat()
        val radius = fh / 2f

        pillRect.set(0f, 0f, fw, fh)
        clipPath.reset()
        clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)

        // 1. 与手电筒/相机同源的自适应底色（原生玻璃开启时不叠加额外灰罩）
        canvas.drawRoundRect(pillRect, radius, radius, bodyPaint)
        if (nativeBlurMode == 0 && glassMode == 0) {
            canvas.drawRoundRect(pillRect, radius, radius, sheenPaint)
        }

        // 2. 左侧封面/图标取色光晕：常态零串色，仅在按压前卡左侧图标/封面时绽放（单色图标用纯白柔光）
        if (isFrontRole && auraBoost > 0.01f) {
            val auraCx = fh * 0.52f
            val auraCy = fh * 0.5f
            val auraRadius = fh * (0.95f + 0.45f * auraBoost)
            val baseAlpha = (118 * auraBoost).toInt().coerceIn(0, 132)
            val midAlpha = (baseAlpha * 0.42f).toInt()
            val cCenter = Color.argb(baseAlpha, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            val cMid = Color.argb(midAlpha, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            val cEdge = Color.argb(0, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor))
            auraPaint.shader = RadialGradient(
                auraCx, auraCy, auraRadius,
                intArrayOf(cCenter, cMid, cEdge),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(auraCx, auraCy, auraRadius, auraPaint)
        }

        // 3. 通用手指触点径向流光（按压时跟手柔光，中性纯白无冷蓝偏色）
        if (isFrontRole && glowIntensity > 0.01f) {
            val gRadius = fh * 1.45f
            val rgb = if (darkForeground) 0 else 255
            val centerAlpha = ((if (darkForeground) 42 else 108) * glowIntensity).toInt().coerceIn(0, 128)
            val midAlpha = ((if (darkForeground) 16 else 40) * glowIntensity).toInt().coerceIn(0, 60)
            glowPaint.shader = RadialGradient(
                glowX, glowY, gRadius,
                intArrayOf(
                    Color.argb(centerAlpha, rgb, rgb, rgb),
                    Color.argb(midAlpha, rgb, rgb, rgb),
                    Color.argb(0, rgb, rgb, rgb),
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(glowX, glowY, gRadius, glowPaint)
        }

        canvas.restore()

        // 4. 优先用 ViewBlur 原生 EdgeLight（nativeBlurMode==2 时已由材质绘制，避免双描边）；
        // 其余模式调用荣耀原厂液态高光描边，并在按压/上拉时叠加柔和反馈边
        val drewNativeRim = if (nativeBlurMode == 2) {
            true
        } else {
            Island.drawNativeHighlightStroke(canvas, w, h, clipPath)
        }
        val boost = if (isFrontRole) Math.max(glowIntensity * 0.7f, rimBoost) else 0f
        if (!drewNativeRim || boost > 0.02f) {
            val strokeW = (0.95f + 0.35f * boost) * density
            val rimRgb = if (darkForeground) 30 else 255
            val topLeftA = if (drewNativeRim) (78 * boost).toInt() else (128 + (78 * boost).toInt()).coerceAtMost(220)
            val midA = if (drewNativeRim) (28 * boost).toInt() else (36 + (42 * boost).toInt()).coerceAtMost(110)
            val botRightA = if (drewNativeRim) (56 * boost).toInt() else (96 + (64 * boost).toInt()).coerceAtMost(185)
            rimPaint.strokeWidth = strokeW
            rimPaint.shader = LinearGradient(
                0f, 0f, fw, fh,
                intArrayOf(
                    Color.argb(topLeftA, rimRgb, rimRgb, rimRgb),
                    Color.argb(midA, rimRgb, rimRgb, rimRgb),
                    Color.argb(botRightA, rimRgb, rimRgb, rimRgb),
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            val inset = strokeW / 2f
            pillRect.set(inset, inset, fw - inset, fh - inset)
            canvas.drawRoundRect(pillRect, radius - inset, radius - inset, rimPaint)
        }
    }
}

/** v1.3.25 原生通知堆叠胶囊图标；v1.3.84 扩展至最多 5 枚应用图标，4～5 枚采用满高 32dp + 紧叠排列 */
internal class NotificationStackDrawable(
    private val ctx: Context,
    pkgs: List<String>,
) : Drawable() {
    private val density = ctx.resources.displayMetrics.density
    // 同一应用无论多少条通知只保留一个图标，顺序沿用传入的最近通知/更新时间排序
    // v1.3.84 聚合通知最多展示 5 个不同应用图标（同一应用仍只保留 1 枚）
    private val icons: List<Drawable?> = pkgs.distinct().take(5).map { pkg ->
        try { ctx.packageManager.getApplicationIcon(pkg) } catch (_: Throwable) { null }
    }
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 96, 102, 112) }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(15, 12, 20)
    }
    private val clipPath = Path()
    private val rect = RectF()
    private var alphaMul = 255

    companion object {
        const val SLOT_HEIGHT_DP = 32f
        private const val ICON_RATIO = 0.84f
        /** v1.3.84 4～5 枚：图标撑满 32dp 槽高；5 枚采用 2/3 遮盖（仅露出 1/3），4 枚用略松的过渡比例 */
        private const val OVERLAP_4 = 0.58f
        private const val OVERLAP_5 = 2f / 3f

        private fun iconRatioForCount(count: Int): Float = if (count >= 4) 1f else ICON_RATIO

        fun overlapRatioForCount(n: Int): Float = when {
            n >= 5 -> OVERLAP_5
            n == 4 -> OVERLAP_4
            n == 3 -> 0.20f
            else -> 0.18f
        }

        /** 2 枚约 49dp、3 枚约 70dp、4 枚约 73dp、5 枚约 75dp：不挤占右侧「N 条通知」标题 */
        fun widthDpForCount(count: Int): Int {
            val n = count.coerceIn(1, 5)
            val icon = SLOT_HEIGHT_DP * iconRatioForCount(n)
            if (n <= 1) return SLOT_HEIGHT_DP.toInt()
            val step = icon * (1f - overlapRatioForCount(n))
            return Math.ceil((icon + step * (n - 1)).toDouble()).toInt()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val n = icons.size
        if (n <= 0) return
        val iconSize = h * iconRatioForCount(n)
        val step = if (n > 1) iconSize * (1f - overlapRatioForCount(n)) else 0f
        val contentW = iconSize + step * (n - 1)
        val startX = b.left + (w - contentW) / 2f
        val top = b.top + (h - iconSize) / 2f
        val cr = iconSize * 0.24f
        val showRim = n >= 4
        val baseSave = canvas.save()
        for (i in n - 1 downTo 0) {
            val lx = startX + step * i
            val inner = RectF(lx, top, lx + iconSize, top + iconSize)
            clipPath.reset()
            clipPath.addRoundRect(inner, cr, cr, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(clipPath)
            val ic = icons[i]
            if (ic != null) {
                ic.setBounds(inner.left.toInt(), inner.top.toInt(), inner.right.toInt(), inner.bottom.toInt())
                ic.alpha = alphaMul
                ic.draw(canvas)
            } else {
                fallbackPaint.alpha = alphaMul
                canvas.drawRect(inner, fallbackPaint)
            }
            canvas.restoreToCount(save)
            if (showRim) {
                // 极细深色分隔边，避免相邻同色图标叠在一起黏连
                rimPaint.strokeWidth = Math.max(1f, h * 0.018f)
                rimPaint.alpha = (74 * alphaMul / 255)
                canvas.drawRoundRect(inner, cr, cr, rimPaint)
            }
        }
        canvas.restoreToCount(baseSave)
    }

    override fun setAlpha(alpha: Int) { alphaMul = alpha.coerceIn(0, 255) }
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth(): Int = Math.round(widthDpForCount(icons.size) * density)
    override fun getIntrinsicHeight(): Int = Math.round(SLOT_HEIGHT_DP * density)
}

/** 原生质感圆角矢量播放/暂停图标 */
internal class PlayPauseDrawable(private var playing: Boolean) : Drawable() {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val path = Path()
    private var lastEffectSize = -1f

    fun setPlaying(isPlaying: Boolean) {
        if (playing != isPlaying) {
            playing = isPlaying
            invalidateSelf()
        }
    }

    fun setTintColor(color: Int) {
        if (barPaint.color != color || playPaint.color != color) {
            barPaint.color = color
            playPaint.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val iconSize = Math.min(w, h) * 0.78f
        if (playing) {
            val barW = iconSize * 0.24f
            val barH = iconSize * 0.84f
            val gap = iconSize * 0.26f
            val r = barW * 0.5f
            rect.set(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f)
            canvas.drawRoundRect(rect, r, r, barPaint)
            rect.set(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f)
            canvas.drawRoundRect(rect, r, r, barPaint)
        } else {
            if (Math.abs(iconSize - lastEffectSize) > 0.5f) {
                lastEffectSize = iconSize
                playPaint.pathEffect = CornerPathEffect(iconSize * 0.14f)
            }
            val halfH = iconSize * 0.46f
            val halfW = iconSize * 0.42f
            val offsetX = iconSize * 0.07f
            path.reset()
            path.moveTo(cx - halfW + offsetX, cy - halfH)
            path.lineTo(cx + halfW + offsetX, cy)
            path.lineTo(cx - halfW + offsetX, cy + halfH)
            path.close()
            canvas.drawPath(path, playPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        barPaint.alpha = alpha
        playPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        barPaint.colorFilter = colorFilter
        playPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** v1.3.59 荣耀时钟展开卡片：秒表复位图标（逆时针环形箭头，线性系统风格） */
internal class ClockResetDrawable(tint: Int = Color.argb(245, 255, 255, 255)) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.FILL
    }
    private val oval = RectF()
    private val head = Path()

    fun setTintColor(color: Int) {
        if (stroke.color != color || fill.color != color) {
            stroke.color = color
            fill.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY() + h * 0.01f
        val s = Math.min(w, h) / 24f
        val r = 6.1f * s
        stroke.strokeWidth = 2.15f * s
        oval.set(cx - r, cy - r, cx + r, cy + r)
        // 顺时针走过右侧/底部到左侧，左上留出开口
        canvas.drawArc(oval, -84f, 258f, false, stroke)
        head.reset()
        head.moveTo(cx + 0.4f * s, cy - 11.6f * s)
        head.lineTo(cx - 5.4f * s, cy - 6.9f * s)
        head.lineTo(cx + 0.4f * s, cy - 2.2f * s)
        head.close()
        canvas.drawPath(head, fill)
    }

    override fun setAlpha(alpha: Int) {
        stroke.alpha = alpha
        fill.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        stroke.colorFilter = colorFilter
        fill.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** v1.3.28 系统主题风格线性秒表/沙漏图标：时钟胶囊专用，白色细线（浅色壁纸自动切深色） */
/** v1.3.60 秒表「间隔」按钮：线性小旗图标 */
internal class ClockLapDrawable(tint: Int = Color.argb(245, 255, 255, 255)) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val flag = Path()

    fun setTintColor(color: Int) {
        if (stroke.color != color) { stroke.color = color; invalidateSelf() }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val s = Math.min(w, h) / 24f
        stroke.strokeWidth = 2.1f * s
        val x0 = cx - 4.6f * s
        canvas.drawLine(x0, cy - 8.2f * s, x0, cy + 8.4f * s, stroke)
        flag.reset()
        flag.moveTo(x0 + 0.4f * s, cy - 7.4f * s)
        flag.lineTo(cx + 7.6f * s, cy - 7.4f * s)
        flag.lineTo(cx + 4.6f * s, cy - 3.2f * s)
        flag.lineTo(cx + 7.6f * s, cy + 1.0f * s)
        flag.lineTo(x0 + 0.4f * s, cy + 1.0f * s)
        canvas.drawPath(flag, stroke)
    }

    override fun setAlpha(alpha: Int) { stroke.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { stroke.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** v1.3.60 时钟卡片「直接关闭」按钮：线性 × 图标 */
internal class ClockCloseDrawable(tint: Int = Color.argb(245, 255, 255, 255)) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun setTintColor(color: Int) {
        if (stroke.color != color) { stroke.color = color; invalidateSelf() }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val s = Math.min(w, h) / 24f
        stroke.strokeWidth = 2.2f * s
        val d = 5.2f * s
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, stroke)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, stroke)
    }

    override fun setAlpha(alpha: Int) { stroke.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { stroke.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class ClockGlyphDrawable(
    private val countDown: Boolean,
    tintColor: Int = Color.argb(245, 255, 255, 255),
) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.FILL
    }
    private var alphaMul = 255

    fun setTintColor(color: Int) {
        if (stroke.color != color || fill.color != color) {
            stroke.color = color
            fill.color = color
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val s = Math.min(w, h)
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val sw = s * 0.092f
        stroke.strokeWidth = sw
        if (countDown) {
            // 沙漏：上下横杆 + 双侧收腰玻璃曲线 + 底部沙堆
            val topY = cy - s * 0.34f
            val botY = cy + s * 0.34f
            val halfW = s * 0.21f
            canvas.drawLine(cx - halfW, topY, cx + halfW, topY, stroke)
            canvas.drawLine(cx - halfW, botY, cx + halfW, botY, stroke)
            val gapY = s * 0.035f
            val waist = s * 0.055f
            val path = Path()
            path.moveTo(cx - halfW * 0.82f, topY + gapY)
            path.cubicTo(cx - halfW * 0.82f, cy - s * 0.14f, cx - waist, cy - s * 0.05f, cx - waist, cy)
            path.cubicTo(cx - waist, cy + s * 0.05f, cx - halfW * 0.82f, cy + s * 0.14f, cx - halfW * 0.82f, botY - gapY)
            path.moveTo(cx + halfW * 0.82f, topY + gapY)
            path.cubicTo(cx + halfW * 0.82f, cy - s * 0.14f, cx + waist, cy - s * 0.05f, cx + waist, cy)
            path.cubicTo(cx + waist, cy + s * 0.05f, cx + halfW * 0.82f, cy + s * 0.14f, cx + halfW * 0.82f, botY - gapY)
            canvas.drawPath(path, stroke)
            val sand = Path()
            sand.moveTo(cx - s * 0.125f, botY - sw * 1.6f)
            sand.lineTo(cx + s * 0.125f, botY - sw * 1.6f)
            sand.lineTo(cx, cy + s * 0.12f)
            sand.close()
            canvas.drawPath(sand, fill)
        } else {
            // 秒表：圆形表盘 + 顶部按钮/侧按钮 + 指针
            val r = s * 0.30f
            val bodyCy = cy + s * 0.06f
            canvas.drawCircle(cx, bodyCy, r, stroke)
            canvas.drawLine(cx, bodyCy - r, cx, bodyCy - r - s * 0.105f, stroke)
            canvas.drawLine(cx - s * 0.115f, bodyCy - r - s * 0.105f, cx + s * 0.115f, bodyCy - r - s * 0.105f, stroke)
            val bx = cx + r * 0.70f
            val by = bodyCy - r * 0.70f
            canvas.drawLine(bx, by, bx + s * 0.095f, by - s * 0.095f, stroke)
            canvas.drawLine(cx, bodyCy, cx, bodyCy - r * 0.56f, stroke)
            canvas.drawLine(cx, bodyCy, cx + r * 0.45f, bodyCy + r * 0.25f, stroke)
        }
    }

    override fun setAlpha(alpha: Int) {
        alphaMul = alpha.coerceIn(0, 255)
        stroke.alpha = alphaMul
        fill.alpha = alphaMul
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        stroke.colorFilter = colorFilter
        fill.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 零 requestLayout 自绘页码点：切卡只调 invalidate()，避免触发全窗口重排惊动音乐锁屏布局/流光层 */
/** v1.3.24 多胶囊左右小括号：参考系统样式，仅在多卡时显示，横向滑动裁切在括号范围内 */
/** v1.3.24 横向切卡融合裁切容器：按水滴粘连轮廓裁切两张胶囊，并在颈部补齐液态玻璃高光描边 */
private class DropletClipLayout(context: Context) : FrameLayout(context) {
    private var morphClip: Path? = null
    private var oldContent: View? = null
    private var oldContentClip: Path? = null
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.1f * context.resources.displayMetrics.density
        color = Color.argb(64, 255, 255, 255)
    }

    fun setMorphClip(clip: Path?) {
        if (morphClip === clip) return
        morphClip = clip
        invalidate()
    }

    fun setOldContentOverlay(content: View?, clip: Path?) {
        if (oldContent === content && oldContentClip === clip) return
        oldContent = content
        oldContentClip = clip
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val clip = morphClip
        if (clip != null) {
            canvas.save()
            canvas.clipPath(clip)
        }
        val oc = oldContent
        val oclip = oldContentClip
        if (oc != null && oc.parent === this) {
            val t = drawingTime
            for (i in 0 until childCount) {
                val ch = getChildAt(i)
                if (ch === oc && oclip != null) {
                    canvas.save()
                    canvas.clipPath(oclip)
                    drawChild(canvas, ch, t)
                    canvas.restore()
                } else {
                    drawChild(canvas, ch, t)
                }
            }
        } else {
            super.dispatchDraw(canvas)
        }
        if (clip != null) {
            canvas.restore()
            canvas.drawPath(clip, rimPaint)
        }
    }
}

private class CapsuleBracketView(context: Context, private val isLeft: Boolean) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.6f * density
        color = Color.argb(150, 255, 255, 255)
    }
    private val path = Path()

    fun setDarkForeground(dark: Boolean) {
        val c = if (dark) Color.argb(118, 24, 24, 28) else Color.argb(150, 255, 255, 255)
        if (paint.color != c) {
            paint.color = c
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = paint.strokeWidth / 2f
        path.reset()
        if (isLeft) {
            // 左括号 "("：开口朝右（朝向胶囊），中段向左轻微鼓出
            path.moveTo(w - inset, inset)
            path.cubicTo(inset, h * 0.20f, inset, h * 0.80f, w - inset, h - inset)
        } else {
            // 右括号 ")"：镜像
            path.moveTo(inset, inset)
            path.cubicTo(w - inset, h * 0.20f, w - inset, h * 0.80f, inset, h - inset)
        }
        canvas.drawPath(path, paint)
    }
}

/** v1.3.24 可选括号样式：贴合胶囊左下角 / 右下角圆弧的小括号 */
private class CapsuleCornerBracketView(context: Context, private val isLeft: Boolean) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.6f * density
        color = Color.argb(150, 255, 255, 255)
    }
    private val rect = RectF()
    private val path = Path()
    private var capsuleHeightPx = 0

    fun setCapsuleHeight(px: Int) {
        if (capsuleHeightPx != px) {
            capsuleHeightPx = px
            invalidate()
        }
    }

    fun setDarkForeground(dark: Boolean) {
        val c = if (dark) Color.argb(118, 24, 24, 28) else Color.argb(150, 255, 255, 255)
        if (paint.color != c) {
            paint.color = c
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val capH = if (capsuleHeightPx > 0) capsuleHeightPx.toFloat() else (h - 8f * density)
        if (w <= 0f || capH <= 0f) return
        val r = capH / 2f
        val gap = 2.6f * density
        val bigR = r + gap
        val cx = if (isLeft) r else w - r
        val cy = r
        rect.set(cx - bigR, cy - bigR, cx + bigR, cy + bigR)
        path.reset()
        if (isLeft) {
            // 左下圆弧：长度与标准两侧括号一致（约 16dp 弧长），贴合胶囊左下圆弧
            path.addArc(rect, 128f, 36f)
        } else {
            path.addArc(rect, 16f, 36f)
        }
        canvas.drawPath(path, paint)
    }
}

private class PageDotsView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private var total = 0
    private var active = 0
    private var darkFg = false

    fun update(newTotal: Int, newActive: Int, isDarkFg: Boolean) {
        if (total == newTotal && active == newActive && darkFg == isDarkFg) return
        total = newTotal
        active = newActive
        darkFg = isDarkFg
        val targetVis = if (total > 1) VISIBLE else GONE
        if (visibility != targetVis) visibility = targetVis
        if (total > 1) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (total <= 1 || width <= 0 || height <= 0) return
        val maxDots = Math.min(total, 5)
        val mappedActive = if (total <= 5) active.coerceIn(0, maxDots - 1)
        else ((active * (maxDots - 1)) / (total - 1)).coerceIn(0, maxDots - 1)
        val activeColor = if (darkFg) Color.argb(216, 24, 24, 28) else Color.argb(232, 255, 255, 255)
        val idleColor = if (darkFg) Color.argb(72, 24, 24, 28) else Color.argb(92, 255, 255, 255)
        val activeW = 8f * density
        val idleW = 3f * density
        val dotH = 3f * density
        val gap = 3f * density
        val radius = dotH / 2f
        val totalW = activeW + (maxDots - 1) * idleW + (maxDots - 1) * gap
        var x = (width - totalW) / 2f
        val top = (height - dotH) / 2f
        for (i in 0 until maxDots) {
            val isCur = i == mappedActive
            val w = if (isCur) activeW else idleW
            paint.color = if (isCur) activeColor else idleColor
            rect.set(x, top, x + w, top + dotH)
            canvas.drawRoundRect(rect, radius, radius, paint)
            x += w + gap
        }
    }
}

internal object Island {
    private val controllers = WeakHashMap<ViewGroup, Controller>()

    /**
     * 提取荣耀 DynamicCardView 卡片内容区内的主图标（与胶囊态图标同源）。
     * 供 LiveWindowPanel.bigIconDrawable 调用，保证展开大卡与胶囊的实况图标一致。
     */
    fun extractCardViewIconDrawable(cardView: View?): Drawable? {
        if (cardView == null) return null
        val contentRoot = try {
            XposedHelpers.callMethod(cardView, "getCardContentView") as? View
        } catch (_: Throwable) { null } ?: cardView
        val density = contentRoot.resources.displayMetrics.density
        val minSide = (16f * density).toInt()
        val maxSide = (64f * density).toInt()
        var best: Drawable? = null
        var bestScore = Int.MIN_VALUE
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
            if (v is ImageView && v.drawable != null) {
                val w = v.width
                val h = v.height
                val score = if (w in minSide..maxSide && h in minSide..maxSide) {
                    1000 - Math.abs(w - h)
                } else if (w == 0 || h == 0) {
                    val dw = v.drawable.intrinsicWidth
                    val dh = v.drawable.intrinsicHeight
                    if (dw in 24..256 && dh in 24..256 && Math.abs(dw - dh) <= 32) 500 else -100
                } else -200
                if (score > bestScore) {
                    bestScore = score
                    best = v.drawable.constantState?.newDrawable()?.mutate() ?: v.drawable
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        try { walk(contentRoot) } catch (_: Throwable) {}
        return if (bestScore > 0) best else null
    }
    private val sbnFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val entryFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()

    // 通知区 / 时钟与指纹避让 / 锁屏折叠算法状态
    @Volatile private var areaCounterRef: WeakReference<Any>? = null
    @Volatile private var stackAlgoRef: WeakReference<Any>? = null
    @Volatile private var lastRealTop: Int = -1
    @Volatile private var internalTopPush = false
    @Volatile private var internalNtfStateUpdate = false
    @Volatile var globalCfg: Config.Cfg = Config.Cfg()
    @Volatile private var lastLoggedFpArea = ""
    @Volatile private var lastLoggedLiveSig = ""

    // 荣耀音乐锁屏模式状态
    @Volatile var musicKeyguardHooked = false
    @Volatile private var musicKeyguardActive = false
    val mkEnterBlockedCall = ThreadLocal<Boolean>()

    // 荣耀原生媒体面板状态
    @Volatile private var mediaPanelRef: WeakReference<Any>? = null
    @Volatile private var mediaDataRef: WeakReference<Any>? = null

    // 荣耀原生快捷按钮同步取色（与手电筒/相机同源，默认中性微白毛玻璃，不发蓝发黑）
    @Volatile var nativeBackplaneColor: Int = Color.argb(46, 255, 255, 255)
    @Volatile var nativeIconColor: Int = Color.WHITE
    @Volatile var isDarkForeground: Boolean = false
    @Volatile private var lastLoggedThemeSig = ""
    @Volatile private var lastLoggedGlassSig = ""

    private fun resolvePickedIntColor(colorObj: Any?): Int? {
        if (colorObj == null) return null
        val cl = LockIslandHook.systemUiClassLoader ?: return null
        return try {
            val mgrCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_ENGINE_MGR_CLASS, cl)
            val mgr = XposedHelpers.callStaticMethod(mgrCls, "getInstance") ?: return null
            val svc = XposedHelpers.callMethod(mgr, "getColorPickService") ?: return null
            XposedHelpers.callMethod(svc, "getIntColor", colorObj) as? Int
        } catch (_: Throwable) { null }
    }

    private fun isColorDark(color: Int): Boolean {
        val luma = (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
        return luma < 0.48f
    }

    /**
     * 对齐荣耀原生 KeyguardBusinessDataProvider.isTransparentBg() / GlassEffectStrategy (kge029.c) 规则：
     * - 音乐锁屏下背景由窗口内 MusicKeyguardContainer 绘制，必须关掉跨窗口穿透（setLayerBackdrop(false)），
     *   才能与手电筒/相机一样实时采样当前歌曲封面模糊背景；
     * - 普通锁屏下若为透明窗口壁纸（KeyguardWallpaper.needTransparentBackground() == true），
     *   走 setLayerBackdrop(true) 实时采样底层锁屏壁纸，静态/景深窗内壁纸则同样走窗内采样。
     */
    fun shouldUseWindowBackdrop(ctx: Context): Boolean {
        if (isInMusicKeyguardMode()) return false
        val cl = LockIslandHook.systemUiClassLoader ?: return true
        return try {
            val wpCls = XposedHelpers.findClass("com.hihonor.keyguard.wallpaper.KeyguardWallpaper", cl)
            val inst = XposedHelpers.callStaticMethod(wpCls, "getInst", ctx) ?: return true
            XposedHelpers.callMethod(inst, "needTransparentBackground") as? Boolean ?: true
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * 主胶囊原生玻璃下发：
     * - 返回 2：按荣耀 MagicOS 11 ViewBlur.blurIconBackground / GlassEffectStrategy 同款液态玻璃参数自建 HnMaterial，
     *   HnMaterialOpt 动态跟随 shouldUseWindowBackdrop(ctx) 设置 setLayerBackdrop(wb)（不走 setLayer(true)），
     *   普通锁屏采样实时锁屏壁纸、音乐锁屏实时采样 MusicKeyguardContainer 封面模糊背景，
     *   与两侧手电筒/相机完全同源且避免音乐播控下半部分流光闪烁；
     * - 返回 1：回退 KeyguardBlurUtils.drawBlurEffect 原生 GPU 毛玻璃；
     * - 返回 0：未启用，交由 applySystemGlass() 走 HnMaterial/区域模糊回退。
     */
    fun applyNativeGlassBlur(ctx: Context, view: View, cornerRadiusPx: Int): Int {
        val cl = LockIslandHook.systemUiClassLoader ?: return 0
        try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = try {
                XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            } catch (_: Throwable) { false }
            if (!open) return 0

            // 首选：与手电筒/相机按钮完全同参数的 HnMaterial 液态玻璃 + 动态 layerBackdrop（普通锁屏采壁纸，音乐锁屏采封面背景）
            try {
                val enableGlass = try {
                    XposedHelpers.callStaticMethod(blurCls, "isEnableGlass", ctx) as? Boolean ?: false
                } catch (_: Throwable) { false }
                if (enableGlass && view.height > 0) {
                    val useWindowBackdrop = shouldUseWindowBackdrop(ctx)
                    val mPkg = "com.hihonor.android.graphics.material."
                    val aPkg = mPkg + "atomiceffect."
                    try {
                        val viewBlurCls = XposedHelpers.findClass(LockIslandHook.VIEW_BLUR_CLASS, cl)
                        XposedHelpers.callStaticMethod(viewBlurCls, "removeBlur", view)
                    } catch (_: Throwable) {}

                    val factoryCls = XposedHelpers.findClass(mPkg + "HnMaterialFactory", cl)
                    val mat = XposedHelpers.callStaticMethod(factoryCls, "createMaterial", 2)
                    val isLiquid = try {
                        XposedHelpers.callStaticMethod(blurCls, "isLiquidGlassType", ctx) as? Boolean ?: true
                    } catch (_: Throwable) { true }
                    if (isLiquid) {
                        val glassCls = XposedHelpers.findClass(aPkg + "GlassParamEx", cl)
                        val glass = glassCls.getConstructor(
                            Int::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                        ).newInstance(0, 0f, 0.2f)
                        XposedHelpers.callMethod(glass, "setDepth", 0.5f)
                        XposedHelpers.callMethod(glass, "setDispersion", 0.3f)
                        XposedHelpers.callMethod(glass, "setThickness", 6.0f)
                        XposedHelpers.callMethod(mat, "setGlassParamEx", glass)
                    }

                    val blurParamCls = XposedHelpers.findClass(aPkg + "BlurParamEx", cl)
                    val blurParam = blurParamCls.getConstructor(
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).newInstance(10f, 1.3f, 0f, 2)
                    XposedHelpers.callMethod(blurParam, "setBrightnessParams", 0.08f, 0.08f, 0.08f, 0.08f)
                    XposedHelpers.callMethod(
                        blurParam,
                        "setMultiMaskColors",
                        intArrayOf(0x00FFFFFF, 0x00FFFFFF),
                        arrayOf(BlendMode.SRC_OVER, BlendMode.PLUS),
                    )
                    XposedHelpers.callMethod(mat, "setBlurParamEx", blurParam)

                    val shapeCls = XposedHelpers.findClass(aPkg + "ShapeParamEx", cl)
                    @Suppress("UNCHECKED_CAST")
                    val shapeEnum = XposedHelpers.findClass(aPkg + "ShapeParamEx\$Shape", cl) as Class<out Enum<*>>
                    val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                        .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), view.height / 2f)
                    XposedHelpers.callMethod(mat, "setShapeParamEx", shape)

                    val edgeCls = XposedHelpers.findClass(aPkg + "EdgeLightParamEx", cl)
                    val edge = edgeCls.getConstructor(
                        Int::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    ).newInstance(250, 6.0f)
                    XposedHelpers.callMethod(edge, "setColor", 0x4DFFFFFF)
                    XposedHelpers.callMethod(mat, "setEdgeLightParamEx", edge)

                    val opt = XposedHelpers.findClass(mPkg + "HnMaterialOpt", cl).getConstructor().newInstance()
                    try { XposedHelpers.callMethod(opt, "setClearBackground", true) } catch (_: Throwable) {}
                    XposedHelpers.callMethod(opt, "setLayerBackdrop", useWindowBackdrop)

                    val mgrCls = XposedHelpers.findClass(mPkg + "HnMaterialManager", cl)
                    mgrCls.getMethod(
                        "setHnMaterial",
                        View::class.java,
                        XposedHelpers.findClass(mPkg + "HnMaterial", cl),
                        opt.javaClass,
                    ).invoke(null, view, mat, opt)

                    val gSig = "viewblur-backdrop:${view.width}x${view.height}:wb=$useWindowBackdrop"
                    if (lastLoggedGlassSig != gSig) {
                        lastLoggedGlassSig = gSig
                        LockIslandHook.diag("glass: ViewBlur-matched glass applied (${view.width}x${view.height}, windowBackdrop=$useWindowBackdrop)")
                    }
                    return 2
                }
            } catch (t: Throwable) {
                LockIslandHook.diag("glass: ViewBlur-matched glass fallback: ${t.message}")
            }

            // 次选：KeyguardBlurUtils.drawBlurEffect
            XposedHelpers.callStaticMethod(blurCls, "drawBlurEffect", ctx, view, cornerRadiusPx)
            return 1
        } catch (_: Throwable) {
            return 0
        }
    }

    /**
     * 沉浸实况大卡版原生玻璃：与胶囊同源参数（ViewBlur 同款 HnMaterial 液态玻璃 + 动态 layerBackdrop），
     * 仅把形状从胶囊（height/2 圆角）换成卡片圆角 RRect。
     * 返回 2 = HnMaterial 液态玻璃已下发；1 = KeyguardBlurUtils 原生毛玻璃；0 = 未启用（走自绘回退）。
     */
    fun applyNativeGlassBlurRounded(ctx: Context, view: View, cornerRadiusPx: Float): Int {
        val cl = LockIslandHook.systemUiClassLoader ?: return 0
        try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = try {
                XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            } catch (_: Throwable) { false }
            if (!open) return 0
            try {
                val enableGlass = try {
                    XposedHelpers.callStaticMethod(blurCls, "isEnableGlass", ctx) as? Boolean ?: false
                } catch (_: Throwable) { false }
                if (enableGlass && view.height > 0) {
                    val useWindowBackdrop = shouldUseWindowBackdrop(ctx)
                    val mPkg = "com.hihonor.android.graphics.material."
                    val aPkg = mPkg + "atomiceffect."
                    try {
                        val viewBlurCls = XposedHelpers.findClass(LockIslandHook.VIEW_BLUR_CLASS, cl)
                        XposedHelpers.callStaticMethod(viewBlurCls, "removeBlur", view)
                    } catch (_: Throwable) {}

                    val factoryCls = XposedHelpers.findClass(mPkg + "HnMaterialFactory", cl)
                    val mat = XposedHelpers.callStaticMethod(factoryCls, "createMaterial", 2)
                    val isLiquid = try {
                        XposedHelpers.callStaticMethod(blurCls, "isLiquidGlassType", ctx) as? Boolean ?: true
                    } catch (_: Throwable) { true }
                    if (isLiquid) {
                        val glassCls = XposedHelpers.findClass(aPkg + "GlassParamEx", cl)
                        val glass = glassCls.getConstructor(
                            Int::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                            Float::class.javaPrimitiveType,
                        ).newInstance(0, 0f, 0.2f)
                        XposedHelpers.callMethod(glass, "setDepth", 0.5f)
                        XposedHelpers.callMethod(glass, "setDispersion", 0.3f)
                        XposedHelpers.callMethod(glass, "setThickness", 6.0f)
                        XposedHelpers.callMethod(mat, "setGlassParamEx", glass)
                    }

                    val blurParamCls = XposedHelpers.findClass(aPkg + "BlurParamEx", cl)
                    val blurParam = blurParamCls.getConstructor(
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).newInstance(10f, 1.3f, 0f, 2)
                    XposedHelpers.callMethod(blurParam, "setBrightnessParams", 0.08f, 0.08f, 0.08f, 0.08f)
                    XposedHelpers.callMethod(
                        blurParam,
                        "setMultiMaskColors",
                        intArrayOf(0x00FFFFFF, 0x00FFFFFF),
                        arrayOf(BlendMode.SRC_OVER, BlendMode.PLUS),
                    )
                    XposedHelpers.callMethod(mat, "setBlurParamEx", blurParam)

                    val shapeCls = XposedHelpers.findClass(aPkg + "ShapeParamEx", cl)
                    @Suppress("UNCHECKED_CAST")
                    val shapeEnum = XposedHelpers.findClass(aPkg + "ShapeParamEx\$Shape", cl) as Class<out Enum<*>>
                    val shape = shapeCls.getConstructor(shapeEnum, Float::class.javaPrimitiveType)
                        .newInstance(java.lang.Enum.valueOf(shapeEnum, "RRect"), cornerRadiusPx)
                    XposedHelpers.callMethod(mat, "setShapeParamEx", shape)

                    val edgeCls = XposedHelpers.findClass(aPkg + "EdgeLightParamEx", cl)
                    val edge = edgeCls.getConstructor(
                        Int::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    ).newInstance(250, 6.0f)
                    XposedHelpers.callMethod(edge, "setColor", 0x4DFFFFFF)
                    XposedHelpers.callMethod(mat, "setEdgeLightParamEx", edge)

                    val opt = XposedHelpers.findClass(mPkg + "HnMaterialOpt", cl).getConstructor().newInstance()
                    try { XposedHelpers.callMethod(opt, "setClearBackground", true) } catch (_: Throwable) {}
                    XposedHelpers.callMethod(opt, "setLayerBackdrop", useWindowBackdrop)

                    val mgrCls = XposedHelpers.findClass(mPkg + "HnMaterialManager", cl)
                    mgrCls.getMethod(
                        "setHnMaterial",
                        View::class.java,
                        XposedHelpers.findClass(mPkg + "HnMaterial", cl),
                        opt.javaClass,
                    ).invoke(null, view, mat, opt)

                    val gSig = "card-glass:${view.width}x${view.height}:r=${cornerRadiusPx.toInt()}:wb=$useWindowBackdrop"
                    if (lastLoggedGlassSig != gSig) {
                        lastLoggedGlassSig = gSig
                        LockIslandHook.diag("glass: card glass applied ($gSig)")
                    }
                    return 2
                }
            } catch (t: Throwable) {
                LockIslandHook.diag("glass: card glass fallback: ${t.message}")
            }
            XposedHelpers.callStaticMethod(blurCls, "drawBlurEffect", ctx, view, cornerRadiusPx.toInt())
            return 1
        } catch (_: Throwable) {
            return 0
        }
    }

    fun drawNativeHighlightStroke(canvas: Canvas, w: Int, h: Int, path: Path): Boolean {
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val blurCls = XposedHelpers.findClass(LockIslandHook.KEYGUARD_BLUR_UTILS_CLASS, cl)
            val open = XposedHelpers.callStaticMethod(blurCls, "isTransparentModeOpen") as? Boolean ?: false
            if (!open) return false
            val transCls = XposedHelpers.findClass(LockIslandHook.TRANSPARENCY_UTILS_CLASS, cl)
            XposedHelpers.callStaticMethod(transCls, "drawHighLightStroke", canvas, w, h, path)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun onBottomToolBackplaneColorUpdated(colorObj: Any?) {
        val c = resolvePickedIntColor(colorObj) ?: return
        nativeBackplaneColor = c
        notifyAdaptiveAppearanceChanged()
    }

    fun onBottomToolIconColorUpdated(colorObj: Any?) {
        val c = resolvePickedIntColor(colorObj) ?: return
        nativeIconColor = c
        isDarkForeground = isColorDark(c)
        notifyAdaptiveAppearanceChanged()
    }

    /** 首次挂载时直接从右侧相机快捷按钮背景读取当前颜色，确保首帧即对齐两侧按钮 */
    fun seedColorsFromShortcut(shortcut: View?) {
        if (shortcut == null) return
        try {
            val bgView = XposedHelpers.getObjectField(shortcut, "mToolsIconBackground") as? View
            val gd = bgView?.background as? GradientDrawable
            val c = gd?.color?.defaultColor
            if (c != null && c != 0) {
                nativeBackplaneColor = c
            }
        } catch (_: Throwable) {}
    }

    private fun notifyAdaptiveAppearanceChanged() {
        val sig = String.format("bp=#%08X fg=#%08X darkFg=%b", nativeBackplaneColor, nativeIconColor, isDarkForeground)
        if (sig != lastLoggedThemeSig) {
            lastLoggedThemeSig = sig
            LockIslandHook.diag("theme: synced $sig")
        }
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.applyAdaptiveAppearance() }
    }

    private val OVERLAY_SIBLING_CLASSES = setOf(
        "com.android.systemui.controllercenter.HnControlCenterScrollView",
        "com.android.systemui.controllercenter.HnControlCenterHeader",
        "com.android.systemui.statusbar.notification.header.HnNotificationCenterHeader",
    )

    fun bindAreaCounter(counter: Any) {
        areaCounterRef = WeakReference(counter)
    }

    fun bindStackAlgo(algo: Any) {
        stackAlgoRef = WeakReference(algo)
    }

    private fun anyShadeOverlayOpen(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isShadeOverlayOpenPublic() }
    }

    fun shouldSuppressNativeCountView(): Boolean {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return false
        if (LockIslandHook.statusBarState != 1) return false
        if (anyShadeOverlayOpen()) return false
        return true
    }

    /** 音乐锁屏下：放行音乐播放器卡（MediaContainerView），将其余常驻卡（外卖等 DynamicCardView / 新通知）收进锁屏岛 */
    fun shouldFoldNonMediaRowInMusicKeyguard(row: View): Boolean {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return false
        if (LockIslandHook.statusBarState != 1) return false
        if (!isInMusicKeyguardMode()) return false
        if (anyShadeOverlayOpen()) return false
        val name = row.javaClass.name
        return !name.contains("MediaContainer")
    }

    fun resetStackAlgoDragProgress() {
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState")
            if (stateObj != null) {
                XposedHelpers.setFloatField(stateObj, "mKeyguardNtfTranslationProgress", 0f)
            }
            // v1.3.75 同步清掉拖拽造成的列表滚动偏移，避免多次展开/收起后通知内容累计位移
            try {
                val amb = XposedHelpers.getObjectField(algo, "mAmbientState")
                if (amb != null) XposedHelpers.setIntField(amb, "mScrollY", 0)
            } catch (_: Throwable) {}
            val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
            if (hwStack != null) {
                try { XposedHelpers.callMethod(hwStack, "scrollTo", 0, 0) } catch (_: Throwable) {}
                XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
            }
        } catch (_: Throwable) {}
    }

    /** 展开锁屏通知前，确保 HwStackScrollAlgorithmImpl 不停留在 NUMBER(2) 数量态 */
    fun unfoldKeyguardStackIfNeeded(preferList: Boolean = false) {
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val curState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
            // v1.3.17 preferList=true 时强制切回列表样式(1)：原厂堆叠样式(3)的多张卡片会上下重叠错位
            // v1.3.76 即使当前字段已是 1，也重放一次 updateKeyguardNtfState(1) 让系统按列表态重排队列表行，
            // 清掉此前手势可能残留在通知行上的折叠 transform，避免多次展开/收起后卡片逐次下移
            val need = if (preferList) true else curState == 2
            if (need) {
                val style = try {
                    val ctrl = XposedHelpers.getObjectField(algo, "mKeyguardNtfController")
                    if (ctrl != null) XposedHelpers.callMethod(ctrl, "getKeyguardNtfStyle") as? Int ?: 1
                    else 1
                } catch (_: Throwable) { 1 }
                val target = if (!preferList && style == 3) 3 else 1
                internalNtfStateUpdate = true
                try {
                    XposedHelpers.callMethod(algo, "updateKeyguardNtfState", target, "lockisland expand")
                    XposedHelpers.setFloatField(stateObj, "mKeyguardNtfTranslationProgress", 0f)
                    val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
                    if (hwStack != null) {
                        XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
                    }
                    LockIslandHook.diag("fold: refreshed keyguard list $curState -> $target (sysStyle=$style preferList=$preferList)")
                } finally {
                    internalNtfStateUpdate = false
                }
            }
        } catch (t: Throwable) {
            LockIslandHook.diag("unfoldKeyguardStackIfNeeded failed: ${t.message}")
        }
    }

    fun onKeyguardStackDragReleaseTouch(p: XC_MethodHook.MethodHookParam) {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1 || isInMusicKeyguardMode()) return
        val algo = p.thisObject
        val deltaY = p.args[0] as? Float ?: return
        val velocityY = p.args[1] as? Int ?: return
        if (deltaY <= 0f) return

        val expandedCtrls = synchronized(controllers) {
            controllers.values.filter { it.isExpandedOnNormalLockscreen() }
        }
        if (expandedCtrls.isEmpty()) return

        try {
            val distThresh = XposedHelpers.getFloatField(algo, "mKeyguardNtfChangeStateSlideDistanceThreshold")
            val velThresh = XposedHelpers.getFloatField(algo, "mKeyguardNtfChangeStateVelocityThreshold")
            val metThreshold = Math.abs(deltaY) > distThresh || Math.abs(velocityY.toFloat()) > velThresh
            if (!metThreshold) return

            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val ntfState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")

            val willFoldToNumber = when (ntfState) {
                3 -> true // 堆叠态下滑 -> 原厂折叠为数量(2)
                1 -> {
                    val amb = XposedHelpers.getObjectField(algo, "mAmbientState")
                    val scrollY = if (amb != null) XposedHelpers.getIntField(amb, "mScrollY") else 0
                    val childCount = XposedHelpers.getIntField(algo, "mKeyguardListStyleChildCount")
                    scrollY <= 0 && childCount <= 1
                }
                else -> false
            }
            if (!willFoldToNumber) return

            XposedHelpers.setBooleanField(algo, "mNotifyTouchUp", true)
            LockIslandHook.diag("fold: intercepted swipe-down (state=$ntfState dy=$deltaY vy=$velocityY) -> collapse to island")
            expandedCtrls.forEach { it.onNativeSwipeDownFoldToIsland() }
            p.result = true
        } catch (t: Throwable) {
            LockIslandHook.diag("onKeyguardStackDragReleaseTouch hook err: ${t.message}")
        }
    }

    private fun anyExpandingFromMusicKeyguard(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isExpandingFromMusicKeyguardPublic() }
    }

    /** 音乐锁屏下强制切入 NUMBER(2) 折叠态，配合 isResidentRowForNumber 让所有非音乐通知（含睡眠/微信/外卖）统一收进锁屏岛 */
    fun collapseStackForMusicKeyguard() {
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1 || !isInMusicKeyguardMode()) return
        if (anyShadeOverlayOpen() || anyExpandingFromMusicKeyguard()) return
        val algo = stackAlgoRef?.get() ?: return
        try {
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
            val curState = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
            if (curState != 2) {
                internalNtfStateUpdate = true
                try {
                    XposedHelpers.callMethod(algo, "updateKeyguardNtfState", 2, "lockisland music keyguard")
                    val hwStack = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout")
                    if (hwStack != null) {
                        XposedHelpers.callMethod(hwStack, "requestHostViewUpdate")
                    }
                    LockIslandHook.diag("mk: collapsed keyguard stack $curState -> 2 (dedup non-media notifs)")
                } finally {
                    internalNtfStateUpdate = false
                }
            }
        } catch (t: Throwable) {
            LockIslandHook.diag("collapseStackForMusicKeyguard failed: ${t.message}")
        }
    }

    fun onUpdateKeyguardNtfState(p: XC_MethodHook.MethodHookParam) {
        if (internalNtfStateUpdate) return
        if (!globalCfg.enabled || !globalCfg.hideOriginal) return
        if (LockIslandHook.statusBarState != 1) return
        val newState = p.args[0] as? Int ?: return
        val reason = p.args.getOrNull(1) as? String ?: ""
        if (controllers.values.any { it.isExpandedOnNormalLockscreen() }) {
            LockIslandHook.diag("ntfstate: call newState=$newState reason='$reason'")
        }

        // 音乐锁屏期间：阻止系统将通知栈从 NUMBER(2) 展开为 STACK(3)/LIST(1)（避免与底部锁屏岛重复展示）
        if (isInMusicKeyguardMode()) {
            if (newState != 2 && !anyExpandingFromMusicKeyguard() && !anyShadeOverlayOpen()) {
                p.result = null
            }
            return
        }

        val expandedCtrls = synchronized(controllers) {
            controllers.values.filter { it.isExpandedOnNormalLockscreen() }
        }
        if (expandedCtrls.isEmpty()) return

        if (newState == 3) {
            // v1.3.74 展开期间保持 LIST(1) 完整列表样式；系统在点击/触摸布局阶段会把状态改回 STACK(3)，
            // 造成只显示堆叠卡片、展开不全以及收起前突然重排。下滑收起改由窗口层手势兜底触发。
            LockIslandHook.diag("fold: keep LIST(1) while expanded (blocked ntfState 3 '$reason')")
            p.result = null
            return
        }
        if (newState != 2) return

        if (reason == "slide down list or stack") {
            // v1.3.75 不在拖拽中途提前触发收起动画，交给窗口层在 ACTION_UP 统一触发，避免动画与手指/系统折叠状态打架
            LockIslandHook.diag("fold: defer updateKeyguardNtfState(2, '$reason') collapse to gesture release")
            p.result = null
        } else if (reason == "click Blank to be closed") {
            // 用户要求移除点击空白处收起（避免误触），拦截原厂空白点击折叠为数量
            LockIslandHook.diag("fold: blocked native blank-tap collapse ('$reason')")
            p.result = null
        }
    }

    private fun isAreaCounterDreaming(counter: Any?): Boolean {
        if (counter == null) return false
        return try {
            XposedHelpers.getBooleanField(counter, "mIsDreaming")
        } catch (_: Throwable) { false }
    }

    private fun readLiveEmptyTop(counter: Any?): Int {
        if (counter == null) return -1
        return try {
            val areas = XposedHelpers.callMethod(counter, "getNotificationArea") as? IntArray
            areas?.getOrNull(1) ?: -1
        } catch (_: Throwable) { -1 }
    }

    private fun resolveNoFingerBottomPx(counter: Any, styleType: Int = 0): Int {
        val res = try {
            XposedHelpers.getObjectField(counter, "mResources") as? Resources
        } catch (_: Throwable) { null } ?: return -1
        val resName = if (styleType == 103) "upper_style_no_finger_big_bottom" else "upper_style_no_finger_bottom"
        val id = res.getIdentifier(resName, "dimen", "com.android.systemui")
        return if (id != 0) res.getDimensionPixelSize(id) else (108f * res.displayMetrics.density).toInt()
    }

    fun onCountUpperTypeBottom(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        try {
            val styleType = p.args.getOrNull(1) as? Int ?: 0
            val bottom = resolveNoFingerBottomPx(p.thisObject, styleType)
            if (bottom > 0) p.result = bottom
        } catch (_: Throwable) {}
    }

    fun onSetArea(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        if (isAreaCounterDreaming(p.thisObject)) return
        try {
            val top = p.args[0] as? Int ?: return
            val bottom = p.args[1] as? Int ?: return
            val res = XposedHelpers.getObjectField(p.thisObject, "mResources") as? Resources ?: return
            val screenH = res.displayMetrics.heightPixels
            val styleType = try { XposedHelpers.getIntField(p.thisObject, "mStyleType") } catch (_: Throwable) { 0 }
            val noFingerBottom = resolveNoFingerBottomPx(p.thisObject, styleType)
            if (screenH <= 0 || noFingerBottom <= 0) return
            val targetBottom = screenH - noFingerBottom
            if (bottom in (top + 1) until targetBottom) {
                p.args[1] = targetBottom
                val sig = "setArea:$top,$bottom->$targetBottom"
                if (sig != lastLoggedFpArea) {
                    lastLoggedFpArea = sig
                    LockIslandHook.diag("fpAvoid: $sig (screenH=$screenH noFpMargin=$noFingerBottom)")
                }
            }
        } catch (_: Throwable) {}
    }

    /** 解除锁屏实际渲染时 ClockViewParent.getPositionY() 的指纹高度夹紧，保留用户在编辑器里拖放的原始 Y 位置 */
    fun onClockGetPositionY(p: XC_MethodHook.MethodHookParam) {
        val cfg = globalCfg
        if (!cfg.enabled || !cfg.disableFingerprintAvoidance) return
        try {
            val self = p.thisObject
            val curDefault = XposedHelpers.getBooleanField(self, "mCurDefaultClock")
            val padTop = XposedHelpers.getIntField(self, "mPaddingTop")
            if (curDefault && padTop != 0) return // 默认时钟无指纹夹紧，交原逻辑

            var posY = XposedHelpers.getIntField(self, "mPositionY")
            if (posY == 0) {
                val factory = XposedHelpers.getObjectField(self, "mFactory")
                if (factory != null) {
                    posY = XposedHelpers.callMethod(factory, "getPositionY") as? Int ?: 0
                    XposedHelpers.setIntField(self, "mPositionY", posY)
                }
            }
            p.result = posY
        } catch (_: Throwable) {}
    }

    fun triggerAreaRefreshForFingerprintToggle() {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        try {
            XposedHelpers.callMethod(counter, "refreshArea", false, false)
            val areas = XposedHelpers.callMethod(counter, "getNotificationArea") as? IntArray
            LockIslandHook.diag(
                "fpAvoid: refreshArea done -> disableFpAvoid=${globalCfg.disableFingerprintAvoidance} areas=${areas?.contentToString()}"
            )
        } catch (t: Throwable) {
            LockIslandHook.diag("fpAvoid refresh failed: ${t.message}")
        }
    }

    private fun anyControllerSuppressingClock(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.isSuppressingClockAvoidance() }
    }

    fun shouldSuppressClockScaleNow(): Boolean {
        val counter = areaCounterRef?.get()
        if (isAreaCounterDreaming(counter)) return false
        return anyControllerSuppressingClock()
    }

    fun onUpdateTopPosition(p: XC_MethodHook.MethodHookParam) {
        areaCounterRef = WeakReference(p.thisObject)
        if (internalTopPush) return
        val incomingTop = p.args[0] as? Int ?: return
        val emptyTop = readLiveEmptyTop(p.thisObject)
        lastRealTop = incomingTop
        if (emptyTop > 0 && anyControllerSuppressingClock() && incomingTop < emptyTop) {
            p.args[0] = emptyTop
        }
    }

    fun onGetNtfTopPosition(p: XC_MethodHook.MethodHookParam) {
        val returned = p.result as? Int ?: return
        if (!anyControllerSuppressingClock()) return
        val counter = try {
            XposedHelpers.getObjectField(p.thisObject, "mNotificationAreaCounter")
        } catch (_: Throwable) { null } ?: areaCounterRef?.get() ?: return
        areaCounterRef = WeakReference(counter)
        val emptyTop = readLiveEmptyTop(counter)
        if (emptyTop > 0 && returned < emptyTop) {
            p.result = emptyTop
        }
    }

    fun onKgInfoTopPositionChanged(p: XC_MethodHook.MethodHookParam) {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        if (!anyControllerSuppressingClock()) return
        val incomingTop = p.args[0] as? Int ?: return
        val emptyTop = readLiveEmptyTop(counter)
        if (emptyTop > 0 && incomingTop < emptyTop) {
            p.args[0] = emptyTop
        }
    }

    fun pushClockTop(suppressAvoidance: Boolean, animate: Boolean = true) {
        val counter = areaCounterRef?.get() ?: return
        if (isAreaCounterDreaming(counter)) return
        val emptyTop = readLiveEmptyTop(counter)
        val target = if (suppressAvoidance) {
            if (emptyTop > 0) emptyTop else return
        } else {
            if (lastRealTop > 0) lastRealTop else return
        }
        try {
            internalTopPush = true
            XposedHelpers.callMethod(counter, "updateTopPosition", target, animate, 0L)
        } catch (t: Throwable) {
            LockIslandHook.diag("pushClockTop failed: ${t.message}")
        } finally {
            internalTopPush = false
        }
    }

    fun shouldBlockMusicKeyguardEnter(): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        return list.any { it.shouldBlockMusicKeyguardEnter() }
    }

    fun onMusicKeyguardModeChanging(modeName: String) {
        val entering = modeName != "NORMAL"
        musicKeyguardActive = entering
        LockIslandHook.diag("mk: changeMode -> $modeName (entering=$entering)")
        val list = synchronized(controllers) { controllers.values.toList() }
        if (entering) {
            list.forEach { it.onEnteringMusicKeyguard() }
        } else {
            list.forEach { it.onExitingMusicKeyguardImmediate() }
        }
    }

    fun onMusicKeyguardModeChanged(modeName: String) {
        val entering = modeName != "NORMAL"
        musicKeyguardActive = entering
        if (!entering) {
            val list = synchronized(controllers) { controllers.values.toList() }
            list.forEach { it.onExitedMusicKeyguard() }
        }
    }

    fun onMediaPanelBound(panel: Any, mediaData: Any?) {
        mediaPanelRef = WeakReference(panel)
        if (mediaData != null) mediaDataRef = WeakReference(mediaData)
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.invalidateSignature() }
    }

    /** 收集荣耀原生媒体锁屏页面内的视图种子（媒体面板 / 专辑封面等），用于展开大卡时收回原生媒体页 */
    fun collectNativeMediaViewSeeds(): List<View> {
        val panel = mediaPanelRef?.get() ?: return emptyList()
        val out = ArrayList<View>()
        if (panel is View) out.add(panel)
        try {
            val holder = XposedHelpers.callMethod(panel, "getMediaViewHolder")
            if (holder != null) {
                var c: Class<*>? = holder.javaClass
                var depth = 0
                while (c != null && c != Any::class.java && depth < 4) {
                    for (f in c.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        if (!View::class.java.isAssignableFrom(f.type)) continue
                        try {
                            f.isAccessible = true
                            val v = f.get(holder) as? View
                            if (v != null && v.width > 0 && v.height > 0) out.add(v)
                        } catch (_: Throwable) {}
                    }
                    c = c.superclass; depth++
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    fun getNativeAlbumDrawable(): Drawable? {
        val panel = mediaPanelRef?.get() ?: return null
        return try {
            val holder = XposedHelpers.callMethod(panel, "getMediaViewHolder") ?: return null
            val album = XposedHelpers.getObjectField(holder, "albumView") as? ImageView ?: return null
            album.drawable?.constantState?.newDrawable()?.mutate() ?: album.drawable
        } catch (_: Throwable) { null }
    }

    fun getNativePlayPauseDrawable(): Drawable? {
        val panel = mediaPanelRef?.get() ?: return null
        return try {
            val holder = XposedHelpers.callMethod(panel, "getMediaViewHolder") ?: return null
            val candidates = listOf("action0", "action1", "action2", "action3", "action4").mapNotNull { name ->
                try { XposedHelpers.getObjectField(holder, name) as? ImageButton } catch (_: Throwable) { null }
            }
            val matched = candidates.firstOrNull { btn ->
                btn.visibility == View.VISIBLE && btn.drawable != null &&
                    btn.contentDescription?.toString()?.let { d ->
                        d.contains("播放") || d.contains("暂停") ||
                            d.contains("play", true) || d.contains("pause", true)
                    } == true
            }
            matched?.drawable?.constantState?.newDrawable()?.mutate()
        } catch (_: Throwable) { null }
    }

    fun isInMusicKeyguardMode(): Boolean {
        if (musicKeyguardHooked) return musicKeyguardActive
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val cls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
            val inst = XposedHelpers.callStaticMethod(cls, "getInstance") ?: return false
            XposedHelpers.callMethod(inst, "isInMusicKeyguardMode") as? Boolean ?: false
        } catch (_: Throwable) { false }
    }

    fun exitNativeMusicKeyguard(): Boolean {
        val cl = LockIslandHook.systemUiClassLoader ?: return false
        return try {
            val mkCls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
            val mkInst = XposedHelpers.callStaticMethod(mkCls, "getInstance") ?: return false
            XposedHelpers.callMethod(mkInst, "forceExitMusicKeyguard")
            LockIslandHook.diag("mk: forceExitMusicKeyguard invoked from island tap")
            true
        } catch (t: Throwable) {
            LockIslandHook.diag("forceExitMusicKeyguard failed: ${t.message}")
            false
        }
    }

    fun enterNativeMusicKeyguard(): Boolean {
        val panel = mediaPanelRef?.get()
        val data = mediaDataRef?.get()
        if (panel != null) {
            try {
                val finalData = data ?: try {
                    val cl = LockIslandHook.systemUiClassLoader
                    val mkCls = XposedHelpers.findClass(LockIslandHook.MUSIC_KEYGUARD_CLASS, cl)
                    val mkInst = XposedHelpers.callStaticMethod(mkCls, "getInstance")
                    XposedHelpers.callMethod(mkInst, "getMediaData")
                } catch (_: Throwable) { null }
                XposedHelpers.callMethod(panel, "enterMusicKeyGuard", finalData, true)
                LockIslandHook.diag("tap: albumCover -> enterMusicKeyGuard invoked")
                return true
            } catch (t: Throwable) {
                LockIslandHook.diag("enterMusicKeyGuard failed: ${t.message}")
            }
        }
        return false
    }

    /** 查找并调用原生锁屏管理器的 showBouncer，拉起密码/PIN 输入页 */
    fun showKeyguardBouncer(panel: View?): Boolean {
        var mgr: Any? = LockIslandHook.keyguardViewManagerRef?.get()
        if (mgr == null && panel != null) {
            // 兜底：从通知栏根布局对象图浅层 BFS 查找 StatusBarKeyguardViewManager
            try {
                val seen = java.util.IdentityHashMap<Any, Boolean>()
                val q = java.util.ArrayDeque<Pair<Any, Int>>()
                q.add(panel to 0)
                while (q.isNotEmpty()) {
                    val pair = q.removeFirst()
                    val obj = pair.first; val depth = pair.second
                    if (seen.put(obj, true) != null) continue
                    if (obj.javaClass.name.endsWith("StatusBarKeyguardViewManager")) { mgr = obj; LockIslandHook.keyguardViewManagerRef = WeakReference(obj); break }
                    if (depth >= 4) continue
                    var c: Class<*>? = obj.javaClass
                    while (c != null && (c.name.startsWith("com.android.systemui") || c.name.startsWith("com.hihonor"))) {
                        for (f in c.declaredFields) {
                            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                            val tn = f.type.name
                            if (!tn.startsWith("com.android.systemui") && !tn.startsWith("com.hihonor")) continue
                            try {
                                f.isAccessible = true
                                val v = f.get(obj) ?: continue
                                if (v.javaClass.name.endsWith("StatusBarKeyguardViewManager")) { mgr = v; LockIslandHook.keyguardViewManagerRef = WeakReference(v); break }
                                if (depth < 3) q.add(v to (depth + 1))
                            } catch (_: Throwable) {}
                        }
                        if (mgr != null) break
                        c = c.superclass
                    }
                    if (mgr != null) break
                }
            } catch (_: Throwable) {}
        }
        if (mgr == null) {
            LockIslandHook.diag("live: bouncer manager unavailable")
            return false
        }
        return try {
            try {
                XposedHelpers.callMethod(mgr, "showBouncer", true)
            } catch (_: Throwable) {
                XposedHelpers.callMethod(mgr, "showBouncer", false)
            }
            LockIslandHook.diag("live: native bouncer requested via ${mgr!!.javaClass.simpleName}")
            true
        } catch (t: Throwable) {
            try {
                val b = XposedHelpers.callMethod(mgr, "getBouncer")
                try { XposedHelpers.callMethod(b, "show", true) } catch (_: Throwable) { XposedHelpers.callMethod(b, "show", false) }
                LockIslandHook.diag("live: native bouncer requested via KeyguardBouncer")
                true
            } catch (t2: Throwable) {
                LockIslandHook.diag("live: show bouncer failed: ${t.message} / ${t2.message}")
                false
            }
        }
    }

    fun onStateEntering(state: Int) {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.onStateEntering(state) }
    }

    fun onStateChanged() {
        val list = synchronized(controllers) { controllers.values.toList() }
        list.forEach { it.applyGate() }
    }

    fun dispatchTouchIfHit(host: View, ev: MotionEvent): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        for (c in list) {
            if (c.dispatchTouchIfHit(host, ev)) return true
        }
        return false
    }

    /** v1.3.73 原生通知堆叠态(3)下滑兜底：部分触摸起手点落在通知卡上时系统不会回调 HwStackScrollAlgorithmImpl.onKeyguardStackDragReleaseTouch */
    fun observeExpandedStackTouch(ev: MotionEvent): Boolean {
        val list = synchronized(controllers) { controllers.values.toList() }
        for (c in list) {
            if (c.observeExpandedStackTouch(ev)) return true
        }
        return false
    }

    @Volatile private var logExportReceiver: BroadcastReceiver? = null
    @Volatile private var restartSystemUiReceiver: BroadcastReceiver? = null

    /** v1.3.91 模块设置页「重启系统界面」：SystemUI 进程内收到请求后自行退出，由 system_server 拉起新进程，
     *  从而重新加载 LSPosed 模块与最新作用域代码，无需软重启整个 framework。 */
    private fun installRestartSystemUiReceiver(context: Context) {
        if (restartSystemUiReceiver != null) return
        synchronized(this) {
            if (restartSystemUiReceiver != null) return
            try {
                val appCtx = context.applicationContext ?: context
                val recv = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        if (intent?.action != Config.ACTION_RESTART_SYSTEMUI) return
                        LockIslandHook.diag("restart: SystemUI restart requested by module app, pid=${android.os.Process.myPid()}")
                        Handler(Looper.getMainLooper()).postDelayed({
                            try {
                                android.os.Process.killProcess(android.os.Process.myPid())
                            } catch (t: Throwable) {
                                try { Runtime.getRuntime().exit(0) } catch (_: Throwable) {}
                            }
                        }, 260L)
                    }
                }
                val filter = IntentFilter(Config.ACTION_RESTART_SYSTEMUI)
                try {
                    appCtx.registerReceiver(recv, filter, Context.RECEIVER_EXPORTED)
                } catch (_: Throwable) {
                    appCtx.registerReceiver(recv, filter)
                }
                restartSystemUiReceiver = recv
                LockIslandHook.diag("restart: receiver installed")
            } catch (t: Throwable) {
                LockIslandHook.diag("restart: receiver install failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun appendLogFileLimited(sb: StringBuilder, file: File, maxBytes: Int, lockFile: Boolean) {
        try {
            if (!file.exists()) {
                sb.append("(文件不存在)\n")
                return
            }
            val readBlock = {
                val length = file.length()
                if (length <= maxBytes) {
                    sb.append(file.readText())
                } else {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(length - maxBytes)
                        val buf = ByteArray(maxBytes)
                        val n = raf.read(buf)
                        if (n > 0) {
                            sb.append("(日志较大，仅包含末尾 ").append(maxBytes / 1024)
                                .append(" KB，完整大小 ").append(length / 1024).append(" KB)\n")
                            sb.append(String(buf, 0, n, Charsets.UTF_8))
                        }
                    }
                }
            }
            if (lockFile) synchronized(file) { readBlock() } else readBlock()
            if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
        } catch (t: Throwable) {
            sb.append("(读取失败: ").append(t.javaClass.simpleName).append(": ").append(t.message).append(")\n")
        }
    }

    private fun buildLogSnapshot(): String {
        val now = System.currentTimeMillis()
        return buildString {
            append("荣耀锁屏实况窗 · 诊断日志\n")
            append("导出时间: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(now))).append('\n')
            append("模块版本: v").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("设备: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                .append(" · Android ").append(android.os.Build.VERSION.RELEASE)
                .append(" (SDK ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
            append("作用域: com.android.systemui\n")
            append("\n===== 运行日志 (Download/lockisland_probe.log) =====\n")
            appendLogFileLimited(this, LockIslandHook.LOG_FILE, 2 * 1024 * 1024, lockFile = true)
            append("\n===== 配置 (Download/HonorLockLive/stamp.txt) =====\n")
            appendLogFileLimited(this, Config.STAMP_FILE, 32 * 1024, lockFile = false)
            append("\n===== 实况数据 (Download/HonorLockLive/feed.json) =====\n")
            appendLogFileLimited(this, LiveFeed.FEED_FILE, 128 * 1024, lockFile = false)
        }
    }

    private fun installLogExportReceiver(context: Context) {
        if (logExportReceiver != null) return
        synchronized(this) {
            if (logExportReceiver != null) return
            try {
                val appCtx = context.applicationContext ?: context
                val recv = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        if (intent?.action != Config.ACTION_EXPORT_LOG_REQUEST) return
                        val pending = goAsync()
                        Thread {
                            try {
                                val text = buildLogSnapshot()
                                val extras = Bundle().apply {
                                    putString("text", text)
                                    putLong("at", System.currentTimeMillis())
                                }
                                val result = appCtx.contentResolver.call(
                                    Uri.parse("content://${Config.LOG_BRIDGE_AUTHORITY}"),
                                    "deliverLog", null, extras
                                )
                                LockIslandHook.diag(
                                    "log-export: delivered chars=${text.length} ok=${result?.getBoolean("ok") == true}"
                                )
                            } catch (t: Throwable) {
                                LockIslandHook.diag("log-export: failed ${t.javaClass.simpleName}: ${t.message}")
                            } finally {
                                try { pending.finish() } catch (_: Throwable) {}
                            }
                        }.apply {
                            name = "HonorLiveLogBridge"
                            isDaemon = true
                        }.start()
                    }
                }
                appCtx.registerReceiver(
                    recv,
                    IntentFilter(Config.ACTION_EXPORT_LOG_REQUEST),
                    Context.RECEIVER_EXPORTED,
                )
                logExportReceiver = recv
                LockIslandHook.diag("log-export: receiver installed")
            } catch (t: Throwable) {
                LockIslandHook.diag("log-export: receiver install failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    fun attach(stack: ViewGroup) {
        try {
            installLogExportReceiver(stack.context)
        } catch (t: Throwable) {
            LockIslandHook.diag("log-export: attach hook failed: ${t.message}")
        }
        try {
            installRestartSystemUiReceiver(stack.context)
        } catch (t: Throwable) {
            LockIslandHook.diag("restart: attach hook failed: ${t.message}")
        }
        synchronized(controllers) {
            if (controllers.containsKey(stack)) return
            try {
                val c = Controller(stack)
                controllers[stack] = c
                c.start()
                LockIslandHook.diag("island attached to stack parent chain")
            } catch (t: Throwable) {
                LockIslandHook.diag("attach failed: ${t.javaClass.name}: ${t.message}")
            }
        }
    }

    private class Controller(private val stack: ViewGroup) {
        private val ctx: Context = stack.context
        private val handler = Handler(Looper.getMainLooper())
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        private val easeInOut = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        private val jellyBounce = OvershootInterpolator(1.35f)
        /** v1.2.7 参考 ColorOS 锁屏岛：轻弹簧的顺滑展开/回弹曲线，无生硬弹跳 */
        private val islandSpringOut = PathInterpolator(0.16f, 1f, 0.3f, 1f)
        private val islandSpringSettle = PathInterpolator(0.18f, 1f, 0.32f, 1f)

        private class CardSlotViews(
            val root: LinearLayout,
            val artWrap: FrameLayout,
            val art: ImageView,
            val artRing: View,
            val liveDot: View,
            val title: TextView,
            val sub: TextView,
            val badge: TextView,
            val playBtn: ImageView,
            val playPauseVector: PlayPauseDrawable,
            val texts: LinearLayout,
            val titleRow: LinearLayout,
            /** v1.3.64 时钟/录音标准胶囊右侧迷你波形（仅录音显示） */
            val miniWave: RecorderWaveView,
            var lastArtIsMusic: Boolean? = null,
            var artAnim: ObjectAnimator? = null,
            var artTrackKey: String? = null,
            /** v1.3.25 当前绑定的卡片 id，供 50ms 时钟 ticker 原地刷新秒表/倒计时 */
            var boundCardId: String? = null,
            /** v1.3.28 时钟卡（秒表/倒计时）使用加粗大号主数据 + 标准宽度胶囊 */
            var isClockStyle: Boolean = false,
            /** v1.3.64 当前紧凑样式是否为荣耀录音机卡片 */
            var isRecorderStyle: Boolean = false,
            /** v1.3.88 当前紧凑样式是否为手电筒独立卡片 */
            var isFlashlightStyle: Boolean = false,
            var clockCompactW: Int = 0,
        )

        private var root: FrameLayout? = null
        private var immersiveNavi: ImmersiveNaviHost? = null
        private var capsuleHost: FrameLayout? = null
        private var backCapsule: LiquidGlassCapsuleView? = null
        private var backSlot: CardSlotViews? = null
        private var capsule: LiquidGlassCapsuleView? = null
        private var frontSlot: CardSlotViews? = null
        private var capsuleContent: LinearLayout? = null
        private var artWrap: FrameLayout? = null
        private var pageDots: PageDotsView? = null
        private var deckClip: FrameLayout? = null
        private var bracketLeft: CapsuleBracketView? = null
        private var bracketRight: CapsuleBracketView? = null
        private var bracketCornerLeft: CapsuleCornerBracketView? = null
        private var bracketCornerRight: CapsuleCornerBracketView? = null
        private var bracketCornerStyle = false
        private var lastBracketStyleCfg = -1
        private var mountedInBottomTools = false
        private var backPreviewIndex = -1
        private var backPreviewSig = ""

        private var expanded = false
        private var weHidStack = false
        private var stackSwipeTracking = false
        private var stackSwipeConsuming = false
        private var stackSwipePullActive = false
        private var stackSwipeDownY = 0f
        private var stackSwipeDownX = 0f
        private var stackSwipeDownAt = 0L
        @Volatile private var shouldHideStack = false
        @Volatile private var animatingCollapse = false
        @Volatile private var animatingCapsule = false
        @Volatile private var capsuleAnimDeadline = 0L
        // v1.3.71 通知栈展开/收起改由单个 ValueAnimator 驱动，便于取消与超时兜底，避免 ViewPropertyAnimator 被 cancel 后卡在半程
        private var stackAnim: ValueAnimator? = null
        private var stackAnimKind = 0 // 1=expand, 2=collapse
        private var stackAnimDeadline = 0L
        @Volatile private var animatingDeckSwitch = false
        @Volatile private var expandAfterMusicKeyguardExit = false
        @Volatile private var cachedCfg = Config.Cfg()
        private var lastDisableFpAvoid: Boolean? = null
        private var lastClockSuppressed = false
        private var overlaySiblings: List<View>? = null
        private var leftShortcut: View? = null
        private var rightShortcut: View? = null
        private var shortcutPanelRef: ViewGroup? = null
        private var shortcutSynced = false
        private var lastShortcutSyncedSide = -1
        private var lastShortcutSyncedBottom = -1
        private var lastShortcutSyncedBtnH = -1
        private var lastShortcutSyncedHostW = -1
        private var lastShortcutSyncCheckAt = 0L
        private var pendingShortcutSide = -1
        private var pendingShortcutBottom = -1
        private var pendingShortcutBtnH = -1
        private var pendingShortcutHostW = -1
        private var pendingShortcutSince = 0L
        private var probed = false
        private var lastSignature = ""
        private var lastDiagState = ""
        private val flashlightListener: (FlashlightInfo) -> Unit = { info ->
            handler.post {
                try {
                    try { syncNativeFlashlightHidden() } catch (_: Throwable) {}
                    val hasCard = cards.any { it.flashlight != null }
                    if (info.on != hasCard) {
                        lastSignature = ""
                        tickSafe()
                    }
                    if (liveWindowOpen) {
                        livePanel?.refreshFlashlight()
                    }
                    clockTick()
                } catch (_: Throwable) {}
            }
        }

        // 多通知优先级队列与左右滑动切换状态
        private var cards: List<IslandCard> = emptyList()
        private var activeCardIndex = 0
        private var pinnedCardId: String? = null
        private var activeMediaCtrl: MediaController? = null
        private var showingMusic = false

        // 锁屏沉浸实况窗状态（华为 Live View 锁屏体验的 MagicOS 实现）
        private var liveRoot: FrameLayout? = null
        private var liveHolder: FrameLayout? = null
        private var livePanel: LiveWindowPanel? = null
        // v1.6.9 导航地图预热：未展开卡片时把导航卡停靠在屏幕外，保持地图 Surface/百度桥接常驻，展开/亮屏直接复用已画好的地图
        private var livePreloadParked = false
        private var liveNaviHostId: String? = null
        private var livePreloadPkg: String? = null
        // v1.6.12 系统密码/指纹 bouncer 显示期间，模块不接管任何触摸并收起卡片，避免遮住/吃掉密码键盘按键
        @Volatile private var liveBouncerGuard = false
        // v1.6.11 锁屏点「打开导航」：不再用独立透明 Activity（会盖住密码键盘导致无法输入），
        // 改为 SystemUI 内直接拉起系统密码 bouncer，解锁完成后由模块状态回调启动地图 App
        private var pendingNavLaunchPkg: String? = null
        private var pendingNavLaunchIntent: Intent? = null
        private var pendingNavLaunchAt = 0L
        private var pendingNavBouncerSeen = false
        // v1.3.89 手电筒开启期间隐藏系统原生「手电筒已开启」胶囊，避免和模块胶囊重复
        private val nativeFlashlightHidden = ArrayList<Pair<View, Int>>()
        private val nativeFlashlightLogged = HashSet<Int>()
        private var lastNativeFlashlightScanAt = 0L
        private var liveWindowOpen = false
        /** 最近一次展开实况大卡的时刻（elapsedRealtime），用于吞掉展开同一次手势残留的卡片点击 */
        private var liveOpenedAt = 0L
        @Volatile private var animatingLive = false
        private var liveCards: List<IslandCard> = emptyList()
        private var liveIndex = 0
        private var liveOwnsTouch = false
        private var liveBlockingOutside = false
        private var liveSwiping = false
        private var livePulling = false
        private var livePullingDown = false
        private var liveForwardToSystem = false
        /** v1.3.10 卡片区域 DOWN 先原样交给系统（被动观察），确认上滑时系统已从 DOWN 起原生接管；下滑/横滑再收回自绘 */
        private var livePassiveTouch = false
        /** v1.3.88 手电筒展开卡横向亮度滑杆拖动状态 */
        private var liveSliderTouch = false
        private var liveSliderDragging = false
        /** v1.3.10 上滑松手后继续逐帧跟随系统回弹/解锁动画，直到还原 */
        private var liveSystemFollow = false
        private var liveSystemFollowRunnable: Runnable? = null
        private var liveSysAnchorRest = Float.NaN
        private var liveDownEvent: MotionEvent? = null
        private var liveCapsuleCx = 0f
        private var liveCapsuleCy = 0f
        private var liveCapsuleW = 0f
        private var liveCapsuleH = 0f
        private var liveCapsuleRectValid = false
        private var liveSwipeDetent = false
        /** v1.3.11 胶囊↔卡片一体化形变：0=底部胶囊矩形，1=完整大卡矩形；过渡期间不单独显示底部胶囊 */
        private var liveMorphActive = false
        // v1.3.13 展开大卡点媒体胶囊 → 原生音乐锁屏：进入过渡与收起形变并行，回调跳过会被误清理现场的 onEnteringMusicKeyguard
        @Volatile private var liveEnteringMusicOnClose = false
        // v1.3.15 媒体锁屏上展开大卡时，把系统原生媒体页收回（隐藏），收起卡片时再放回，避免两层页面重叠
        private class HiddenNativeMusicView(val view: View, val alpha: Float, val sx: Float, val sy: Float, val ty: Float)
        private val nativeMusicHiddenViews = ArrayList<HiddenNativeMusicView>()
        private var lastNativeMusicProbeAt = 0L
        private var liveMorphM = 1f
        private var liveMorphAnimator: ValueAnimator? = null
        /** v1.2.0 下滑手势隐藏底部胶囊：隐藏后直到解锁/进入音乐锁屏前不再显示 */
        private var liveCapsuleHidden = false
        /** v1.2.7 全屏页展开时底部胶囊只显示“其它服务”，没有其它服务则整体隐藏 */
        private var liveCapsuleFiltered = false
        // v1.3.30 展开大卡时与原生锁屏小部件（天气/闹钟/耳机胶囊）联动：随卡片高度自适应上移，卡片与时钟一起让位，避免重叠
        private val dockedKeyguardWidgets = ArrayList<View>()
        private val widgetBaseTrans = java.util.IdentityHashMap<View, Float>()
        private val widgetAncestorClips = ArrayList<Triple<ViewGroup, Boolean, Boolean>>()
        private var widgetDockBaseTop = Float.NaN
        private var widgetDockBaseBottom = Float.NaN
        private var widgetDockTopPanel = Float.NaN
        private var widgetsHiddenForLive = false
        private var lastWidgetScanAt = 0L
        private var widgetDockLogged = false
        private var widgetScanWarned = false
        /** v1.2.7 全屏页常驻展开：熄屏/亮屏不退出，亮屏后仍保持展开（解锁到桌面才退出） */
        private var liveStickyOpen = false
        private var liveStickyCard: IslandCard? = null
        private var liveLastScreenOnAt = 0L
        private var screenInteractive = true
        private var screenPowerReceiver: BroadcastReceiver? = null
        private var recorderAmpReceiver: BroadcastReceiver? = null
        private var lastLiveCapsuleSig = ""
        private var pageHiddenClock: View? = null
        private var pageHiddenClockAlpha = 1f
        // v1.3.0 内联大卡：原生锁屏时钟抬高/缩小避让
        private var clockCompactTarget = 1f
        private var clockCompactApplied = false
        private var clockCompactScaleApplied = 1f
        private var clockCompactShift = 0f
        private var clockCompactShiftApplied = 0f
        private var lastClockAppliedScale = 1f
        private var lastClockAppliedShift = 0f
        private var clockHandoffPending = false
        private var clockHandoffScale = 1f
        private var clockHandoffShift = 0f
        private var clockNaturalRestoreUntil = 0L
        private var lastClockScaleLog = ""
        private var lastClockDiagSig = ""
        private var clockOrigSx = 1f
        private var clockOrigSy = 1f
        private var clockOrigTx = 0f
        private var clockOrigTy = 0f
        private var clockOrigAlpha = 1f
        private var clockOrigPivotX = 0f
        private var clockOrigPivotY = 0f
        private var liveSuppressOpenUntil = 0L
        private val pageHiddenDateViews = ArrayList<Pair<View, Float>>()
        private var lastClockTextLog = ""
        private var lastRecorderTextLog = ""
        private val pageHiddenBranches = ArrayList<Pair<View, Int>>()
        private var liveDownX = 0f
        private var liveDownY = 0f
        private var liveDesiredH = 0
        private var liveCardW = 0
        private var liveCardTop = 0
        private var liveCardH = 0
        private var livePrevPinned: String? = null
        private var livePrevSaved = false
        private var lastLiveGeomSig = ""
        private var clockBoxRef: java.lang.ref.WeakReference<View>? = null

        // v1.3.24 记录上一轮普通通知 key 集合，用于检测新消息到达并把通知胶囊推到首位
        private var lastNotifKeys: Set<String> = emptySet()
        // v1.3.34 多条普通通知场景：新到通知先单独作为前景胶囊展示 3 秒，再融入「N 条通知」聚合卡
        private val freshNotifHoldMs = 3000L
        private var freshNotifId: String? = null
        private var freshNotifUntil: Long = 0L
        private var notifMergeAnim: ValueAnimator? = null
        // v1.3.36 取消普通通知全局最高优先级；仅亮屏/新通知到达时临时置顶 3 秒，记下归还的原前景卡
        private var notifPriorityUntil: Long = 0L
        private var notifPriorityReturnId: String? = null
        private var wakeNotifPriorityPending = false
        private var notifTrackingReady = false
        private var notifHideAnim: ValueAnimator? = null
        // v1.3.37 亮屏 3 秒置顶期间抑制系统唤醒引起的通知内容刷新，不轮播最近/单条通知
        private var notifWakeSuppressUntil: Long = 0L
        // v1.3.35 普通通知内容签名（检测同一通知 key 的新消息更新）与每个通知最近到达/更新时间（用于聚合图标排序）
        private var lastNormalSigs: Map<String, String> = emptyMap()
        private val normalRecencyAt = HashMap<String, Long>()
        private var lastCardsDiag: String = ""

        // 触摸、按压光晕、左右果冻切卡与上拉展开手势状态
        private var islandOwnsTouch = false
        private var capsuleDownX = 0f
        private var capsuleDownY = 0f
        private var swipingCard = false
        private var pullingExpand = false
        // v1.3.24 括号内形变切卡：旧胶囊缩短、新胶囊从括号侧长出（不再整体拖出胶囊范围）
        private var dragMorphActive = false
        private var dragMorphP = 0f
        private var dragMorphDelta = 1
        private var deckFullW = 0
        private var deckCardH = 0
        private var capsuleBaseSideMargin = -1
        private var capsuleBaseWidthPx = 0
        private var capsuleHostWidthNow = 0
        private var capsuleHostWidthGoal = -1
        private var capsuleHostWidthAnim: ValueAnimator? = null
        private var morphAnim: ValueAnimator? = null
        private var lastMorphBlurPx = -1f
        private val dropletClipPath = Path()
        private val dropletOldContentClip = Path()
        private val dropletRimPath = Path()
        private val dropletTmpRect = RectF()
        private var morphOverlayActive = false
        private var morphOverlayParent: ViewGroup? = null
        private var swipeDetentFired = false
        private var pullDetentFired = false
        private val tmpLoc = IntArray(2)

        private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
        private fun dpf(v: Float): Float = v * ctx.resources.displayMetrics.density

        private val backRestScale = 0.92f
        private val backRestAlpha = 0.56f
        // v1.3.33 静止态隐藏后景胶囊的预览内容，只保留两层错位玻璃轮廓；横滑/切卡/新消息弹出时才渐显
        private val backRestContentAlpha = 0f
        private fun backRestTy(): Float = dpf(5f)
        private var newNotifPopAnim: ValueAnimator? = null
        // v1.3.78 锁屏无其它胶囊时，单应用普通通知到达/更新的轻量入场动画
        private var singleNotifArriveAnim: ValueAnimator? = null
        private var singleNotifArriveDeadline = 0L
        private var pendingSingleArriveAt = 0L
        private var pendingSingleArriveFull = false
        // v1.3.81 亮屏（含消息唤醒亮屏）后首次出现的新单胶囊：用于在亮屏抑制窗口内也能识别并播放入场动画
        private var wakeScreenOnWallMs = 0L
        private var screenOffWallMs = 0L
        private var wakeArriveFiredForScreenOn = false
        private var nativeStackRehideDiagAt = 0L

        private fun applyRoleInteractivity(cap: LiquidGlassCapsuleView, slot: CardSlotViews, isFront: Boolean) {
            cap.isFrontRole = isFront
            cap.isClickable = isFront
            slot.artWrap.isClickable = isFront
            slot.playBtn.isClickable = isFront
            if (!isFront) {
                cap.onPressEnd()
                cap.setPullHighlight(0f)
            }
        }

        /** 双真玻璃物理角色互换：已升至中位的原底层卡原地成为新主卡（零瞬移、零换壳），旧主卡退居背后成为新背板 */
        private fun swapDeckRoles() {
            val oldFront = capsule ?: return
            val oldFrontSlot = frontSlot ?: return
            val newFront = backCapsule ?: return
            val newFrontSlot = backSlot ?: return

            capsule = newFront
            frontSlot = newFrontSlot
            capsuleContent = newFrontSlot.root
            artWrap = newFrontSlot.artWrap

            backCapsule = oldFront
            backSlot = oldFrontSlot

            applyRoleInteractivity(oldFront, oldFrontSlot, isFront = false)
            applyRoleInteractivity(newFront, newFrontSlot, isFront = true)

            newFront.bringToFront()
            pageDots?.bringToFront()
        }

        fun isSuppressingClockAvoidance(): Boolean =
            shouldHideStack && !expanded && cachedCfg.enabled && cachedCfg.hideOriginal && isNormalKeyguardLocked() &&
                !liveBouncerGuard && pendingNavLaunchPkg == null

        fun isShadeOverlayOpenPublic(): Boolean = isShadeOverlayOpen()

        fun isExpandedOnNormalLockscreen(): Boolean =
            expanded && cachedCfg.enabled && cachedCfg.hideOriginal && isNormalKeyguardLocked()

        fun isExpandingFromMusicKeyguardPublic(): Boolean =
            expandAfterMusicKeyguardExit || expanded

        fun onNativeSwipeDownFoldToIsland() {
            runOnMainSyncOrPost {
                if (!expanded || !isNormalKeyguardLocked()) return@runOnMainSyncOrPost
                haptic(HapticFeedbackConstants.CLOCK_TICK)
                animateCollapseToIsland(resetAlgoProgressAfter = true)
            }
        }

        fun invalidateSignature() {
            lastSignature = ""
        }

        private fun haptic(constant: Int) {
            try {
                (capsule ?: root)?.performHapticFeedback(
                    constant,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
            } catch (_: Throwable) {}
        }

        /** 从专辑封面/通知图标提取主色调用于按压左侧图标时的氛围光（单色白/灰图标返回纯白，绝不兜底冷蓝） */
        private fun sampleVibrantColor(drawable: Drawable?, bitmap: Bitmap? = null): Int {
            val fallback = Color.WHITE
            val bmp: Bitmap = try {
                if (bitmap != null && !bitmap.isRecycled) {
                    Bitmap.createScaledBitmap(bitmap, 16, 16, true)
                } else if (drawable != null) {
                    val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                    val c = Canvas(b)
                    val old = drawable.copyBounds()
                    drawable.setBounds(0, 0, 16, 16)
                    drawable.draw(c)
                    drawable.bounds = old
                    b
                } else return fallback
            } catch (_: Throwable) { return fallback }

            return try {
                var rSum = 0f; var gSum = 0f; var bSum = 0f; var wSum = 0f
                val hsv = FloatArray(3)
                for (y in 0 until bmp.height) {
                    for (x in 0 until bmp.width) {
                        val px = bmp.getPixel(x, y)
                        val a = Color.alpha(px)
                        if (a < 100) continue
                        Color.colorToHSV(px, hsv)
                        // 过滤纯黑白灰（如白色睡眠单色图标），仅对真正有彩色的图标取主色
                        if (hsv[1] < 0.18f || hsv[2] < 0.14f) continue
                        val weight = (0.15f + hsv[1] * hsv[1] * 2.5f) * (0.4f + hsv[2] * 0.6f)
                        rSum += Color.red(px) * weight
                        gSum += Color.green(px) * weight
                        bSum += Color.blue(px) * weight
                        wSum += weight
                    }
                }
                if (wSum <= 0.01f) fallback else {
                    val avg = Color.rgb(
                        (rSum / wSum).toInt().coerceIn(0, 255),
                        (gSum / wSum).toInt().coerceIn(0, 255),
                        (bSum / wSum).toInt().coerceIn(0, 255),
                    )
                    // 适度提亮保鲜，保证按压时呈现柔和彩光
                    Color.colorToHSV(avg, hsv)
                    hsv[1] = hsv[1].coerceAtLeast(0.35f).coerceAtMost(0.88f)
                    hsv[2] = hsv[2].coerceAtLeast(0.76f).coerceAtMost(0.96f)
                    Color.HSVToColor(hsv)
                }
            } catch (_: Throwable) {
                fallback
            } finally {
                try { if (bmp !== bitmap) bmp.recycle() } catch (_: Throwable) {}
            }
        }

        /** 实时同步两侧快捷按钮的底色与文字亮暗极性（适配深色/暖色/极浅纯白壁纸与专辑封面） */
        fun applyAdaptiveAppearance() {
            runOnMainSyncOrPost {
                val bp = Island.nativeBackplaneColor
                val darkFg = Island.isDarkForeground
                capsule?.setThemeColors(bp, darkFg)
                backCapsule?.setThemeColors(bp, darkFg)

                val primaryFg = if (darkFg) Color.argb(235, 24, 24, 28) else Color.argb(248, 255, 255, 255)
                val subFg = if (darkFg) Color.argb(175, 24, 24, 28) else Color.argb(198, 255, 255, 255)
                val pillBg = if (darkFg) Color.argb(28, 0, 0, 0) else Color.argb(56, 255, 255, 255)
                val btnBg = if (darkFg) Color.argb(26, 0, 0, 0) else Color.argb(42, 255, 255, 255)
                val ringColor = if (darkFg) Color.argb(56, 0, 0, 0) else Color.argb(74, 255, 255, 255)

                val ringStroke = Math.max(1, (0.65f * ctx.resources.displayMetrics.density).toInt())
                for (slot in listOfNotNull(frontSlot, backSlot)) {
                    slot.title.setTextColor(primaryFg)
                    if (slot.isClockStyle) {
                        slot.sub.setTextColor(primaryFg)
                        (slot.art.drawable as? ClockGlyphDrawable)?.setTintColor(primaryFg)
                        val dark = Island.isDarkForeground
                        if (!slot.isFlashlightStyle) {
                            (slot.art.background as? GradientDrawable)?.apply {
                                setColor(if (dark) Color.argb(30, 0, 0, 0) else Color.argb(28, 255, 255, 255))
                                setStroke(
                                    Math.max(1, dpf(0.8f).toInt()),
                                    if (dark) Color.argb(58, 0, 0, 0) else Color.argb(76, 255, 255, 255)
                                )
                            }
                        }
                        // v1.3.64 标准胶囊右侧状态文字为次级色、无底托；录音迷你声波跟随主题
                        slot.badge.setTextColor(subFg)
                        slot.badge.background = null
                        slot.miniWave.setColors(
                            bar = if (dark) Color.argb(200, 24, 24, 28) else Color.argb(200, 255, 255, 255),
                            accent = if (dark) Color.rgb(230, 68, 54) else Color.rgb(255, 74, 61)
                        )
                    } else {
                        slot.sub.setTextColor(subFg)
                        slot.badge.setTextColor(primaryFg)
                        (slot.badge.background as? GradientDrawable)?.setColor(pillBg)
                    }
                    (slot.playBtn.background as? GradientDrawable)?.setColor(btnBg)
                    slot.playPauseVector.setTintColor(primaryFg)
                    slot.playBtn.drawable?.let { drw ->
                        if (drw !== slot.playPauseVector) drw.setTint(primaryFg)
                    }
                    (slot.artRing.background as? GradientDrawable)?.setStroke(ringStroke, ringColor)
                }
                bracketLeft?.setDarkForeground(darkFg)
                bracketRight?.setDarkForeground(darkFg)
                bracketCornerLeft?.setDarkForeground(darkFg)
                bracketCornerRight?.setDarkForeground(darkFg)
                if (cards.size > 1) renderPageDots(cards.size, activeCardIndex)
            }
        }

        private fun label(text: String, size: Float, medium: Boolean = false): TextView =
            TextView(ctx).apply {
                this.text = text
                textSize = size
                includeFontPadding = false
                setTextColor(Color.argb(248, 255, 255, 255))
                typeface = if (medium) Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else Typeface.create("sans-serif", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

        private fun runOnMainSyncOrPost(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block()
            else handler.post(block)
        }

        private fun cancelStackAnimator() {
            val a = stackAnim
            stackAnim = null
            val kind = stackAnimKind
            stackAnimKind = 0
            stackAnimDeadline = 0L
            if (a != null) {
                try { a.removeAllUpdateListeners() } catch (_: Throwable) {}
                try { a.removeAllListeners() } catch (_: Throwable) {}
                try { a.cancel() } catch (_: Throwable) {}
            }
            if (kind == 2) animatingCollapse = false
        }

        private fun resetStackAnimProps() {
            cancelStackAnimator()
            animatingCollapse = false
            stack.animate().cancel()
            stack.alpha = 1f
            stack.translationY = 0f
            stack.scaleX = 1f
            stack.scaleY = 1f
        }

        /** v1.3.71 展开：仅做轻量的透明度 + 位移过渡（不做整块通知栈缩放，避免文字重绘与掉帧） */
        private fun startStackExpandAnim() {
            cancelStackAnimator()
            stack.animate().cancel()
            weHidStack = false
            stack.visibility = View.VISIBLE
            stack.scaleX = 1f
            stack.scaleY = 1f
            stack.alpha = 0f
            val fromDy = dpf(30f)
            stack.translationY = fromDy
            val anim = ValueAnimator.ofFloat(0f, 1f)
            anim.duration = 260L
            anim.interpolator = easeOut
            anim.addUpdateListener { va ->
                val f = (va.animatedValue as? Float ?: 1f).coerceIn(0f, 1f)
                stack.alpha = f
                stack.translationY = fromDy * (1f - f)
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (stackAnim !== animation) return
                    stackAnim = null
                    stackAnimKind = 0
                    stackAnimDeadline = 0L
                    stack.alpha = 1f
                    stack.translationY = 0f
                    stack.scaleX = 1f
                    stack.scaleY = 1f
                    LockIslandHook.diag("anim: stack expand settled")
                }
            })
            stackAnim = anim
            stackAnimKind = 1
            stackAnimDeadline = android.os.SystemClock.elapsedRealtime() + 260L + 180L
            anim.start()
        }

        /** v1.3.71 收起：由单一 ValueAnimator 收尾，任何取消/超时都能确定性地落到隐藏或复位状态 */
        private fun startStackCollapseAnim(resetAlgoProgressAfter: Boolean) {
            cancelStackAnimator()
            stack.animate().cancel()
            animatingCollapse = true
            if (resetAlgoProgressAfter) Island.resetStackAlgoDragProgress()
            val startAlpha = stack.alpha.coerceIn(0f, 1f)
            val startTy = stack.translationY
            val endTy = dpf(28f)
            stack.scaleX = 1f
            stack.scaleY = 1f
            val anim = ValueAnimator.ofFloat(0f, 1f)
            anim.duration = 210L
            anim.interpolator = easeInOut
            anim.addUpdateListener { va ->
                val f = (va.animatedValue as? Float ?: 1f).coerceIn(0f, 1f)
                stack.alpha = startAlpha * (1f - f)
                stack.translationY = startTy + (endTy - startTy) * f
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (stackAnim !== animation) return
                    stackAnim = null
                    stackAnimKind = 0
                    stackAnimDeadline = 0L
                    animatingCollapse = false
                    if (shouldHideStack && !expanded && isNormalKeyguardLocked()) {
                        hideStackKeepRows()
                    } else {
                        resetStackAnimProps()
                    }
                    if (resetAlgoProgressAfter) {
                        Island.resetStackAlgoDragProgress()
                    }
                    LockIslandHook.diag("anim: stack collapse settled hidden=${shouldHideStack && !expanded && isNormalKeyguardLocked()}")
                }
            })
            stackAnim = anim
            stackAnimKind = 2
            stackAnimDeadline = android.os.SystemClock.elapsedRealtime() + 210L + 200L
            anim.start()
        }

        /** v1.3.71 动画看门狗：主线程卡顿/动画被系统打断后，兜底把通知栈与胶囊拉回确定状态 */
        private fun ensureStackAnimIfStale(now: Long = android.os.SystemClock.elapsedRealtime()) {
            if (stackAnimKind != 0 && stackAnimDeadline > 0L && now > stackAnimDeadline) {
                val kind = stackAnimKind
                LockIslandHook.diag("anim: stack stale kind=$kind -> force settle")
                cancelStackAnimator()
                animatingCollapse = false
                if (kind == 2 && shouldHideStack && !expanded && isNormalKeyguardLocked()) {
                    hideStackKeepRows()
                    Island.resetStackAlgoDragProgress()
                } else {
                    resetStackAnimProps()
                }
            } else if (animatingCollapse && stackAnim == null) {
                animatingCollapse = false
            }
        }

        /** v1.3.33 静止态统一隐藏后景预览内容（只留底部玻璃层次），动态横滑/切卡时再渐显 */
        private fun currentBackRestContentAlpha(): Float = backRestContentAlpha

        private fun refreshDeckGlassBlur(force: Boolean = false) {
            capsule?.refreshNativeBlur(force)
            backCapsule?.refreshNativeBlur(force)
        }

        private fun resetDeckRestState() {
            cancelSingleNotifArrive(reset = true)
            val oldPopAnim = newNotifPopAnim
            newNotifPopAnim = null
            try { oldPopAnim?.cancel() } catch (_: Throwable) {}
            val oldMergeAnim = notifMergeAnim
            notifMergeAnim = null
            try { oldMergeAnim?.cancel() } catch (_: Throwable) {}
            val oldNotifHideAnim = notifHideAnim
            notifHideAnim = null
            try { oldNotifHideAnim?.cancel() } catch (_: Throwable) {}
            animatingDeckSwitch = false
            val oldHostWidthAnim = capsuleHostWidthAnim
            capsuleHostWidthAnim = null
            try { oldHostWidthAnim?.cancel() } catch (_: Throwable) {}
            restoreMorphOverlay()
            clearDropletClip()
            restoreSlotContentLayout()
            morphAnim?.let { val a = it; morphAnim = null; a.cancel() }
            if (dragMorphActive) {
                dragMorphActive = false
                dragMorphP = 0f
                restoreDeckLayoutMatch()
                capsule?.skipBlurOnResize = false
                backCapsule?.skipBlurOnResize = false
                refreshDeckGlassBlur(force = true)
            }
            capsule?.let { cap ->
                cap.animate().cancel()
                cap.translationX = 0f
                cap.translationY = 0f
                cap.rotation = 0f
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
                cap.onPressEnd()
                cap.bringToFront()
            }
            clearMorphBlur()
            capsuleContent?.let { content ->
                content.animate().cancel()
                content.alpha = 1f
                content.translationX = 0f
            }
            backCapsule?.let { back ->
                back.animate().cancel()
                back.translationX = 0f
                back.translationY = backRestTy()
                back.scaleX = backRestScale
                back.scaleY = backRestScale
                back.alpha = backRestAlpha
            }
            backSlot?.root?.let { bc ->
                bc.animate().cancel()
                bc.alpha = currentBackRestContentAlpha()
                bc.translationX = 0f
            }
            if (capsuleBaseSideMargin >= 0) {
                val goal = frontHostWidthGoal()
                capsuleHostWidthGoal = goal
                applyCapsuleHostWidthPx(resolveHostWidthPx(goal), freezeBlur = false)
                releaseDeckBlurFreeze()
            }
        }

        /** v1.3.71 展开前清掉上拉手势留在胶囊外壳上的拉伸/位移形变，避免隐藏后残留到下次亮屏 */
        private fun resetCapsuleOuterForExpand() {
            capsule?.let { cap ->
                cap.animate().cancel()
                cap.translationX = 0f
                cap.translationY = 0f
                cap.rotation = 0f
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
                cap.onPressEnd()
            }
            capsuleContent?.let { content ->
                content.animate().cancel()
                content.alpha = 1f
                content.translationX = 0f
            }
            backCapsule?.let { back ->
                back.animate().cancel()
                back.translationX = 0f
                back.translationY = backRestTy()
                back.scaleX = backRestScale
                back.scaleY = backRestScale
                back.alpha = backRestAlpha
            }
            backSlot?.root?.let { bc ->
                bc.animate().cancel()
                bc.alpha = currentBackRestContentAlpha()
                bc.translationX = 0f
            }
        }

        fun shouldBlockMusicKeyguardEnter(): Boolean =
            liveWindowOpen && liveStickyOpen && cachedCfg.enabled && screenInteractive

        /** v1.3.18 切换卡片/系统页面后若动画被打断，静态阶段兜底还原底部胶囊，防止停留在挤压/半透明变形状态 */
        private fun ensureCapsuleRestIfIdle() {
            val now = android.os.SystemClock.elapsedRealtime()
            if (singleNotifArriveAnim != null) {
                if (now <= singleNotifArriveDeadline) return
                LockIslandHook.diag("notif: single arrive anim stale -> force rest")
                cancelSingleNotifArrive(reset = true)
            }
            if (animatingCapsule && capsuleAnimDeadline > 0L && now > capsuleAnimDeadline) {
                // v1.3.18 动画句柄被 cancel 时 withEndAction 不会执行，超时后强制解除 animatingCapsule，否则胶囊会永久停在 1.10/0.88 挤压态
                animatingCapsule = false
                capsuleAnimDeadline = 0L
                LockIslandHook.diag("live: capsule anim stale -> force rest")
            }
            if (animatingCapsule || animatingLive || liveMorphActive || swipingCard || animatingDeckSwitch || pullingExpand || livePullingDown) return
            val host = capsuleHost ?: return
            val cap = capsule
            val hostBad = Math.abs(host.scaleX - 1f) > 0.02f || Math.abs(host.scaleY - 1f) > 0.02f ||
                Math.abs(host.alpha - 1f) > 0.02f || Math.abs(host.translationY) > 1.5f
            // v1.3.71 胶囊外壳的 jelly 回弹（零点几的过冲）属于正常余振，不要被静态兜底一把拍平；
            // 只有明显卡在变形态时才强制复位
            val capBad = cap != null && (Math.abs(cap.scaleX - 1f) > 0.07f || Math.abs(cap.scaleY - 1f) > 0.07f ||
                Math.abs(cap.translationX) > 3f || Math.abs(cap.translationY) > 3f || Math.abs(cap.alpha - 1f) > 0.05f)
            if (hostBad) {
                LockIslandHook.diag("live: capsule rest restore host=${host.scaleX}/${host.scaleY}/${host.alpha}/${host.translationY} cap=${cap?.scaleX}/${cap?.scaleY}/${cap?.alpha}")
                resetCapsuleAnimProps()
            } else if (capBad && cap != null) {
                LockIslandHook.diag("live: capsule outer rest restore cap=${cap.scaleX}/${cap.scaleY}/${cap.alpha}/${cap.translationY}")
                cap.animate().cancel()
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.translationX = 0f
                cap.translationY = 0f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
                cap.onPressEnd()
            }
            val r = root
            if (r != null && r.visibility == View.VISIBLE &&
                (Math.abs(r.scaleX - 1f) > 0.001f || Math.abs(r.scaleY - 1f) > 0.001f ||
                    Math.abs(r.alpha - 1f) > 0.01f || Math.abs(r.translationY) > 0.5f)
            ) {
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
                r.scaleX = 1f
                r.scaleY = 1f
            }
        }

        private fun resetCapsuleAnimProps() {
            val host = capsuleHost ?: return
            host.animate().cancel()
            animatingCapsule = false
            capsuleAnimDeadline = 0L
            host.alpha = 1f
            host.translationY = 0f
            host.scaleX = 1f
            host.scaleY = 1f
            resetDeckRestState()
        }

        private fun isPointInView(v: View?, rawX: Float, rawY: Float, slopPx: Int = 0): Boolean {
            if (v == null || v.visibility != View.VISIBLE || v.alpha < 0.05f || v.width <= 0 || v.height <= 0) {
                return false
            }
            v.getLocationOnScreen(tmpLoc)
            val l = tmpLoc[0] - slopPx
            val t = tmpLoc[1] - slopPx
            val r = tmpLoc[0] + v.width + slopPx
            val b = tmpLoc[1] + v.height + slopPx
            return rawX >= l && rawX <= r && rawY >= t && rawY <= b
        }

        private fun isEffectivelyVisible(v: View?): Boolean {
            var cur = v
            var a = 1f
            while (cur != null) {
                if (cur.visibility != View.VISIBLE) return false
                a *= cur.alpha
                if (a < 0.1f) return false
                cur = cur.parent as? View
            }
            return true
        }

        /** 绑定底层背板到指定下标的通知卡（1:1 完整镜像主卡排版，避免重复绑定） */
        private fun ensureBackPreviewCard(targetIdx: Int) {
            if (cards.size <= 1) return
            val slot = backSlot ?: return
            val safeIdx = ((targetIdx % cards.size) + cards.size) % cards.size
            val card = cards[safeIdx]
            val isClockCard = isTimeDrivenPkg(card.notif?.sbn?.packageName) || isFlashlightCard(card)
            val sig = buildString {
                append(safeIdx).append('/').append(cards.size).append('|')
                append(card.id).append('|').append(card.tier).append('|')
                append(card.title).append('|')
                // v1.3.25 时钟/录音计时由 50ms ticker 原地刷新，避免整卡重绑
                if (!isClockCard) append(card.subtitle)
                append('|').append(card.playing).append('|').append(card.secret)
                card.stackKeys?.let { append("|sk:").append(it.joinToString(",")) }
            }
            if (safeIdx == backPreviewIndex && sig == backPreviewSig) return
            backPreviewIndex = safeIdx
            backPreviewSig = sig
            bindCardToSlot(slot, card, safeIdx, cards.size, isFront = false)
        }

        /** v1.3.24 清理被遮盖卡片的模糊渲染效果（应用到当前旧主卡与背板内容） */
        private fun clearMorphBlur(frontView: LiquidGlassCapsuleView? = capsule) {
            try {
                capsuleContent?.setRenderEffect(null)
                backSlot?.root?.setRenderEffect(null)
                frontSlot?.root?.setRenderEffect(null)
            } catch (_: Throwable) {}
            lastMorphBlurPx = -1f
        }

        /** 水滴融合期间：把旧卡内容抽到裁切层顶层单独绘制，旧玻璃隐藏；新卡玻璃拉满全宽作为唯一液体主体，
         *  这样两滴融合时只存在一条外轮廓，不会出现两张胶囊各自描边拼接的接缝。 */
        private fun ensureMorphOverlay(fullW: Int, h: Int, topM: Int) {
            if (morphOverlayActive) return
            val cap = capsule ?: return
            val back = backCapsule ?: return
            val deck = deckClip as? DropletClipLayout ?: return
            val content = frontSlot?.root ?: return
            val oldParent = content.parent as? ViewGroup ?: return
            cap.animate().cancel()
            back.animate().cancel()
            content.animate().cancel()
            oldParent.removeView(content)
            morphOverlayParent = oldParent
            content.layoutParams = FrameLayout.LayoutParams(fullW, h).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = topM
            }
            content.alpha = 1f
            content.translationX = 0f
            content.translationY = 0f
            deck.addView(content)
            // 旧胶囊整颗隐藏（玻璃/描边/内容都交给统一主体 + content overlay）
            cap.visibility = View.INVISIBLE
            // 新胶囊始终按满宽布局，由裁切层按水滴轮廓露出；内容保持隐藏，切卡完成后再显示
            back.visibility = View.VISIBLE
            back.translationX = 0f
            back.translationY = 0f
            back.scaleX = 1f
            back.scaleY = 1f
            back.rotation = 0f
            back.alpha = 1f
            val lp = back.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && (lp.width != fullW || lp.height != h || lp.gravity != (Gravity.TOP or Gravity.START) || lp.topMargin != topM)) {
                lp.width = fullW
                lp.height = h
                lp.gravity = Gravity.TOP or Gravity.START
                lp.topMargin = topM
                back.layoutParams = lp
            }
            morphOverlayActive = true
        }

        private fun restoreMorphOverlay() {
            if (!morphOverlayActive) return
            morphOverlayActive = false
            val deck = deckClip as? DropletClipLayout
            val content = frontSlot?.root
            if (content != null) {
                content.animate().cancel()
                try { content.setRenderEffect(null) } catch (_: Throwable) {}
                (content.parent as? ViewGroup)?.removeView(content)
                val target = morphOverlayParent ?: capsule
                if (target != null && content.parent == null) {
                    content.layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    target.addView(content)
                }
                content.alpha = 1f
                content.translationX = 0f
                content.translationY = 0f
            }
            deck?.setOldContentOverlay(null, null)
            deck?.setMorphClip(null)
            capsule?.visibility = View.VISIBLE
            morphOverlayParent = null
            lastMorphBlurPx = -1f
        }

        /** v1.3.24 准备括号内形变参数：记录满宽/高度，形变期间暂停逐帧原生材质重挂 */
        private fun prepareSwipeMorph(delta: Int) {
            val cap = capsule ?: return
            val back = backCapsule ?: return
            if (!dragMorphActive) {
                morphAnim?.let { val a = it; morphAnim = null; a.cancel() }
                deckFullW = (deckClip?.width ?: 0).takeIf { it > 0 } ?: cap.width
                deckCardH = cap.height.takeIf { it > 0 } ?: dp(50)
                if (deckFullW <= 0) return
                dragMorphActive = true
                dragMorphP = 0f
                cap.skipBlurOnResize = true
                back.skipBlurOnResize = true
                cap.animate().cancel()
                back.animate().cancel()
                cap.setPullHighlight(0f)
                back.visibility = View.VISIBLE
                clearMorphBlur(cap)
            }
            dragMorphDelta = if (delta > 0) 1 else -1
        }

        /** 按进度驱动“两滴水逐渐融合”：新胶囊玻璃始终满宽并由水滴轮廓裁出，旧胶囊内容模糊叠加在左侧随进度淡出 */
        private fun applySwipeMorph(pRaw: Float, delta: Int) {
            val cap = capsule ?: return
            val back = backCapsule ?: return
            val p = pRaw.coerceIn(0f, 1f)
            val fullW = deckFullW
            val h = deckCardH
            if (fullW <= 0 || h <= 0) return
            fun smooth(t: Float): Float { val x = t.coerceIn(0f, 1f); return x * x * (3f - 2f * x) }
            val topM = dp(30)
            ensureMorphOverlay(fullW, h, topM)
            // 3/5 处完成合拢：旧滴收窄到 0，新胶囊长到满宽
            val mergeP = (p / 0.60f).coerceIn(0f, 1f)
            val baseNewW = Math.round(fullW * mergeP).coerceIn(0, fullW)
            val oldW = fullW - baseNewW
            // 1/5 处两滴开始接触，0.20→0.52 之间颈部（水滴粘连处）由细变宽，像真实水滴融合
            val fusionRaw = ((p - 0.20f) / 0.32f).coerceIn(0f, 1f)
            val fusion = fusionRaw * fusionRaw * (3f - 2f * fusionRaw)
            val desiredOverlap = if (fusionRaw > 0f && oldW > 0 && baseNewW > 0) {
                val maxO = h * 0.42f
                val gate = (fusionRaw / 0.05f).coerceIn(0f, 1f)
                Math.round(maxO * fusion * gate).coerceAtLeast(1)
            } else 0
            val newW = Math.min(fullW, baseNewW + desiredOverlap)
            // 新卡玻璃满宽布局（裁切路径露出哪一段就是哪一段轮廓），内容保持空白
            back.translationX = 0f
            back.translationY = 0f
            back.scaleX = 1f
            back.scaleY = 1f
            back.rotation = 0f
            back.alpha = 1f
            val oldContent = frontSlot?.root
            oldContent?.animate()?.cancel()
            // 旧内容随水滴被吸收：0.48→0.60 柔和淡出
            val absorbFade = ((0.60f - p) / 0.12f).coerceIn(0f, 1f)
            oldContent?.alpha = ((1f - 0.14f * p) * absorbFade).coerceIn(0f, 1f)
            // 滑动一开始旧卡内容就进入柔焦模糊，全程保持模糊状态
            val blurT = ((p - 0.005f) / 0.15f).coerceIn(0f, 1f)
            val blurPx = dpf(6.8f) * blurT * blurT
            if (oldContent != null) {
                if (blurPx <= 0.25f) {
                    if (lastMorphBlurPx >= 0f) {
                        try { oldContent.setRenderEffect(null) } catch (_: Throwable) {}
                        lastMorphBlurPx = 0f
                    }
                } else if (lastMorphBlurPx < 0f || Math.abs(blurPx - lastMorphBlurPx) > dpf(0.3f)) {
                    try {
                        oldContent.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP))
                        lastMorphBlurPx = blurPx
                    } catch (_: Throwable) {}
                }
            }
            // 新胶囊内容在切卡完成前始终空白，不提前露出图标/标题/封面
            backSlot?.root?.let { bc ->
                bc.animate()?.cancel()
                bc.translationX = 0f
                bc.alpha = 0f
            }
            applyDropletClip(fullW, h, oldW, newW, fusionRaw, fusion, topM)
        }

        /** 生成单一水滴外轮廓：未接触时是两颗圆润胶囊，接触后形成光滑内收的液桥颈，合拢后恢复标准胶囊 */
        private fun applyDropletClip(fullW: Int, h: Int, oldW: Int, newW: Int, fusionRaw: Float, fusion: Float, topM: Int) {
            val deck = deckClip as? DropletClipLayout ?: return
            val root = frontSlot?.root
            if (oldW <= 0 || newW <= 0) {
                deck.setMorphClip(null)
                deck.setOldContentOverlay(root, null)
                return
            }
            val w = fullW.toFloat()
            val top = topM.toFloat()
            val bottom = top + h.toFloat()
            val rad = h / 2f
            val newLeft = fullW - newW
            val overlap = oldW - newLeft
            val rL = Math.min(rad, oldW / 2f)
            val rR = Math.min(rad, newW / 2f)

            dropletOldContentClip.reset()
            dropletOldContentClip.addRoundRect(RectF(0f, top, oldW.toFloat(), bottom), rL, rL, Path.Direction.CW)

            if (newW >= fullW) {
                // 新胶囊已经长满整颗：直接呈现正常单胶囊轮廓
                deck.setMorphClip(null)
                deck.setOldContentOverlay(root, dropletOldContentClip)
                return
            }
            dropletClipPath.reset()
            val connected = fusionRaw > 0.001f && overlap > 0
            if (!connected) {
                // 两滴尚未粘连：各自保持完整圆润胶囊轮廓
                dropletClipPath.addRoundRect(RectF(0f, top, oldW.toFloat(), bottom), rL, rL, Path.Direction.CW)
                dropletClipPath.addRoundRect(RectF(newLeft.toFloat(), top, w, bottom), rR, rR, Path.Direction.CW)
                deck.setMorphClip(dropletClipPath)
                deck.setOldContentOverlay(root, dropletOldContentClip)
                return
            }
            val wx = oldW - overlap / 2f
            val maxNW = Math.min(wx - rL, w - wx - rR) - dpf(1f)
            if (maxNW <= dpf(2f)) {
                // 已进入最后吸收：两瓣并集本身就是连续轮廓
                dropletClipPath.addRoundRect(RectF(0f, top, oldW.toFloat(), bottom), rL, rL, Path.Direction.CW)
                dropletClipPath.addRoundRect(RectF(newLeft.toFloat(), top, w, bottom), rR, rR, Path.Direction.CW)
                deck.setMorphClip(dropletClipPath)
                deck.setOldContentOverlay(root, dropletOldContentClip)
                return
            }
            // 接触瞬间颈口接近闭合（0.05h），随融合逐渐撑开成正常胶囊高度
            val neckRatio = (0.05f + 0.95f * fusion).coerceIn(0.05f, 1f)
            val depth = rad * (1f - neckRatio)
            val nw = Math.min(maxNW, rad * 0.92f)
            val yTop = top
            val yBottom = bottom
            val yValleyTop = yTop + depth
            val yValleyBottom = yBottom - depth

            // 左侧水滴（含圆头）
            dropletClipPath.moveTo(rL, yTop)
            dropletClipPath.lineTo(wx - nw, yTop)
            // 上半颈部：从左滴上沿顺滑收腰到液桥中心，再顺滑展开到右滴上沿
            dropletClipPath.cubicTo(wx - nw * 0.55f, yTop, wx - nw * 0.35f, yValleyTop, wx, yValleyTop)
            dropletClipPath.cubicTo(wx + nw * 0.35f, yValleyTop, wx + nw * 0.55f, yTop, wx + nw, yTop)
            dropletClipPath.lineTo(w - rR, yTop)
            dropletTmpRect.set(w - 2f * rR, yTop, w, yBottom)
            dropletClipPath.arcTo(dropletTmpRect, -90f, 180f, false)
            // 下半颈部镜像
            dropletClipPath.lineTo(wx + nw, yBottom)
            dropletClipPath.cubicTo(wx + nw * 0.55f, yBottom, wx + nw * 0.35f, yValleyBottom, wx, yValleyBottom)
            dropletClipPath.cubicTo(wx - nw * 0.35f, yValleyBottom, wx - nw * 0.55f, yBottom, wx - nw, yBottom)
            dropletClipPath.lineTo(rL, yBottom)
            dropletTmpRect.set(0f, yTop, 2f * rL, yBottom)
            dropletClipPath.arcTo(dropletTmpRect, 90f, 180f, false)
            dropletClipPath.close()
            deck.setMorphClip(dropletClipPath)
            deck.setOldContentOverlay(root, dropletOldContentClip)
        }

        private fun clearDropletClip() {
            (deckClip as? DropletClipLayout)?.setMorphClip(null)
        }

        /** 滑动形变期间卡槽内容保持满宽自然排版，不随胶囊宽度压缩；超出部分由胶囊圆角轮廓裁切，等效从括号侧拉出 */
        private fun setSlotMorphContentWidth(slot: CardSlotViews?, fullW: Int) {
            val root = slot?.root ?: return
            val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return
            val targetGravity = Gravity.TOP or Gravity.START
            if (lp.width != fullW || lp.height != FrameLayout.LayoutParams.MATCH_PARENT || lp.gravity != targetGravity) {
                lp.width = fullW
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                lp.gravity = targetGravity
                root.layoutParams = lp
            }
        }

        private fun restoreSlotContentLayout() {
            for (slot in arrayOf(frontSlot, backSlot)) {
                val root = slot?.root ?: continue
                val lp = root.layoutParams as? FrameLayout.LayoutParams ?: continue
                if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT || lp.height != FrameLayout.LayoutParams.MATCH_PARENT) {
                    lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                    lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                    lp.gravity = Gravity.TOP or Gravity.START
                    root.layoutParams = lp
                }
            }
        }

        private fun restoreDeckLayoutMatch() {
            clearDropletClip()
            restoreSlotContentLayout()
            val cap = capsule ?: return
            val back = backCapsule ?: return
            val h = deckCardH.takeIf { it > 0 } ?: cap.height.coerceAtLeast(dp(50))
            val topM = dp(30)
            for (v in arrayOf<View>(cap, back)) {
                val lp = v.layoutParams as? FrameLayout.LayoutParams ?: continue
                if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT || lp.height != h ||
                    lp.gravity != Gravity.TOP || lp.topMargin != topM
                ) {
                    lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                    lp.height = h
                    lp.gravity = Gravity.TOP
                    lp.topMargin = topM
                    v.layoutParams = lp
                }
            }
        }

        private fun finishMorphCancel() {
            dragMorphActive = false
            dragMorphP = 0f
            morphAnim = null
            restoreMorphOverlay()
            restoreDeckLayoutMatch()
            capsule?.skipBlurOnResize = false
            backCapsule?.skipBlurOnResize = false
            clearMorphBlur()
            capsule?.bringToFront()
            refreshDeckGlassBlur(force = true)
            resetDeckRestState()
            if (cards.size > 1 && !swipingCard && !animatingDeckSwitch) {
                backPreviewIndex = -1
                backPreviewSig = ""
                ensureBackPreviewCard(activeCardIndex + 1)
                backCapsule?.visibility = View.VISIBLE
                backSlot?.root?.alpha = currentBackRestContentAlpha()
            }
        }

        /** 横向拖动（恢复 v1.3.23 原始横滑动画：主胶囊跟手平移 + 轻微挤压，背板预览卡上浮显形） */
        private fun applyHorizontalJellyDrag(dx: Float) {
            val cap = capsule ?: return
            val content = capsuleContent
            val back = backCapsule
            val backContent = backSlot?.root
            val multi = cards.size > 1
            val pendingHostAnim = capsuleHostWidthAnim
            if (pendingHostAnim != null) {
                capsuleHostWidthAnim = null
                try { pendingHostAnim.cancel() } catch (_: Throwable) {}
            }
            val maxSlide = Math.max(cap.width * 0.52f, dpf(112f))
            val progress = (Math.abs(dx) / maxSlide).coerceIn(0f, 1f)
            cap.animate().cancel()
            content?.animate()?.cancel()
            if (multi) {
                val delta = if (dx <= 0f) 1 else -1
                ensureBackPreviewCard(activeCardIndex + delta)
                // v1.3.28 时钟卡与普通卡宽度不同：拖动时宿主胶囊宽度随进度平滑过渡，避免切卡瞬间跳宽
                val fromHostW = resolveHostWidthPx(frontHostWidthGoal())
                val toHostW = resolveHostWidthPx(targetHostWidthGoal(delta))
                if (fromHostW != toHostW) {
                    val widthP = (Math.abs(dx) / dpf(96f)).coerceIn(0f, 1f)
                    applyCapsuleHostWidthPx(Math.round(fromHostW + (toHostW - fromHostW) * widthP), freezeBlur = true)
                } else {
                    applyCapsuleHostWidthPx(fromHostW, freezeBlur = true)
                }
                cap.translationX = (dx * 0.85f).coerceIn(-maxSlide, maxSlide)
                cap.rotation = 0f
                cap.alpha = 1f
                cap.scaleX = 1f + 0.038f * progress
                cap.scaleY = 1f - 0.044f * progress
                content?.alpha = (1f - 0.18f * progress).coerceIn(0.82f, 1f)
                if (back != null && back.visibility == View.VISIBLE) {
                    back.animate().cancel()
                    val bs = backRestScale + (1f - backRestScale) * progress
                    back.scaleX = bs
                    back.scaleY = bs
                    back.translationY = backRestTy() * (1f - progress)
                    back.alpha = backRestAlpha + (1f - backRestAlpha) * progress
                    backContent?.animate()?.cancel()
                    val rest = currentBackRestContentAlpha()
                    backContent?.alpha = if (rest < 0.01f) (progress * 1.85f).coerceIn(0f, 1f) else rest + (1f - rest) * progress
                }
                val crossed = Math.abs(dx) >= dp(28)
                if (crossed && !swipeDetentFired) {
                    swipeDetentFired = true
                    haptic(HapticFeedbackConstants.CLOCK_TICK)
                } else if (!crossed && swipeDetentFired) {
                    swipeDetentFired = false
                }
            } else {
                cap.translationX = (dx * 0.22f).coerceIn(-dpf(22f), dpf(22f))
                cap.rotation = 0f
                cap.alpha = 1f
                cap.scaleX = 1f + 0.035f * progress
                cap.scaleY = 1f - 0.035f * progress
            }
        }

        /** 向上轻拉胶囊：液态水滴拉伸抬升形变，达到临界轻震提示，松手即展开原厂系统通知栈 */
        private fun applyVerticalPullExpand(dy: Float) {
            val cap = capsule ?: return
            val back = backCapsule
            val upward = (-dy).coerceAtLeast(0f)
            val p = (upward / dpf(88f)).coerceIn(0f, 1f)

            cap.animate().cancel()
            cap.translationY = -dpf(24f) * p
            cap.scaleX = 1f + 0.075f * p
            cap.scaleY = 1f + 0.14f * p
            cap.setPullHighlight(p)

            if (back != null && back.visibility == View.VISIBLE) {
                back.animate().cancel()
                back.translationY = backRestTy() * (1f - p * 0.8f) - dpf(10f) * p
                back.alpha = (backRestAlpha * (1f - 0.55f * p)).coerceIn(0.2f, 1f)
            }

            val crossed = upward >= dp(32)
            if (crossed && !pullDetentFired) {
                pullDetentFired = true
                haptic(HapticFeedbackConstants.CLOCK_TICK)
            } else if (!crossed && pullDetentFired) {
                pullDetentFired = false
            }
        }

        /** 未达阈值：恢复原始回弹动画（主胶囊回位，背板回到底层预览位） */
        private fun springDeckBackToRest() {
            val hostGoal = frontHostWidthGoal()
            val hostTo = resolveHostWidthPx(hostGoal)
            capsuleHostWidthGoal = hostGoal
            if (Math.abs(hostTo - capsuleHostWidthNow) > 1) {
                animateCapsuleHostWidthToGoal(hostGoal, 210L)
            } else {
                applyCapsuleHostWidthPx(hostTo, freezeBlur = false)
                releaseDeckBlurFreeze()
            }
            capsule?.let { cap ->
                cap.setPullHighlight(0f)
                cap.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .rotation(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(230L)
                    .setInterpolator(jellyBounce)
                    .start()
            }
            capsuleContent?.animate()
                ?.alpha(1f)
                ?.translationX(0f)
                ?.setDuration(180L)
                ?.setInterpolator(easeOut)
                ?.start()
            backSlot?.root?.animate()
                ?.alpha(currentBackRestContentAlpha())
                ?.setDuration(200L)
                ?.setInterpolator(easeOut)
                ?.start()
            backCapsule?.animate()
                ?.translationY(backRestTy())
                ?.scaleX(backRestScale)
                ?.scaleY(backRestScale)
                ?.alpha(backRestAlpha)
                ?.setDuration(210L)
                ?.setInterpolator(easeOut)
                ?.withEndAction {
                    if (!swipingCard && !animatingDeckSwitch && cards.size > 1) {
                        ensureBackPreviewCard(activeCardIndex + 1)
                    }
                }
                ?.start()
        }

        /** 越过阈值：恢复 v1.3.23 原始切卡动画（主胶囊向滑动方向滑出并缩小淡出，背板卡上浮接班） */
        private fun commitDeckCardSwitch(delta: Int) {
            if (cards.size <= 1) {
                springDeckBackToRest()
                return
            }
            val cap = capsule ?: return
            val content = capsuleContent ?: return
            val back = backCapsule ?: return
            val backContent = backSlot?.root
            val nextIdx = (activeCardIndex + delta + cards.size) % cards.size
            ensureBackPreviewCard(nextIdx)
            animatingDeckSwitch = true
            val hostGoal = targetHostWidthGoal(delta)
            val hostTo = resolveHostWidthPx(hostGoal)
            capsuleHostWidthGoal = hostGoal
            if (Math.abs(hostTo - capsuleHostWidthNow) > 1) {
                animateCapsuleHostWidthToGoal(hostGoal, 155L)
            } else {
                applyCapsuleHostWidthPx(hostTo, freezeBlur = false)
                releaseDeckBlurFreeze()
            }
            val slideDist = Math.max(cap.width * 0.58f, dpf(126f))
            val outX = if (delta > 0) -slideDist else slideDist
            back.animate().cancel()
            back.animate()
                .translationX(0f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(155L)
                .setInterpolator(easeInOut)
                .start()
            backContent?.animate()?.cancel()
            backContent?.animate()
                ?.alpha(1f)
                ?.setDuration(135L)
                ?.setInterpolator(easeOut)
                ?.start()
            content.animate().cancel()
            content.animate()
                .alpha(0f)
                .setDuration(125L)
                .setInterpolator(easeInOut)
                .start()
            cap.animate().cancel()
            cap.rotation = 0f
            cap.animate()
                .translationX(outX)
                .scaleX(0.9f)
                .scaleY(0.88f)
                .alpha(0f)
                .setDuration(155L)
                .setInterpolator(easeInOut)
                .withEndAction { finishOriginalDeckSwitch(nextIdx, cap, content, back, backContent) }
                .start()
        }

        private fun finishOriginalDeckSwitch(
            nextIdx: Int,
            oldCap: LiquidGlassCapsuleView,
            oldContent: LinearLayout,
            risingBack: LiquidGlassCapsuleView,
            risingContent: LinearLayout?
        ) {
            if (cards.isEmpty()) {
                oldCap.translationX = 0f
                oldCap.scaleX = 1f
                oldCap.scaleY = 1f
                oldCap.alpha = 1f
                oldContent.alpha = 1f
                risingBack.alpha = backRestAlpha
                risingContent?.alpha = backRestContentAlpha
                animatingDeckSwitch = false
                releaseDeckBlurFreeze()
                return
            }
            val oldHostWidthAnim = capsuleHostWidthAnim
            capsuleHostWidthAnim = null
            try { oldHostWidthAnim?.cancel() } catch (_: Throwable) {}
            val safeIdx = nextIdx.coerceIn(0, cards.size - 1)
            activeCardIndex = safeIdx
            pinnedCardId = cards[safeIdx].id
            if (notifPriorityUntil > 0L && cards[safeIdx].tier != CardTier.NORMAL) {
                notifPriorityUntil = 0L
                notifPriorityReturnId = null
                LockIslandHook.diag("notif: priority canceled by manual swipe -> ${cards[safeIdx].title}")
            }
            LockIslandHook.diag(
                "swipe: dual-glass role swap -> $safeIdx/${cards.size} tier=${cards[safeIdx].tier} pkg=${cards[safeIdx].pkg}"
            )
            swapDeckRoles()
            val curCard = cards[safeIdx]
            showingMusic = curCard.tier == CardTier.MUSIC && curCard.media != null
            activeMediaCtrl = if (showingMusic) curCard.media else null
            renderPageDots(cards.size, activeCardIndex)
            // 切卡完成：底层卡已升为主卡，立即按新主卡类型落定紧凑/全宽宿主宽度
            val settledGoal = frontHostWidthGoal()
            capsuleHostWidthGoal = settledGoal
            applyCapsuleHostWidthPx(resolveHostWidthPx(settledGoal), freezeBlur = false)
            releaseDeckBlurFreeze()

            val nextUp = if (cards.size > 1) cards[(activeCardIndex + 1) % cards.size] else null
            val curClock = isTimeDrivenPkg(curCard.notif?.sbn?.packageName) || isFlashlightCard(curCard)
            val nextClock = isTimeDrivenPkg(nextUp?.notif?.sbn?.packageName) || isFlashlightCard(nextUp)
            lastSignature = buildString {
                if (Island.isInMusicKeyguardMode()) append("mk|")
                append(activeCardIndex).append('/').append(cards.size).append('|')
                append(curCard.id).append('|').append(curCard.tier).append('|')
                append(curCard.title).append('|')
                if (!curClock) append(curCard.subtitle)
                navInfoForCard(curCard)?.let { append("|nav:").append(it.road).append('|').append(it.detail) }
                append('|')
                if (!Island.isInMusicKeyguardMode()) append(curCard.playing).append('|')
                append(curCard.secret)
                curCard.stackKeys?.let { append("|sk:").append(it.joinToString(",")) }
                if (nextUp != null) {
                    append("|next:").append(nextUp.id).append('|').append(nextUp.title).append('|')
                    if (!nextClock) append(nextUp.subtitle)
                    navInfoForCard(nextUp)?.let { append("|nnav:").append(it.road).append('|').append(it.detail) }
                    if (!Island.isInMusicKeyguardMode()) append('|').append(nextUp.playing)
                    nextUp.stackKeys?.let { append("|nsk:").append(it.joinToString(",")) }
                }
            }
            if (safeIdx != nextIdx) lastSignature = ""
            backPreviewIndex = -1
            backPreviewSig = ""

            // 新主胶囊（原背板）落回标准静止形态
            capsule?.let { front ->
                front.animate().cancel()
                front.translationX = 0f
                front.translationY = 0f
                front.rotation = 0f
                front.scaleX = 1f
                front.scaleY = 1f
                front.alpha = 1f
                front.skipBlurOnResize = false
            }
            capsuleContent?.let { frontContent ->
                frontContent.animate().cancel()
                frontContent.alpha = 1f
                frontContent.translationX = 0f
            }
            backCapsule?.skipBlurOnResize = false
            refreshDeckGlassBlur(force = true)

            val newBack = backCapsule
            val newBackContent = backSlot?.root
            if (newBack != null && cards.size > 1) {
                ensureBackPreviewCard(activeCardIndex + 1)
                newBack.animate().cancel()
                newBack.visibility = View.VISIBLE
                newBack.translationX = 0f
                newBack.translationY = dpf(10f)
                newBack.rotation = 0f
                newBack.scaleX = 0.87f
                newBack.scaleY = 0.87f
                newBack.alpha = 0f
                newBackContent?.animate()?.cancel()
                newBackContent?.alpha = currentBackRestContentAlpha()
                newBack.animate()
                    .translationY(backRestTy())
                    .scaleX(backRestScale)
                    .scaleY(backRestScale)
                    .alpha(backRestAlpha)
                    .setDuration(200L)
                    .setInterpolator(easeOut)
                    .withEndAction { animatingDeckSwitch = false }
                    .start()
            } else {
                animatingDeckSwitch = false
            }
        }

        private fun resetSingleArriveProps() {
            val cap = capsule
            if (cap != null) {
                cap.animate().cancel()
                cap.translationX = 0f
                cap.translationY = 0f
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
            }
            val slot = frontSlot
            if (slot != null) {
                slot.root.animate().cancel()
                slot.root.alpha = 1f
                slot.root.translationY = 0f
                slot.art.animate().cancel()
                slot.art.scaleX = 1f
                slot.art.scaleY = 1f
            }
        }

        private fun cancelSingleNotifArrive(reset: Boolean = true) {
            val a = singleNotifArriveAnim
            singleNotifArriveAnim = null
            singleNotifArriveDeadline = 0L
            if (a != null) {
                try { a.removeAllUpdateListeners() } catch (_: Throwable) {}
                try { a.removeAllListeners() } catch (_: Throwable) {}
                try { a.cancel() } catch (_: Throwable) {}
            }
            if (reset) resetSingleArriveProps()
        }

        /** v1.3.78 无其它胶囊时单应用新消息/同应用更新：上浮轻弹入场或轻微呼吸刷新，保持液态玻璃克制风格 */
        private fun playSingleNotificationArrive(full: Boolean) {
            if (cards.size != 1 || cards[0].tier != CardTier.NORMAL) {
                LockIslandHook.diag("notif: single arrive skip cards=${cards.size} tier=${cards.getOrNull(0)?.tier}")
                renderCurrentCard()
                return
            }
            val cap = capsule
            val slot = frontSlot
            if (cap == null || slot == null) {
                LockIslandHook.diag("notif: single arrive skip cap=${cap != null} slot=${slot != null}")
                renderCurrentCard()
                return
            }
            cancelSingleNotifArrive(reset = true)
            val content = slot.root
            val art = slot.art
            cap.animate().cancel()
            content.animate().cancel()
            art.animate().cancel()

            val title = cards[0].title
            val startTy = if (full) dpf(20f) else 0f
            val peakScale = if (full) 1.015f else 1.012f
            val startScale = if (full) 0.92f else 1f
            cap.translationX = 0f
            cap.rotation = 0f
            cap.translationY = startTy
            cap.scaleX = startScale
            cap.scaleY = startScale
            cap.alpha = if (full) 0f else 1f
            cap.setPullHighlight(0f)
            content.alpha = if (full) 0f else 0.35f
            content.translationY = if (full) dpf(6f) else dpf(4f)
            art.scaleX = if (full) 0.86f else 0.92f
            art.scaleY = if (full) 0.86f else 0.92f

            val duration = if (full) 380L else 190L
            val anim = ValueAnimator.ofFloat(0f, 1f)
            anim.duration = duration
            anim.addUpdateListener { va ->
                val q = (va.animatedValue as? Float ?: 1f).coerceIn(0f, 1f)
                if (full) {
                    val settleAt = 0.68f
                    if (q < settleAt) {
                        val t = q / settleAt
                        val e = 1f - (1f - t) * (1f - t) * (1f - t) // easeOutCubic
                        val sc = startScale + (peakScale - startScale) * e
                        cap.scaleX = sc
                        cap.scaleY = sc
                        cap.translationY = startTy * (1f - e) - dpf(2f) * e
                        cap.alpha = (t * 1.8f).coerceIn(0f, 1f)
                        val ct = ((t - 0.18f) / 0.82f).coerceIn(0f, 1f)
                        val ce = 1f - (1f - ct) * (1f - ct)
                        content.alpha = ce
                        content.translationY = dpf(6f) * (1f - ce)
                        val at = ((t - 0.08f) / 0.78f).coerceIn(0f, 1f)
                        if (at < 0.62f) {
                            val x = at / 0.62f
                            val ae = 1f - (1f - x) * (1f - x)
                            val asc = 0.86f + (1.06f - 0.86f) * ae
                            art.scaleX = asc
                            art.scaleY = asc
                        } else {
                            val x = (at - 0.62f) / 0.38f
                            val ae = x * x * (3f - 2f * x)
                            val asc = 1.06f + (1f - 1.06f) * ae
                            art.scaleX = asc
                            art.scaleY = asc
                        }
                    } else {
                        val t = (q - settleAt) / (1f - settleAt)
                        val e = t * t * (3f - 2f * t)
                        val sc = peakScale + (1f - peakScale) * e
                        cap.scaleX = sc
                        cap.scaleY = sc
                        cap.translationY = -dpf(2f) * (1f - e)
                        cap.alpha = 1f
                        content.alpha = 1f
                        content.translationY = 0f
                        art.scaleX = 1f
                        art.scaleY = 1f
                    }
                    // 液态玻璃边框一次很淡的高光脉冲
                    val rimP = if (q < 0.72f) Math.sin((q / 0.72f) * Math.PI).toFloat() else 0f
                    cap.setPullHighlight(rimP * 0.55f)
                } else {
                    // 同一胶囊内容更新：轻微呼吸 + 新文字/图标轻刷新，不整体重播入场
                    val breathe = Math.sin(q * Math.PI).toFloat()
                    val sc = 1f + 0.012f * breathe
                    cap.scaleX = sc
                    cap.scaleY = sc
                    cap.alpha = 1f
                    cap.translationY = 0f
                    val e = 1f - (1f - q) * (1f - q)
                    content.alpha = 0.35f + 0.65f * e
                    content.translationY = dpf(4f) * (1f - e)
                    val asc = if (q < 0.58f) {
                        val x = q / 0.58f
                        val ae = 1f - (1f - x) * (1f - x)
                        0.92f + (1.06f - 0.92f) * ae
                    } else {
                        val x = (q - 0.58f) / 0.42f
                        val ae = x * x * (3f - 2f * x)
                        1.06f + (1f - 1.06f) * ae
                    }
                    art.scaleX = asc
                    art.scaleY = asc
                    cap.setPullHighlight(0f)
                }
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (singleNotifArriveAnim !== animation) return
                    singleNotifArriveAnim = null
                    singleNotifArriveDeadline = 0L
                    resetSingleArriveProps()
                    LockIslandHook.diag("notif: single arrive settled full=$full title=$title")
                }
            })
            singleNotifArriveAnim = anim
            singleNotifArriveDeadline = android.os.SystemClock.elapsedRealtime() + duration + 160L
            LockIslandHook.diag("notif: single arrive anim full=$full duration=${duration}ms title=$title")
            anim.start()
        }

        /** v1.3.33 亮屏新消息到达：新卡从后景胶囊（原有向下偏移再额外下移）弹出并覆盖前景，落定为实时前景胶囊 */
        private fun playNewNotificationPop() {
            cancelSingleNotifArrive(reset = true)
            if (cards.size <= 1) {
                renderCurrentCard()
                return
            }
            val oldFront = capsule
            val oldFrontSlot = frontSlot
            val newFront = backCapsule
            val newFrontSlot = backSlot
            if (oldFront == null || oldFrontSlot == null || newFront == null || newFrontSlot == null) {
                renderCurrentCard()
                return
            }
            val card = cards[0]
            animatingDeckSwitch = true
            try {
                val oldPop = newNotifPopAnim
                newNotifPopAnim = null
                try { oldPop?.cancel() } catch (_: Throwable) {}
                oldFront.animate().cancel()
                newFront.animate().cancel()
                oldFrontSlot.root.animate().cancel()
                newFrontSlot.root.animate().cancel()

                // 先交换角色：backCapsule（原本在后）成为新主卡壳，旧主卡退居后景
                swapDeckRoles()
                activeCardIndex = 0
                pinnedCardId = card.id
                bindCardToSlot(newFrontSlot, card, 0, cards.size, isFront = true)
                renderPageDots(cards.size, activeCardIndex)
                refreshBracketVisibility()

                // 新主卡起始：后景静止位（scale 0.92 + 5dp 下偏）再额外下移 18dp，内容隐藏
                val extraDown = dpf(18f)
                val startTy = backRestTy() + extraDown
                newFront.visibility = View.VISIBLE
                newFront.translationX = 0f
                newFront.rotation = 0f
                newFront.translationY = startTy
                newFront.scaleX = backRestScale
                newFront.scaleY = backRestScale
                newFront.alpha = backRestAlpha
                newFront.setPullHighlight(0f)
                newFrontSlot.root.alpha = 0f

                // 旧主卡当前在前景静止位，随后被新卡覆盖并退成后景玻璃层
                oldFront.visibility = View.VISIBLE
                oldFront.translationX = 0f
                oldFront.rotation = 0f
                oldFront.translationY = 0f
                oldFront.scaleX = 1f
                oldFront.scaleY = 1f
                oldFront.alpha = 1f
                oldFrontSlot.root.alpha = 1f

                // 宿主宽度同步向新主卡过渡（例如秒表紧凑宽 -> 通知全宽）
                val goal = frontHostWidthGoal()
                capsuleHostWidthGoal = goal
                val toPx = resolveHostWidthPx(goal)
                if (Math.abs(toPx - capsuleHostWidthNow) > 1) {
                    animateCapsuleHostWidthToGoal(goal, 380L)
                } else {
                    applyCapsuleHostWidthPx(toPx, freezeBlur = false)
                    releaseDeckBlurFreeze()
                }

                val anim = ValueAnimator.ofFloat(0f, 1f)
                anim.duration = 480L
                anim.interpolator = OvershootInterpolator(0.55f)
                anim.addUpdateListener { va ->
                    val raw = va.animatedValue as Float
                    val q = raw.coerceIn(0f, 1f)
                    // 新主卡：从额外下偏位置弹性上浮并放大到前景全尺寸，内容随上升渐显
                    newFront.translationY = startTy * (1f - raw)
                    val ns = backRestScale + (1f - backRestScale) * raw
                    newFront.scaleX = ns
                    newFront.scaleY = ns
                    newFront.alpha = (backRestAlpha + (1f - backRestAlpha) * q).coerceIn(0f, 1f)
                    newFrontSlot.root.alpha = ((q - 0.08f) / 0.62f).coerceIn(0f, 1f)
                    // 旧主卡：缩小下移并淡为后景玻璃，内容渐隐
                    oldFront.translationY = backRestTy() * q
                    val os = 1f - (1f - backRestScale) * q
                    oldFront.scaleX = os
                    oldFront.scaleY = os
                    oldFront.alpha = (1f - (1f - backRestAlpha) * q).coerceIn(0f, 1f)
                    oldFrontSlot.root.alpha = (1f - q).coerceIn(0f, 1f)
                }
                anim.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (newNotifPopAnim !== animation) return
                        newNotifPopAnim = null
                        finishNewNotificationPop()
                    }
                })
                newNotifPopAnim = anim
                LockIslandHook.diag("notif: pop new message from back +${18}dp -> front idx=0/${cards.size} title=${card.title}")
                anim.start()
            } catch (t: Throwable) {
                newNotifPopAnim = null
                animatingDeckSwitch = false
                try { refreshDeckGlassBlur(force = true) } catch (_: Throwable) {}
                LockIslandHook.diag("notif: pop error ${t.message} -> fallback render")
                renderCurrentCard()
            }
        }

        private fun finishNewNotificationPop() {
            if (cards.isEmpty()) {
                animatingDeckSwitch = false
                return
            }
            val front = capsule
            val back = backCapsule
            val fSlot = frontSlot
            val bSlot = backSlot
            if (front == null || back == null || fSlot == null || bSlot == null) {
                animatingDeckSwitch = false
                renderCurrentCard()
                return
            }
            if (activeCardIndex >= cards.size) activeCardIndex = 0
            front.animate().cancel()
            front.translationX = 0f
            front.translationY = 0f
            front.rotation = 0f
            front.scaleX = 1f
            front.scaleY = 1f
            front.alpha = 1f
            front.setPullHighlight(0f)
            front.onPressEnd()
            fSlot.root.animate().cancel()
            fSlot.root.alpha = 1f
            fSlot.root.translationX = 0f

            back.animate().cancel()
            back.translationX = 0f
            back.translationY = backRestTy()
            back.rotation = 0f
            back.scaleX = backRestScale
            back.scaleY = backRestScale
            back.alpha = backRestAlpha
            bSlot.root.animate().cancel()
            bSlot.root.translationX = 0f

            // 后景重新绑定“下一张卡”，静止态保持内容隐藏（只留玻璃层）
            backPreviewIndex = -1
            backPreviewSig = ""
            if (cards.size > 1) ensureBackPreviewCard(activeCardIndex + 1)
            bSlot.root.alpha = currentBackRestContentAlpha()

            front.skipBlurOnResize = false
            back.skipBlurOnResize = false
            animatingDeckSwitch = false
            refreshDeckGlassBlur(force = true)
            refreshBracketVisibility()
            renderPageDots(cards.size, activeCardIndex)
            LockIslandHook.diag("notif: pop finished idx=${activeCardIndex}/${cards.size} title=${cards[activeCardIndex].title}")
        }

        /** v1.3.34 新通知单独展示 3 秒到期后，柔和收拢成「N 条通知」聚合胶囊 */
        private fun playNotificationMergeAnimation() {
            if (cards.isEmpty()) {
                renderCurrentCard()
                return
            }
            val cap = capsule
            val content = capsuleContent
            if (cap == null || content == null) {
                renderCurrentCard()
                return
            }
            val oldMerge = notifMergeAnim
            notifMergeAnim = null
            try { oldMerge?.cancel() } catch (_: Throwable) {}
            animatingDeckSwitch = true
            try {
                cap.animate().cancel()
                content.animate().cancel()
                backCapsule?.animate()?.cancel()
                backSlot?.root?.animate()?.cancel()
                backPreviewIndex = -1
                backPreviewSig = ""
                renderCurrentCard()
                backSlot?.root?.alpha = currentBackRestContentAlpha()
                backCapsule?.let { b ->
                    b.translationX = 0f
                    b.translationY = backRestTy()
                    b.rotation = 0f
                    b.scaleX = backRestScale
                    b.scaleY = backRestScale
                    b.alpha = backRestAlpha
                }
                cap.translationX = 0f
                cap.translationY = 0f
                cap.rotation = 0f
                cap.setPullHighlight(0f)
                val startScale = 0.94f
                cap.scaleX = startScale
                cap.scaleY = startScale
                cap.alpha = 0.55f
                content.alpha = 0.18f
                val anim = ValueAnimator.ofFloat(0f, 1f)
                anim.duration = 260L
                anim.interpolator = OvershootInterpolator(0.6f)
                anim.addUpdateListener { va ->
                    val raw = va.animatedValue as Float
                    val q = raw.coerceIn(0f, 1f)
                    val sc = startScale + (1f - startScale) * raw
                    cap.scaleX = sc
                    cap.scaleY = sc
                    cap.alpha = (0.55f + 0.45f * q).coerceIn(0f, 1f)
                    content.alpha = (0.18f + 0.82f * q).coerceIn(0f, 1f)
                }
                anim.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (notifMergeAnim !== animation) return
                        notifMergeAnim = null
                        finishNotificationMergeAnimation()
                    }
                })
                notifMergeAnim = anim
                LockIslandHook.diag("notif: merge-in aggregate cards=${cards.size} title=${cards.getOrNull(activeCardIndex)?.title}")
                anim.start()
            } catch (t: Throwable) {
                notifMergeAnim = null
                animatingDeckSwitch = false
                try { refreshDeckGlassBlur(force = true) } catch (_: Throwable) {}
                LockIslandHook.diag("notif: merge anim error ${t.message} -> fallback")
                renderCurrentCard()
            }
        }

        private fun finishNotificationMergeAnimation() {
            val cap = capsule
            val content = capsuleContent
            if (cap != null) {
                cap.animate().cancel()
                cap.translationX = 0f
                cap.translationY = 0f
                cap.rotation = 0f
                cap.scaleX = 1f
                cap.scaleY = 1f
                cap.alpha = 1f
                cap.setPullHighlight(0f)
                cap.onPressEnd()
            }
            if (content != null) {
                content.animate().cancel()
                content.alpha = 1f
                content.translationX = 0f
            }
            backCapsule?.let { b ->
                b.animate().cancel()
                b.translationX = 0f
                b.translationY = backRestTy()
                b.rotation = 0f
                b.scaleX = backRestScale
                b.scaleY = backRestScale
                b.alpha = backRestAlpha
            }
            backSlot?.root?.let { bc ->
                bc.animate().cancel()
                bc.translationX = 0f
                bc.alpha = currentBackRestContentAlpha()
            }
            animatingDeckSwitch = false
            refreshDeckGlassBlur(force = true)
            refreshBracketVisibility()
            renderPageDots(cards.size, activeCardIndex)
            LockIslandHook.diag("notif: merge finished idx=$activeCardIndex/${cards.size} title=${cards.getOrNull(activeCardIndex)?.title}")
        }

        /** v1.3.36 临时置顶 3 秒到期：通知前景胶囊下沉淡出为后景玻璃，原可展开前景卡从后景回升接管 */
        private fun playNotificationHideToCard(targetIdx: Int) {
            if (cards.isEmpty()) {
                renderCurrentCard()
                return
            }
            val safeIdx = ((targetIdx % cards.size) + cards.size) % cards.size
            val target = cards[safeIdx]
            if (cards.size <= 1) {
                renderCurrentCard()
                return
            }
            val oldFront = capsule
            val oldFrontSlot = frontSlot
            val newFront = backCapsule
            val newFrontSlot = backSlot
            if (oldFront == null || oldFrontSlot == null || newFront == null || newFrontSlot == null) {
                renderCurrentCard()
                return
            }
            animatingDeckSwitch = true
            try {
                val oldHide = notifHideAnim
                notifHideAnim = null
                try { oldHide?.cancel() } catch (_: Throwable) {}
                oldFront.animate().cancel()
                newFront.animate().cancel()
                oldFrontSlot.root.animate().cancel()
                newFrontSlot.root.animate().cancel()

                // 后景玻璃壳升为新主卡壳，原通知前景退居后景并逐渐下沉淡出
                swapDeckRoles()
                activeCardIndex = safeIdx
                pinnedCardId = target.id
                bindCardToSlot(newFrontSlot, target, safeIdx, cards.size, isFront = true)
                renderPageDots(cards.size, safeIdx)
                refreshBracketVisibility()

                val startTy = backRestTy()
                newFront.visibility = View.VISIBLE
                newFront.translationX = 0f
                newFront.rotation = 0f
                newFront.translationY = startTy
                newFront.scaleX = backRestScale
                newFront.scaleY = backRestScale
                newFront.alpha = backRestAlpha
                newFront.setPullHighlight(0f)
                newFrontSlot.root.alpha = 0f

                oldFront.visibility = View.VISIBLE
                oldFront.translationX = 0f
                oldFront.rotation = 0f
                oldFront.translationY = 0f
                oldFront.scaleX = 1f
                oldFront.scaleY = 1f
                oldFront.alpha = 1f
                oldFrontSlot.root.alpha = 1f

                val goal = frontHostWidthGoal()
                capsuleHostWidthGoal = goal
                val toPx = resolveHostWidthPx(goal)
                if (Math.abs(toPx - capsuleHostWidthNow) > 1) {
                    animateCapsuleHostWidthToGoal(goal, 380L)
                } else {
                    applyCapsuleHostWidthPx(toPx, freezeBlur = false)
                    releaseDeckBlurFreeze()
                }

                val anim = ValueAnimator.ofFloat(0f, 1f)
                anim.duration = 420L
                anim.interpolator = PathInterpolator(0.2f, 0.82f, 0.28f, 1f)
                anim.addUpdateListener { va ->
                    val q = (va.animatedValue as Float).coerceIn(0f, 1f)
                    // 原前景卡（后景壳）：从前景全尺寸缩小下沉、玻璃淡为后景、通知内容渐隐
                    oldFront.translationY = backRestTy() * q
                    val os = 1f - (1f - backRestScale) * q
                    oldFront.scaleX = os
                    oldFront.scaleY = os
                    oldFront.alpha = (1f - (1f - backRestAlpha) * q).coerceIn(0f, 1f)
                    oldFrontSlot.root.alpha = (1f - q * 1.12f).coerceIn(0f, 1f)
                    // 原前景可展开卡：从后景静止位回升放大到前景，内容随后渐显
                    newFront.translationY = startTy * (1f - q)
                    val ns = backRestScale + (1f - backRestScale) * q
                    newFront.scaleX = ns
                    newFront.scaleY = ns
                    newFront.alpha = (backRestAlpha + (1f - backRestAlpha) * q).coerceIn(0f, 1f)
                    newFrontSlot.root.alpha = ((q - 0.04f) / 0.58f).coerceIn(0f, 1f)
                }
                anim.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (notifHideAnim !== animation) return
                        notifHideAnim = null
                        finishNotificationHideToCard()
                    }
                })
                notifHideAnim = anim
                LockIslandHook.diag("notif: hide 3s -> reveal idx=$safeIdx/${cards.size} title=${target.title} tier=${target.tier}")
                anim.start()
            } catch (t: Throwable) {
                notifHideAnim = null
                animatingDeckSwitch = false
                try { refreshDeckGlassBlur(force = true) } catch (_: Throwable) {}
                LockIslandHook.diag("notif: hide error ${t.message} -> fallback render")
                renderCurrentCard()
            }
        }

        private fun finishNotificationHideToCard() {
            if (cards.isEmpty()) {
                animatingDeckSwitch = false
                return
            }
            val front = capsule
            val back = backCapsule
            val fSlot = frontSlot
            val bSlot = backSlot
            if (front == null || back == null || fSlot == null || bSlot == null) {
                animatingDeckSwitch = false
                renderCurrentCard()
                return
            }
            if (activeCardIndex >= cards.size) activeCardIndex = 0
            front.animate().cancel()
            front.translationX = 0f
            front.translationY = 0f
            front.rotation = 0f
            front.scaleX = 1f
            front.scaleY = 1f
            front.alpha = 1f
            front.setPullHighlight(0f)
            front.onPressEnd()
            fSlot.root.animate().cancel()
            fSlot.root.alpha = 1f
            fSlot.root.translationX = 0f

            back.animate().cancel()
            back.translationX = 0f
            back.translationY = backRestTy()
            back.rotation = 0f
            back.scaleX = backRestScale
            back.scaleY = backRestScale
            back.alpha = backRestAlpha
            bSlot.root.animate().cancel()
            bSlot.root.translationX = 0f

            backPreviewIndex = -1
            backPreviewSig = ""
            if (cards.size > 1) {
                back.visibility = View.VISIBLE
                ensureBackPreviewCard(activeCardIndex + 1)
            } else {
                back.visibility = View.GONE
            }
            bSlot.root.alpha = currentBackRestContentAlpha()

            front.skipBlurOnResize = false
            back.skipBlurOnResize = false
            animatingDeckSwitch = false
            refreshDeckGlassBlur(force = true)
            refreshBracketVisibility()
            renderPageDots(cards.size, activeCardIndex)
            LockIslandHook.diag("notif: hide finished idx=${activeCardIndex}/${cards.size} title=${cards[activeCardIndex].title}")
        }

        private fun dispatchCancelToRoot(r: FrameLayout, ev: MotionEvent) {
            val cancelEv = MotionEvent.obtain(ev)
            try {
                cancelEv.action = MotionEvent.ACTION_CANCEL
                r.getLocationOnScreen(tmpLoc)
                cancelEv.setLocation(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                r.dispatchTouchEvent(cancelEv)
            } finally {
                cancelEv.recycle()
            }
        }

        private fun currentKeyguardNtfStateRaw(): Int = try {
            val algo = stackAlgoRef?.get() ?: return -1
            val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return -1
            XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
        } catch (_: Throwable) { -1 }

        private fun isKeyguardListAtTop(): Boolean = try {
            val algo = stackAlgoRef?.get() ?: return false
            val amb = XposedHelpers.getObjectField(algo, "mAmbientState")
            val scrollY = if (amb != null) XposedHelpers.getIntField(amb, "mScrollY") else 0
            scrollY <= 0
        } catch (_: Throwable) { false }

        /** v1.3.76 下拉过程由模块接管：给 stack 轻微跟手位移反馈，避免系统在原厂折叠算法里留下子卡片 transform 导致下次展开错位 */
        private fun applySwipeDownPull(dyPx: Float) {
            if (stackAnim != null) cancelStackAnimator()
            val p = ((dyPx - dpf(16f)) / dpf(220f)).coerceIn(0f, 1f)
            if (!stackSwipePullActive) {
                stackSwipePullActive = true
                stack.animate().cancel()
            }
            stack.alpha = 1f - 0.28f * p
            stack.translationY = dpf(26f) * p
            stack.scaleX = 1f
            stack.scaleY = 1f
        }

        private fun cancelSwipeDownPull() {
            stackSwipePullActive = false
            if (!expanded || animatingCollapse) return
            stack.animate().cancel()
            stack.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(140L)
                .setInterpolator(easeOut)
                .start()
        }

        fun observeExpandedStackTouch(ev: MotionEvent): Boolean {
            if (!expanded || !cachedCfg.enabled || !cachedCfg.hideOriginal || !isNormalKeyguardLocked() ||
                animatingCollapse || isShadeOverlayOpen()
            ) {
                stackSwipeTracking = false
                stackSwipeConsuming = false
                stackSwipePullActive = false
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stackSwipeTracking = true
                    stackSwipeConsuming = false
                    stackSwipePullActive = false
                    stackSwipeDownY = ev.rawY
                    stackSwipeDownX = ev.rawX
                    stackSwipeDownAt = ev.eventTime
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!stackSwipeTracking) return false
                    val dy = ev.rawY - stackSwipeDownY
                    val dx = Math.abs(ev.rawX - stackSwipeDownX)
                    if (!stackSwipeConsuming) {
                        val st = currentKeyguardNtfStateRaw()
                        if (dy > dpf(16f) && dy > dx * 1.2f && st == 1 && isKeyguardListAtTop()) {
                            stackSwipeConsuming = true
                            LockIslandHook.diag("fold: consume downward drag state=$st dy=$dy dx=$dx")
                        }
                    }
                    if (stackSwipeConsuming) {
                        applySwipeDownPull(dy)
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_CANCEL -> {
                    val consuming = stackSwipeConsuming
                    stackSwipeTracking = false
                    stackSwipeConsuming = false
                    if (consuming) {
                        cancelSwipeDownPull()
                        return true
                    }
                    stackSwipePullActive = false
                    return false
                }
                MotionEvent.ACTION_UP -> {
                    if (!stackSwipeTracking) return false
                    val consuming = stackSwipeConsuming
                    stackSwipeTracking = false
                    stackSwipeConsuming = false
                    val dy = ev.rawY - stackSwipeDownY
                    val dx = Math.abs(ev.rawX - stackSwipeDownX)
                    val dt = (ev.eventTime - stackSwipeDownAt).coerceAtLeast(1L)
                    val st = currentKeyguardNtfStateRaw()
                    val allowCollapse = st == 3 || (st == 1 && isKeyguardListAtTop())
                    if ((consuming || allowCollapse) && dy >= dpf(56f) && dy > dx * 1.15f) {
                        LockIslandHook.diag("fold: window swipe-down fallback (state=$st dy=$dy dx=$dx dt=$dt consuming=$consuming) -> collapse to island")
                        stackSwipePullActive = false
                        onNativeSwipeDownFoldToIsland()
                        return consuming
                    }
                    if (consuming) {
                        cancelSwipeDownPull()
                        return true
                    }
                    stackSwipePullActive = false
                    return false
                }
            }
            return false
        }

        fun dispatchTouchIfHit(host: View, ev: MotionEvent): Boolean {
            // v1.6.12 密码/指纹页显示时优先把全部触摸交还系统锁屏，绝不由展开卡片消费
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && !liveBouncerGuard && liveWindowOpen && isNormalKeyguardLocked()) {
                try {
                    if (isKeyguardBouncerShowing()) {
                        liveBouncerGuard = true
                        handler.post { try { if (liveWindowOpen) closeLiveWindow() } catch (_: Throwable) {} }
                        return false
                    }
                } catch (_: Throwable) {}
            }
            if (liveBouncerGuard) return false
            if (liveForwardToSystem) {
                // v1.3.10 上滑完全由系统原生手势接管（DOWN 起未拦截）：卡片跟随系统位移/淡出，松手后继续跟随系统回弹/解锁动画
                val a = ev.actionMasked
                syncLiveCardWithSystemFade(ev)
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    liveForwardToSystem = false
                    livePassiveTouch = false
                    liveSliderTouch = false
                    liveSliderDragging = false
                    liveOwnsTouch = false
                    try { liveDownEvent?.recycle() } catch (_: Throwable) {}
                    liveDownEvent = null
                    if (liveWindowOpen) startLiveSystemFollow()
                }
                return false
            }
            if (liveWindowOpen || animatingLive) {
                if (handleLiveTouch(ev, host)) return true
                if (livePassiveTouch) {
                    if (liveForwardToSystem) syncLiveCardWithSystemFade(ev)
                    return false
                }
            }
            val r = root ?: return false
            if (!r.isAttachedToWindow) {
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }
            var p: View? = r
            var belongs = false
            while (p != null) {
                if (p === host) { belongs = true; break }
                p = p.parent as? View
            }
            if (!belongs) return false

            val action = ev.actionMasked

            if (expanded) {
                // 展开态不再响应点击空白处收起（避免误触），仅由锁屏通知下滑手势触发收起回锁屏岛
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }

            if (!isEffectivelyVisible(capsule)) {
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                return false
            }

            val cap = capsule ?: return false

            if (action == MotionEvent.ACTION_DOWN) {
                islandOwnsTouch = !animatingDeckSwitch && isPointInView(cap, ev.rawX, ev.rawY, dp(6))
                swipingCard = false
                pullingExpand = false
                swipeDetentFired = false
                pullDetentFired = false
                if (islandOwnsTouch) {
                    capsuleDownX = ev.rawX
                    capsuleDownY = ev.rawY
                    // 触发按压微缩 + 触点液态玻璃柔光（落在图标/封面区则绽放取色氛围光）
                    cap.getLocationOnScreen(tmpLoc)
                    val localX = ev.rawX - tmpLoc[0]
                    val localY = ev.rawY - tmpLoc[1]
                    val onIcon = isPointInView(artWrap, ev.rawX, ev.rawY, dp(6))
                    cap.onPressDown(localX, localY, onIcon)
                    cap.animate().cancel()
                    cap.animate()
                        .scaleX(0.96f)
                        .scaleY(0.96f)
                        .setDuration(110L)
                        .setInterpolator(easeOut)
                        .start()
                }
            }
            if (!islandOwnsTouch) return false

            if (action == MotionEvent.ACTION_MOVE) {
                val dx = ev.rawX - capsuleDownX
                val dy = ev.rawY - capsuleDownY
                if (!swipingCard && !pullingExpand) {
                    cap.getLocationOnScreen(tmpLoc)
                    cap.onPressMove(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        swipingCard = true
                        cap.onPressEnd()
                        dispatchCancelToRoot(r, ev)
                    } else if (dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                        pullingExpand = true
                        refreshBracketVisibility()
                        cap.onPressEnd()
                        dispatchCancelToRoot(r, ev)
                    }
                }
                if (swipingCard) {
                    applyHorizontalJellyDrag(dx)
                    return true
                }
                if (pullingExpand) {
                    applyVerticalPullExpand(dy)
                    return true
                }
            }

            if ((swipingCard || pullingExpand) && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                val dx = ev.rawX - capsuleDownX
                val dy = ev.rawY - capsuleDownY
                val wasSwiping = swipingCard
                val wasPulling = pullingExpand
                swipingCard = false
                pullingExpand = false
                if (wasPulling) refreshBracketVisibility()
                islandOwnsTouch = false
                cap.onPressEnd()

                if (wasSwiping) {
                    if (action == MotionEvent.ACTION_UP && cards.size > 1 && Math.abs(dx) >= dp(28)) {
                        if (!swipeDetentFired) haptic(HapticFeedbackConstants.CLOCK_TICK)
                        commitDeckCardSwitch(if (dx < 0) 1 else -1)
                    } else {
                        springDeckBackToRest()
                    }
                } else if (wasPulling) {
                    if (action == MotionEvent.ACTION_UP && -dy >= dp(32)) {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        LockIslandHook.diag("pull: capsule pulled up -> expand native notifications")
                        animateExpandToNative()
                    } else {
                        springDeckBackToRest()
                    }
                }
                return true
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                cap.onPressEnd()
                cap.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(jellyBounce)
                    .start()
            }

            val copy = MotionEvent.obtain(ev)
            try {
                r.getLocationOnScreen(tmpLoc)
                copy.setLocation(ev.rawX - tmpLoc[0], ev.rawY - tmpLoc[1])
                r.dispatchTouchEvent(copy)
            } finally {
                copy.recycle()
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    islandOwnsTouch = false
                    swipingCard = false
                    pullingExpand = false
                }
            }
            return true
        }

        private fun dumpStackAlgoFields(tag: String) {
            try {
                val algo = stackAlgoRef?.get() ?: return
                val stateObj = XposedHelpers.getObjectField(algo, "mHwAlgorithmState") ?: return
                val sb = StringBuilder()
                for (f in stateObj.javaClass.declaredFields) {
                    val name = f.name
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    if (name.contains("Context") || name.contains("Listener") || name.contains("Callback")) continue
                    try {
                        f.isAccessible = true
                        val v = f.get(stateObj)
                        if (v is Number || v is Boolean) sb.append("$name=$v ")
                    } catch (_: Throwable) {}
                }
                val st = XposedHelpers.getIntField(stateObj, "mKeyguardNtfState")
                val geo = StringBuilder()
                try {
                    val hw = XposedHelpers.getObjectField(algo, "mHwStackScrollLayout") as? View
                    if (hw != null) {
                        geo.append("hw[top=${hw.top} bottom=${hw.bottom} h=${hw.height} scrollY=${hw.scrollY} ty=${hw.translationY}] ")
                        if (hw is ViewGroup) {
                            for (i in 0 until minOf(hw.childCount, 6)) {
                                val c = hw.getChildAt(i)
                                geo.append("c$i[${c.javaClass.simpleName} top=${c.top} bottom=${c.bottom} ty=${c.translationY} sy=${c.scaleY} a=${c.alpha} v=${c.visibility}] ")
                            }
                        }
                    }
                    geo.append("stack[top=${stack.top} bottom=${stack.bottom} ty=${stack.translationY} a=${stack.alpha}] ")
                    val amb = XposedHelpers.getObjectField(algo, "mAmbientState")
                    if (amb != null) {
                        for (f in amb.javaClass.declaredFields) {
                            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                            val n = f.name
                            if (n == "mScrollY" || n.contains("Stack") || n.contains("Ntf") || n.contains("Scrim") || n == "mFraction") {
                                try {
                                    f.isAccessible = true
                                    val v = f.get(amb)
                                    if (v is Number || v is Boolean) geo.append("amb.$n=$v ")
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                } catch (_: Throwable) {}
                LockIslandHook.diag("stackdump $tag state=$st $sb| $geo")
            } catch (t: Throwable) {
                LockIslandHook.diag("stackdump failed: ${t.message}")
            }
        }

        private fun animateExpandToNative() {
            val fromMusicKeyguard = Island.isInMusicKeyguardMode()
            expanded = true
            pullingExpand = false
            refreshBracketVisibility()
            shouldHideStack = false
            animatingCollapse = false
            cancelStackAnimator()
            resetCapsuleOuterForExpand()
            val r = root
            val host = capsuleHost
            if (host != null && r != null && r.visibility == View.VISIBLE) {
                animatingCapsule = true
                capsuleAnimDeadline = android.os.SystemClock.elapsedRealtime() + 150L + 160L
                host.animate().cancel()
                host.animate()
                    .alpha(0f)
                    .scaleX(1.06f)
                    .scaleY(0.94f)
                    .translationY(-dpf(16f))
                    .setDuration(150L)
                    .setInterpolator(easeInOut)
                    .withEndAction {
                        animatingCapsule = false
                        capsuleAnimDeadline = 0L
                        if (expanded) {
                            host.visibility = View.GONE
                            r.visibility = View.GONE
                        }
                        host.alpha = 1f
                        host.scaleX = 1f
                        host.scaleY = 1f
                        host.translationY = 0f
                    }
                    .start()
            } else {
                r?.visibility = View.GONE
                host?.visibility = View.GONE
            }

            if (fromMusicKeyguard) {
                // 在音乐锁屏中点击底部胶囊：直接退出音乐锁屏并保持展开原生通知列表
                expandAfterMusicKeyguardExit = true
                weHidStack = false
                stack.visibility = View.VISIBLE
                resetStackAnimProps()
                Island.unfoldKeyguardStackIfNeeded(preferList = true)
                if (!Island.exitNativeMusicKeyguard()) {
                    expandAfterMusicKeyguardExit = false
                }
                updateClockAvoidanceState(false, animate = true)
                lastSignature = ""
                LockIslandHook.diag("anim: musicKeyguard island tap -> exit MusicKeyguard & expand native stack")
                return
            }

            // v1.3.75 先清掉上一次手势残留的拖拽进度/滚动偏移并强制列表态，等系统完成一帧列表布局后再淡入
            Island.resetStackAlgoDragProgress()
            Island.unfoldKeyguardStackIfNeeded(preferList = true)
            val hasCapsuleExit = host != null && r != null && r.visibility == View.VISIBLE && host.visibility == View.VISIBLE
            val delayMs = if (hasCapsuleExit) 110L else 36L
            handler.postDelayed({
                if (!expanded || animatingCollapse) return@postDelayed
                Island.unfoldKeyguardStackIfNeeded(preferList = true)
                startStackExpandAnim()
                dumpStackAlgoFields("expand+450")
            }, delayMs)

            updateClockAvoidanceState(false, animate = true)
            lastSignature = ""
            LockIslandHook.diag("anim: expand -> native stack")
        }

        private fun animateCollapseToIsland(resetAlgoProgressAfter: Boolean = false) {
            expanded = false
            shouldHideStack = cachedCfg.hideOriginal

            if (shouldHideStack && stack.visibility == View.VISIBLE) {
                startStackCollapseAnim(resetAlgoProgressAfter)
            } else if (resetAlgoProgressAfter) {
                Island.resetStackAlgoDragProgress()
            }

            updateClockAvoidanceState(shouldHideStack, animate = true)
            animateCapsuleIn(fromOffsetY = -dpf(16f), durationMs = 240L)
            lastSignature = ""
            tick()
            LockIslandHook.diag("anim: collapse -> island")
        }

        private fun animateCapsuleIn(fromOffsetY: Float, durationMs: Long) {
            val r = root ?: return
            val host = capsuleHost ?: return
            r.visibility = View.VISIBLE
            host.visibility = View.VISIBLE
            resetDeckRestState()
            animatingCapsule = true
            capsuleAnimDeadline = android.os.SystemClock.elapsedRealtime() + durationMs + 160L
            host.animate().cancel()
            host.alpha = 0f
            host.scaleX = 1.04f
            host.scaleY = 0.92f
            host.translationY = fromOffsetY
            host.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(durationMs)
                .setInterpolator(easeOut)
                .withEndAction {
                    animatingCapsule = false
                    capsuleAnimDeadline = 0L
                    // v1.3.71 结束只归位 host 自身，不再调用 resetDeckRestState 取消外壳余振或打断回弹
                    host.alpha = 1f
                    host.scaleX = 1f
                    host.scaleY = 1f
                    host.translationY = 0f
                }
                .start()
        }

        private fun updateClockAvoidanceState(suppress: Boolean, animate: Boolean) {
            if (lastClockSuppressed != suppress) {
                lastClockSuppressed = suppress
                Island.pushClockTop(suppress, animate)
            }
        }

        fun onEnteringMusicKeyguard() {
            runOnMainSyncOrPost {
                // v1.3.13 收起形变与原生媒体页过渡并行时，不要清理正在收缩的卡片状态，等 close 收尾自己交接
                if (liveEnteringMusicOnClose && animatingLive) {
                    LockIslandHook.diag("live: entering music keyguard parallel with close morph (defer reset)")
                    return@runOnMainSyncOrPost
                }
                // v1.2.7 全屏页常驻展开：系统在熄屏/亮屏时切到音乐锁屏，也不退出当前实况页
                if (liveWindowOpen && liveStickyOpen) {
                    LockIslandHook.diag("live: keep sticky page on entering music keyguard screenOn=$screenInteractive")
                    handler.postDelayed({
                        if (liveWindowOpen && liveStickyOpen && screenInteractive) {
                            if (Island.isInMusicKeyguardMode()) {
                                Island.exitNativeMusicKeyguard()
                            }
                            positionLiveCard()
                            liveRoot?.visibility = View.VISIBLE
                            setPageSystemClockHidden(true)
                            tickSafe()
                        }
                    }, 220L)
                    return@runOnMainSyncOrPost
                }
                shouldHideStack = false
                expanded = false
                expandAfterMusicKeyguardExit = false
                animatingCollapse = false
                animatingCapsule = false
                islandOwnsTouch = false
                swipingCard = false
                pullingExpand = false
                pinnedCardId = null
                activeCardIndex = 0
                dismissLiveWindowState()
                resetCapsuleAnimProps()
                resetStackAnimProps()
                restoreStackIfWeHid()
                lastClockSuppressed = false
                lastSignature = ""
                // v1.3.23 不再在媒体锁屏过渡中途（360ms 延迟）对时钟做任何 scale/translation 动画：
                // 系统正在用 ViewPropertyAnimator 对同一个 TimeMinuteWidget / 新媒体时钟做原生过渡，
                // 模块此时 animate().cancel() 会直接打断系统动画，导致时间/日期停在半程缩放被裁切的中间态约 0.9s。
                // 普通锁屏的紧凑缩放已在发起 enterNativeMusicKeyguard() 之前瞬时清零，这里只交给系统原生过渡。
                // 音乐锁屏下主动切入 NUMBER(2) 折叠态：仅留音乐播放器卡，所有非音乐通知（睡眠/微信/外卖等）统一收进底部锁屏岛
                root?.visibility = View.GONE
                refreshDeckGlassBlur()
                Island.collapseStackForMusicKeyguard()
                Island.resetStackAlgoDragProgress()
                handler.postDelayed({
                    Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
                    applyAdaptiveAppearance()
                    refreshDeckGlassBlur()
                    Island.collapseStackForMusicKeyguard()
                    Island.resetStackAlgoDragProgress()
                    tick()
                }, 120L)
            }
        }

        fun onExitingMusicKeyguardImmediate() {
            runOnMainSyncOrPost {
                restoreNativeMusicPage(animate = false)
                if (expandAfterMusicKeyguardExit) {
                    expanded = true
                    shouldHideStack = false
                    animatingCollapse = false
                    weHidStack = false
                    resetStackAnimProps()
                    stack.visibility = View.VISIBLE
                    root?.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                    lastClockSuppressed = false
                    Island.unfoldKeyguardStackIfNeeded(preferList = true)
                    return@runOnMainSyncOrPost
                }
                if (LockIslandHook.statusBarState == 1 && cachedCfg.enabled && cachedCfg.hideOriginal &&
                    !isShadeOverlayOpen()
                ) {
                    expanded = false
                    shouldHideStack = true
                    animatingCollapse = false
                    resetStackAnimProps()
                    if (stack.visibility == View.VISIBLE) {
                        hideStackKeepRows()
                    }
                    lastClockSuppressed = true
                }
                refreshDeckGlassBlur()
                handler.postDelayed({ maybeRestoreClockIdle("exiting-music") }, 260L)
            }
        }

        fun onExitedMusicKeyguard() {
            runOnMainSyncOrPost {
                restoreNativeMusicPage(animate = false)
                if (!isNormalKeyguardLocked() || !cachedCfg.enabled) {
                    expandAfterMusicKeyguardExit = false
                    return@runOnMainSyncOrPost
                }
                if (expandAfterMusicKeyguardExit) {
                    expandAfterMusicKeyguardExit = false
                    expanded = true
                    shouldHideStack = false
                    weHidStack = false
                    stack.visibility = View.VISIBLE
                    resetStackAnimProps()
                    root?.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                    Island.unfoldKeyguardStackIfNeeded(preferList = true)
                    updateClockAvoidanceState(false, animate = true)
                    lastSignature = ""
                    tick()
                    return@runOnMainSyncOrPost
                }
                expanded = false
                pinnedCardId = null
                activeCardIndex = 0
                shouldHideStack = cachedCfg.hideOriginal
                if (shouldHideStack && stack.visibility == View.VISIBLE) {
                    hideStackKeepRows()
                }
                Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
                applyAdaptiveAppearance()
                refreshDeckGlassBlur()
                lastSignature = ""
                tick()
                handler.postDelayed({ maybeRestoreClockIdle("exited-music") }, 260L)
                if (root?.visibility == View.VISIBLE) {
                    animateCapsuleIn(fromOffsetY = -dpf(12f), durationMs = 240L)
                }
            }
        }

        private fun getOverlaySiblings(): List<View> {
            overlaySiblings?.let { return it }
            val parent = stack.parent as? ViewGroup ?: return emptyList()
            val found = mutableListOf<View>()
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                if (child.javaClass.name in OVERLAY_SIBLING_CLASSES) {
                    found.add(child)
                }
            }
            if (found.isNotEmpty()) overlaySiblings = found
            return found
        }

        private fun isShadeOverlayOpen(): Boolean {
            val siblings = getOverlaySiblings()
            for (v in siblings) {
                if (v.visibility == View.VISIBLE && v.alpha > 0.01f) return true
            }
            return false
        }

        fun onStateEntering(state: Int) {
            try { immersiveNavi?.onKeyguardState(state == 1) } catch (_: Throwable) {}
            try {
                if (state == 1) {
                    // v1.2.7 熄屏/亮屏后重新进入 KEYGUARD 状态：保持全屏实况页展开，不做退出/重置
                    if (liveWindowOpen && liveStickyOpen && cachedCfg.liveWindowEnabled) {
                        expanded = false
                        animatingCollapse = false
                        expandAfterMusicKeyguardExit = false
                        shouldHideStack = true
                        if (stack.visibility == View.VISIBLE) {
                            hideStackKeepRows()
                        }
                        updateClockAvoidanceState(false, animate = false)
                        // v1.3.0 内联大卡：亮屏锁屏才显示并缩小原生时钟；AOD/熄屏期间交由系统 AOD，卡片隐藏但状态保留
                        if (screenInteractive) {
                            positionLiveCard()
                            liveRoot?.visibility = View.VISIBLE
                            setPageSystemClockHidden(true)
                        } else {
                            liveRoot?.visibility = View.INVISIBLE
                            setPageSystemClockHidden(false)
                        }
                        liveLastScreenOnAt = SystemClock.elapsedRealtime()
                        LockIslandHook.diag("live: keep sticky page on state=1 screenOn=$screenInteractive")
                        handler.postDelayed({
                            if (liveWindowOpen && liveStickyOpen && screenInteractive) {
                                positionLiveCard()
                                liveRoot?.visibility = View.VISIBLE
                                setPageSystemClockHidden(true)
                                tickSafe()
                            }
                        }, 120L)
                        return
                    }
                    expanded = false
                    expandAfterMusicKeyguardExit = false
                    animatingCollapse = false
                    pinnedCardId = null
                    activeCardIndex = 0
                    // 已预热的导航卡只是停靠在屏幕外等待展开，状态重新进入 KEYGUARD 时不要拆掉它重建
                    if (!livePreloadParked) dismissLiveWindowState()
                    if (cachedCfg.enabled && cachedCfg.hideOriginal && !isShadeOverlayOpen() &&
                        !Island.isInMusicKeyguardMode()
                    ) {
                        shouldHideStack = true
                        resetStackAnimProps()
                        if (stack.visibility == View.VISIBLE) {
                            hideStackKeepRows()
                        }
                    }
                } else {
                    // 锁屏解锁完成：若之前点过「打开导航」并拉起过 bouncer，现在把地图 App 拉到前台
                    try { launchPendingNavIfUnlocked() } catch (_: Throwable) {}
                    // v1.2.7 用户要求：熄屏/亮屏/解锁都不退出全屏页，下次亮屏或解锁后仍保持展开。
                    // 解锁到非锁屏态时先还原原生界面并隐藏自绘页，sticky 状态保留；再次锁屏立即恢复。
                    if (liveWindowOpen && liveStickyOpen) {
                        hideLiveStickyForUnlock("state=$state screenOn=$screenInteractive")
                        return
                    }
                    shouldHideStack = false
                    runOnMainSyncOrPost { exitIslandImmediate() }
                }
            } catch (_: Throwable) {}
        }

        // ===================== 锁屏沉浸实况窗（Live View 锁屏版） =====================
        /** v1.2.7 解锁/离开锁屏时保留展开状态：还原原生界面，隐藏自绘页；下次锁屏继续展开 */
        private fun hideLiveStickyForUnlock(reason: String) {
            try {
                restoreNativeMusicPage(animate = false)
                setPageSystemClockHidden(false)
                // 解锁打断展开/收起/上滑跟随时把卡片复位到静止态，下次锁屏由 tick 重新定位，避免停在半途动画帧
                liveForwardToSystem = false
                livePassiveTouch = false
                liveSliderTouch = false
                liveSliderDragging = false
                livePullingDown = false
                liveOwnsTouch = false
                cancelLiveSystemFollow()
                liveSysAnchorRest = Float.NaN
                cancelLiveMorphAnimator()
                try { livePanel?.clearMorph() } catch (_: Throwable) {}
                liveMorphActive = false
                liveMorphM = 1f
                val h = liveHolder
                try { h?.animate()?.cancel() } catch (_: Throwable) {}
                if (h != null) {
                    h.alpha = 1f
                    h.scaleX = 1f
                    h.scaleY = 1f
                    h.translationX = 0f
                    h.translationY = 0f
                }
                animatingLive = false
                disposeNaviPreload("unlock")
                liveRoot?.visibility = View.INVISIBLE
                shouldHideStack = false
                LockIslandHook.diag("live: hold sticky page across unlock ($reason)")
            } catch (_: Throwable) {}
        }

        /** v1.3.0 内联大卡：熄屏仅隐藏卡片保留展开状态（不覆盖系统 AOD），亮屏回到锁屏继续展开并缩小原时钟 */
        private fun onScreenPowerChanged(on: Boolean) {
            val changed = screenInteractive != on
            screenInteractive = on
            if (!changed) return
            LockIslandHook.diag("live: screen ${if (on) "on" else "off"} open=$liveWindowOpen sticky=$liveStickyOpen bound=${livePanel?.currentBoundId()} state=${LockIslandHook.statusBarState}")
            if (!on) {
                wakeNotifPriorityPending = false
                screenOffWallMs = System.currentTimeMillis()
                // v1.6.17 熄屏立即暂停封面黑胶自转，避免不可见动画继续逐帧重绘耗电；亮屏后由 tick 重新按播放状态恢复
                pauseAllArtRotation()
                if (liveWindowOpen) {
                    liveStickyOpen = true
                    liveLastScreenOnAt = SystemClock.elapsedRealtime()
                    // 不退出页面状态；AOD 期间先还原原生时钟并隐藏模块卡片，避免与熄屏显示重合
                    cancelLiveMorphAnimator()
                    if (liveMorphActive) {
                        val wasAnimatingOpen = animatingLive
                        finishLiveMorphVisual()
                        if (wasAnimatingOpen) animatingLive = false
                    }
                    setPageSystemClockHidden(false)
                    restoreNativeMusicPage(animate = false)
                    if (!parkHolderOffscreenForPowerOff()) liveRoot?.visibility = View.INVISIBLE
                }
                return
            }
            liveLastScreenOnAt = SystemClock.elapsedRealtime()
            wakeScreenOnWallMs = System.currentTimeMillis()
            wakeArriveFiredForScreenOn = false
            // v1.3.36/1.3.38 亮屏时给普通通知 3 秒临时置顶优先级；展开大卡时也在底部胶囊区临时显示通知，不打断展开页
            wakeNotifPriorityPending = true
            freshNotifId = null
            freshNotifUntil = 0L
            notifWakeSuppressUntil = SystemClock.elapsedRealtime() + freshNotifHoldMs + 200L
            lastSignature = ""
            lastLiveCapsuleSig = ""
            handler.postDelayed({
                if (screenInteractive && isKeyguardBaseLocked()) tickSafe()
            }, 120L)
            if (liveWindowOpen && liveStickyOpen) {
                try {
                    if (Island.isInMusicKeyguardMode()) Island.exitNativeMusicKeyguard()
                } catch (_: Throwable) {}
                if (!isKeyguardBaseLocked()) {
                    hideLiveStickyForUnlock("screen on transition state=${LockIslandHook.statusBarState}")
                    handler.postDelayed({
                        if (liveWindowOpen && liveStickyOpen && isKeyguardBaseLocked() && screenInteractive) {
                            positionLiveCard()
                            liveRoot?.visibility = View.VISIBLE
                            setPageSystemClockHidden(true)
                            tickSafe()
                        }
                    }, 240L)
                    return
                }
                val lr = liveRoot
                lr?.visibility = View.VISIBLE
                liveHolder?.let { h ->
                    try {
                        h.animate().cancel()
                        h.alpha = 1f
                        h.scaleX = 1f
                        h.scaleY = 1f
                        h.translationX = 0f
                        h.translationY = 0f
                    } catch (_: Throwable) {}
                }
                val hr = root
                if (liveCapsuleFiltered) {
                    hr?.animate()?.cancel()
                    hr?.let { it.alpha = 1f; it.translationY = 0f; it.visibility = View.GONE }
                    capsuleHost?.visibility = View.GONE
                }
                positionLiveCard()
                setPageSystemClockHidden(true)
                try { liveStickyCard?.let { c -> livePanel?.refreshBound(c) } } catch (_: Throwable) {}
                try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
                handler.postDelayed({
                    if (liveWindowOpen && liveStickyOpen && screenInteractive) {
                        positionLiveCard()
                        liveRoot?.visibility = View.VISIBLE
                        setPageSystemClockHidden(true)
                        try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
                        tickSafe()
                    }
                }, 240L)
            }
        }

        /** 部分机型亮屏广播到达不及时/丢失：每个 tick 用 PowerManager.isInteractive 兜底同步亮熄屏状态 */
        private fun syncScreenInteractiveFromPower() {
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                val nowOn = pm.isInteractive
                if (nowOn != screenInteractive) {
                    LockIslandHook.diag("live: power poll sync interactive=$nowOn (was $screenInteractive)")
                    onScreenPowerChanged(nowOn)
                }
            } catch (_: Throwable) {}
        }

        private fun tickSafe() {
            try { tick() } catch (t: Throwable) { LockIslandHook.diag("tickSafe failed: ${t.message}") }
        }

        /**
         * v1.3.71 单应用通知胶囊（stackPkgs == null，只展示一个应用的最新通知）点击直接进入对应应用/通知页面；
         * 多应用聚合胶囊（stackPkgs != null，标题「N 条通知」）仍走原生通知栈展开。
         */
        private fun tryLaunchSingleAppNotificationFromCapsule(): Boolean {
            if (liveWindowOpen) return false
            if (cards.isEmpty()) return false
            val card = cards.getOrNull(activeCardIndex.coerceIn(0, cards.size - 1)) ?: return false
            if (card.tier != CardTier.NORMAL || card.stackPkgs != null) return false
            if (card.clock != null || card.recorder != null) return false
            val sbn = card.notif?.sbn
            val pkg = sbn?.packageName?.takeIf { it.isNotEmpty() }
                ?: card.pkg.takeIf { it.isNotEmpty() }
                ?: return false
            if (pkg == ctx.packageName) return false
            val pi = try { sbn?.notification?.contentIntent } catch (_: Throwable) { null }
            val launchIntent = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null }
            if (pi == null && launchIntent == null) return false
            LockIslandHook.diag(
                "tap: single-app capsule -> native notification click pkg=$pkg hasPi=${pi != null} hasLaunch=${launchIntent != null} " +
                    "keys=${card.stackKeys?.size ?: 1} expanded=$expanded locked=${isNormalKeyguardLocked()}"
            )
            // v1.3.77 直接走系统原生通知行的点击链路（EntryAdapter.onEntryClicked）：
            // 锁屏状态交给 StatusBarNotificationActivityStarter/Keyguard 弹出解锁页，认证完成后打开通知对应的页面；
            // 已解锁状态则直接打开，跟原厂通知点击行为一致，也不再用 dismissWithAction 破坏 SystemUI 布局状态。
            val row = card.notif?.let { findNativeNotificationRow(it) }
            if (row != null && clickNativeNotificationRow(row, pkg)) return true
            LockIslandHook.diag("tap: native row unavailable -> fallback pkg=$pkg")
            launchAppFromKeyguard(pkg, pi, launchIntent)
            return true
        }

        /** 在当前通知栈中定位与某条通知 key 对应的原生 ExpandableNotificationRow */
        private fun findNativeNotificationRow(item: NotifItem): View? {
            val key = item.sbn.key
            val adapterClsPrefix = "ExpandableNotificationRow"
            fun isRow(v: View): Boolean = v.javaClass.name.contains(adapterClsPrefix)
            fun matches(v: View): Boolean {
                if (!isRow(v)) return false
                return try {
                    val entry = XposedHelpers.callMethod(v, "getEntry")
                    val sbn = XposedHelpers.getObjectField(entry, "mSbn") as? StatusBarNotification
                    sbn != null && sbn.key == key
                } catch (_: Throwable) { false }
            }
            var cur: View? = item.rowView
            while (cur != null) {
                if (matches(cur)) return cur
                cur = cur.parent as? View
            }
            var found: View? = null
            fun walk(v: View) {
                if (found != null) return
                if (matches(v)) { found = v; return }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            try { walk(stack) } catch (_: Throwable) {}
            if (found != null) return found
            // key 读取失败时的兜底：返回 rowView 向上最近的 ExpandableNotificationRow
            var fallback: View? = item.rowView
            while (fallback != null && !isRow(fallback)) fallback = fallback.parent as? View
            return fallback
        }

        /** 复刻 NotificationClicker.onClick 的原生点击入口：setJustClicked(true) + EntryAdapter.onEntryClicked(row) */
        private fun clickNativeNotificationRow(row: View, pkg: String): Boolean {
            return try {
                try { XposedHelpers.callMethod(row, "setJustClicked", true) } catch (_: Throwable) {}
                handler.postDelayed({
                    try { XposedHelpers.callMethod(row, "setJustClicked", false) } catch (_: Throwable) {}
                }, 120L)
                val adapter = XposedHelpers.callMethod(row, "getEntryAdapter")
                if (adapter == null) {
                    LockIslandHook.diag("tap: native row click skipped pkg=$pkg adapter=null")
                    return false
                }
                XposedHelpers.callMethod(adapter, "onEntryClicked", row)
                LockIslandHook.diag("tap: native notification click dispatched pkg=$pkg row=${row.javaClass.simpleName}")
                true
            } catch (t: Throwable) {
                LockIslandHook.diag("tap: native notification click failed pkg=$pkg err=${t.javaClass.simpleName}: ${t.message}")
                false
            }
        }

        /** 锁屏上启动应用：先走原生 StatusBarKeyguardViewManager.dismissWithAction（安全锁屏时自然转入密码页，认证后执行），失败则直接启动 */
        private fun launchAppFromKeyguard(pkg: String, pi: PendingIntent?, launchIntent: Intent?) {
            val startApp: () -> Unit = {
                var launched = false
                if (pi != null) {
                    try {
                        pi.send()
                        launched = true
                        LockIslandHook.diag("tap: launch via contentIntent ok pkg=$pkg")
                    } catch (t: Throwable) {
                        LockIslandHook.diag("tap: contentIntent failed (${t.javaClass.simpleName}: ${t.message}) -> fallback pkg=$pkg")
                    }
                }
                if (!launched) {
                    try {
                        val it = launchIntent ?: ctx.packageManager.getLaunchIntentForPackage(pkg)
                        if (it != null) {
                            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            ctx.startActivity(it)
                            LockIslandHook.diag("tap: launch via launchIntent ok pkg=$pkg")
                        } else {
                            LockIslandHook.diag("tap: no launch intent for pkg=$pkg")
                        }
                    } catch (t: Throwable) {
                        LockIslandHook.diag("tap: startActivity failed pkg=$pkg err=${t.message}")
                    }
                }
            }
            val kv = LockIslandHook.keyguardViewManagerRef?.get()
            if (kv != null) {
                try {
                    val cl = kv.javaClass.classLoader
                    val actionCls = Class.forName("com.android.systemui.plugins.ActivityStarter\$OnDismissAction", false, cl)
                    val action = Proxy.newProxyInstance(cl, arrayOf(actionCls), InvocationHandler { proxy, method, args ->
                        when (method.name) {
                            "onDismiss" -> { startApp(); true }
                            "willRunAnimationOnKeyguard" -> false
                            "toString" -> "LockIslandLaunchAction($pkg)"
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.getOrNull(0)
                            else -> when (method.returnType) {
                                Boolean::class.javaPrimitiveType -> false
                                Int::class.javaPrimitiveType -> 0
                                Long::class.javaPrimitiveType -> 0L
                                Float::class.javaPrimitiveType -> 0f
                                Double::class.javaPrimitiveType -> 0.0
                                else -> null
                            }
                        }
                    })
                    XposedHelpers.callMethod(kv, "dismissWithAction", action, null, false)
                    LockIslandHook.diag("tap: dismissWithAction posted pkg=$pkg")
                    return
                } catch (t: Throwable) {
                    LockIslandHook.diag("tap: dismissWithAction failed (${t.message}) -> direct launch pkg=$pkg")
                }
            }
            startApp()
        }

        /** 锁屏点「打开导航」：只在 SystemUI 进程内拉起系统密码/指纹 bouncer，并登记解锁后要启动的地图；不创建任何覆盖锁屏的 Activity */
        private fun queueNavUnlock(pkg: String, launchIntent: Intent?): Boolean {
            // v1.6.12 先收起大卡释放全部触摸，再拉起系统 bouncer（与已验证的展开页上滑解锁链路一致），
            // 密码键盘不会与卡片交叠被拦截；解锁成功后由 launchPendingNavIfUnlocked 启动地图 App。
            pendingNavLaunchPkg = pkg
            pendingNavLaunchIntent = launchIntent
            pendingNavLaunchAt = SystemClock.elapsedRealtime()
            pendingNavBouncerSeen = false
            liveBouncerGuard = true
            // v1.6.14 真机定位：李跳跳等第三方无障碍服务会在密码页弹出约 1.5s 后自动注入「取消 + 返回」，
            // 把系统 bouncer 直接关掉（日志 inject KEYCODE_BACK from a11y）。拉起 bouncer 前临时暂停第三方无障碍服务，
            // 解锁/取消/超时后恢复；同时保持原生通知栈隐藏，避免先闪一下系统原生通知面板。
            val suspendedA11y = suspendThirdPartyA11yForNavUnlock()
            try {
                shouldHideStack = true
                updateClockAvoidanceState(false, animate = false)
            } catch (_: Throwable) {}
            val panel = panelRoot()
            try { if (liveWindowOpen || animatingLive) closeLiveWindow() } catch (_: Throwable) {}
            // v1.6.16 真机测量：移除设置后约 190ms 系统完成解绑；950ms 太拖沓影响手感，收敛到 380ms 留足余量，
            // 既保证第三方无障碍已解绑、密码页不被自动关闭，又恢复接近原版的弹出速度。
            val bouncerDelay = if (suspendedA11y) 380L else 140L
            handler.postDelayed({
                val show = try { Island.showKeyguardBouncer(panel ?: panelRoot()) } catch (t: Throwable) {
                    LockIslandHook.diag("nav unlock: showKeyguardBouncer failed ${t.javaClass.simpleName}: ${t.message}")
                    false
                }
                if (show) {
                    LockIslandHook.diag("nav unlock: bouncer requested pkg=$pkg (card closed, touch released)")
                } else {
                    LockIslandHook.diag("nav unlock: bouncer unavailable pkg=$pkg")
                    pendingNavLaunchPkg = null
                    pendingNavLaunchIntent = null
                    pendingNavLaunchAt = 0L
                    pendingNavBouncerSeen = false
                    liveBouncerGuard = false
                    restoreThirdPartyA11yAfterNavUnlock()
                }
            }, bouncerDelay)
            return true
        }

        /** 锁屏真正解开后，把之前登记的地图 App 拉到前台 */
        private fun launchPendingNavIfUnlocked() {
            val pkg = pendingNavLaunchPkg ?: return
            if (isNormalKeyguardLocked()) return
            val launchFromQueue = pendingNavLaunchIntent
            pendingNavLaunchPkg = null
            pendingNavLaunchIntent = null
            pendingNavLaunchAt = 0L
            pendingNavBouncerSeen = false
            try {
                val launch = launchFromQueue ?: if (pkg.isNotEmpty()) {
                    ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    }
                } else null
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    ctx.startActivity(launch)
                    LockIslandHook.diag("nav unlock: unlocked -> launched pkg=$pkg comp=${launch.component?.flattenToShortString()}")
                } else {
                    LockIslandHook.diag("nav unlock: unlocked but no launch intent pkg=$pkg")
                }
            } catch (t: Throwable) {
                LockIslandHook.diag("nav unlock: launch failed ${t.javaClass.simpleName}: ${t.message}")
            }
            restoreThirdPartyA11yAfterNavUnlock(1200L)
        }

        private var navA11yRestoreRunnable: Runnable? = null

        /** v1.6.14 临时暂停李跳跳等第三方无障碍服务（保留荣耀/系统自带服务），避免其自动点「取消/返回」关闭密码页 */
        private fun suspendThirdPartyA11yForNavUnlock(): Boolean {
            try {
                val cr = ctx.contentResolver
                val prefs = ctx.getSharedPreferences("live_nav_a11y", Context.MODE_PRIVATE)
                if (prefs.getBoolean("suspended", false)) return true
                val orig = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
                val entries = orig.split(':').filter { it.isNotBlank() }
                if (entries.isEmpty()) return false
                val keep = entries.filter { e ->
                    val pkg = e.substringBefore('/')
                    pkg.startsWith("com.android.") || pkg.startsWith("com.hihonor.") ||
                        pkg.startsWith("com.huawei.") || pkg == "io.github.sfour1977.honorlive"
                }
                if (keep.size == entries.size) return false
                prefs.edit().putBoolean("suspended", true).putString("orig", orig).apply()
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, keep.joinToString(":"))
                LockIslandHook.diag("nav unlock: suspended third-party a11y count=${entries.size - keep.size}")
                return true
            } catch (t: Throwable) {
                LockIslandHook.diag("nav unlock: suspend a11y failed ${t.javaClass.simpleName}: ${t.message}")
            }
            return false
        }

        private fun restoreThirdPartyA11yAfterNavUnlock(delayMs: Long = 0L) {
            try { navA11yRestoreRunnable?.let { handler.removeCallbacks(it) } } catch (_: Throwable) {}
            val run = Runnable {
                navA11yRestoreRunnable = null
                try {
                    val prefs = ctx.getSharedPreferences("live_nav_a11y", Context.MODE_PRIVATE)
                    if (!prefs.getBoolean("suspended", false)) return@Runnable
                    val orig = prefs.getString("orig", null)
                    prefs.edit().putBoolean("suspended", false).remove("orig").apply()
                    if (!orig.isNullOrEmpty()) {
                        val cr = ctx.contentResolver
                        val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                        val merged = cur.split(':').filter { it.isNotBlank() }.toMutableList()
                        var added = 0
                        for (e in orig.split(':').filter { it.isNotBlank() }) {
                            if (e !in merged) { merged.add(e); added++ }
                        }
                        if (added > 0) {
                            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged.joinToString(":"))
                        }
                        LockIslandHook.diag("nav unlock: restored third-party a11y added=$added")
                    }
                } catch (t: Throwable) {
                    LockIslandHook.diag("nav unlock: restore a11y failed ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            navA11yRestoreRunnable = run
            if (delayMs <= 0L) run.run() else handler.postDelayed(run, delayMs)
        }

        /** 锁屏仍锁着时检查 bouncer 是否被用户取消（退回锁屏）或等待超时，及时清掉待启动地图 */
        private fun checkPendingNavWhileLocked() {
            if (pendingNavLaunchPkg == null) return
            val now = SystemClock.elapsedRealtime()
            if (now - pendingNavLaunchAt > 60_000L) {
                LockIslandHook.diag("nav unlock: pending timeout -> clear")
                pendingNavLaunchPkg = null
                pendingNavLaunchIntent = null
                pendingNavLaunchAt = 0L
                pendingNavBouncerSeen = false
                restoreThirdPartyA11yAfterNavUnlock()
                return
            }
            val showing = isKeyguardBouncerShowing()
            if (showing) {
                pendingNavBouncerSeen = true
            } else if (pendingNavBouncerSeen) {
                // bouncer 显示过又被收起但锁屏还在：用户取消了认证
                LockIslandHook.diag("nav unlock: bouncer hidden while still locked -> cancel pending")
                pendingNavLaunchPkg = null
                pendingNavLaunchIntent = null
                pendingNavLaunchAt = 0L
                pendingNavBouncerSeen = false
                restoreThirdPartyA11yAfterNavUnlock()
            }
        }

        private fun tryOpenLiveWindowFromCapsule(): Boolean {
            val ageNow = android.os.SystemClock.elapsedRealtime() - liveOpenedAt
            LockIslandHook.diag("tap: tryOpen open=$liveWindowOpen anim=$animatingLive morph=$liveMorphActive age=${ageNow}ms")
            if (liveWindowOpen) {
                val overlayCur = cards.getOrNull(activeCardIndex.coerceIn(0, (cards.size - 1).coerceAtLeast(0)))
                if (overlayCur?.tier == CardTier.NORMAL) {
                    // v1.3.39 展开态底部通知胶囊（3 秒临时置顶或仅有当前服务时的常驻通知）均不触发切卡/展开
                    LockIslandHook.diag("live: notification overlay capsule tap ignored priority=${notifPriorityUntil > SystemClock.elapsedRealtime()}")
                    return true
                }
                // v1.3.20 弹出形变期间(460ms)胶囊点击一律视为展开手势残留/误触，形变完成后才响应“其它服务”切换；
                // 既避免刚展开就被残留第二击立刻切回媒体页，又不像旧版 1400ms 那样吞掉用户正常切换操作
                val age = ageNow
                if (age in 0..560L || animatingLive || liveMorphActive) {
                    LockIslandHook.diag("live: capsule tap ignored age=${age}ms anim=$animatingLive morph=$liveMorphActive (morph guard)")
                    return true
                }
                // v1.2.7 展开全屏页后底部胶囊只承载“其它服务”：点按切换全屏页到该服务
                val other = cards.getOrNull(activeCardIndex.coerceIn(0, (cards.size - 1).coerceAtLeast(0)))
                if (other != null) {
                    haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                    if (other.tier == CardTier.MUSIC || other.media != null) {
                        LockIslandHook.diag("live: other capsule is media -> native music keyguard")
                        if (Island.isInMusicKeyguardMode()) {
                            // 已经展开在原生媒体页之上：只收起卡片回到媒体页即可
                            closeLiveWindow()
                            return true
                        }
                        liveEnteringMusicOnClose = true
                        closeLiveWindow {
                            liveEnteringMusicOnClose = false
                            if (Island.isInMusicKeyguardMode()) {
                                // 并行进入已成功：收尾时补一次 tick 让胶囊/通知栈落到媒体锁屏布局
                                handler.postDelayed({
                                    if (!liveWindowOpen && Island.isInMusicKeyguardMode()) tickSafe()
                                }, 30L)
                            } else if (!Island.enterNativeMusicKeyguard()) {
                                animateExpandToNative()
                            } else {
                                onEnteringMusicKeyguard()
                            }
                        }
                        // v1.3.13 卡片缩回胶囊的同时并行启动原生媒体页过渡：媒体页在收缩卡片后方渐显，避免先收回锁屏再等媒体页弹出的断层
                        if (liveEnteringMusicOnClose) {
                            val ok = try { Island.enterNativeMusicKeyguard() } catch (_: Throwable) { false }
                            LockIslandHook.diag("live: media page transition parallel with close morph ok=$ok")
                        }
                        return true
                    }
                    LockIslandHook.diag("live: capsule tap -> switch full page to other service ${other.id}")
                    switchLiveCardTo(other)
                    liveOpenedAt = android.os.SystemClock.elapsedRealtime()
                }
                return true
            }
            // 设置页刚切换「锁屏沉浸实况窗」开关时 tick 可能还没刷新缓存，点胶囊前重新读一次配置让开关立即生效
            val liveCfgNow = try { Config.read().also { cachedCfg = it } } catch (_: Throwable) { cachedCfg }
            if (!liveCfgNow.liveWindowEnabled) return false
            if (android.os.SystemClock.elapsedRealtime() < liveSuppressOpenUntil) {
                LockIslandHook.diag("live: capsule tap ignored (just closed)")
                return true
            }
            if (cards.isEmpty()) return false
            val idx = activeCardIndex.coerceIn(0, cards.size - 1)
            val card = cards[idx]
            if (card.tier == CardTier.MUSIC || card.media != null) {
                // 媒体卡本身只在普通锁屏上从胶囊进原生媒体页；在媒体页上不再重复触发
                if (Island.isInMusicKeyguardMode()) return false
                LockIslandHook.diag("live: media capsule -> native music keyguard (no module page)")
                if (!Island.enterNativeMusicKeyguard()) animateExpandToNative() else onEnteringMusicKeyguard()
                return true
            }
            val isEligible = card.tier == CardTier.LIVE || card.feed != null
            if (!isEligible) return false
            val eligible = cards.filter { it.tier != CardTier.MUSIC && (it.tier == CardTier.LIVE || it.feed != null) }
            if (eligible.isEmpty()) return false
            val startIdx = eligible.indexOfFirst { it.id == card.id }.coerceAtLeast(0)
            openLiveWindow(eligible, startIdx)
            return true
        }

        private fun ensureLiveRoot(panel: ViewGroup): FrameLayout? {
            liveRoot?.let { if (it.parent != null) return it }
            val lr = FrameLayout(ctx).apply {
                isClickable = false
                isFocusable = false
                clipChildren = false
                clipToPadding = false
                visibility = View.GONE
            }
            val holder = FrameLayout(ctx).apply {
                isClickable = false
                isFocusable = false
                clipChildren = false
                clipToPadding = false
            }
            lr.addView(holder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(620)).apply {
                gravity = Gravity.TOP or Gravity.START
            })
            val wp = LiveWindowPanel(ctx, object : LiveWindowPanel.Callbacks {
                override fun onCollapse() { closeLiveWindow() }
                override fun onTogglePlay(card: IslandCard) {
                    try {
                        val m = card.media ?: return
                        if (m.playbackState?.state == PlaybackState.STATE_PLAYING) m.transportControls.pause()
                        else m.transportControls.play()
                        lastSignature = ""
                        handler.postDelayed({ tickSafe() }, 140)
                    } catch (t: Throwable) { LockIslandHook.diag("live: media toggle failed: ${t.message}") }
                }
                override fun onSkip(card: IslandCard, forward: Boolean) {
                    try {
                        val m = card.media ?: return
                        if (forward) m.transportControls.skipToNext() else m.transportControls.skipToPrevious()
                        lastSignature = ""
                        handler.postDelayed({ tickSafe() }, 200)
                    } catch (t: Throwable) { LockIslandHook.diag("live: media skip failed: ${t.message}") }
                }
                override fun onOpenHost(card: IslandCard) {
                    if (isFlashlightCard(card) || card.isDnd) return
                    if (card.feed?.type == "nav" || card.live?.isNav == true) {
                        LockIslandHook.diag("live: ignore card tap on nav card (keep page)")
                        return
                    }
                    val age = android.os.SystemClock.elapsedRealtime() - liveOpenedAt
                    // 展开同一次手势残留的 UP 会命中新出现的大卡，650ms 内忽略
                    if (age in 0..650L) {
                        LockIslandHook.diag("live: stray card tap ignored age=${age}ms")
                        return
                    }
                    val pkg = card.feed?.pkg?.takeIf { it.isNotEmpty() } ?: card.pkg
                    val tier = card.tier
                    LockIslandHook.diag("live: tap card -> open host pkg='$pkg' tier=$tier age=${age}ms")
                    closeLiveWindow()
                    handler.postDelayed({
                        try {
                            if (pkg.isNotEmpty()) {
                                val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                if (intent != null) {
                                    ctx.startActivity(intent)
                                    return@postDelayed
                                }
                            }
                            // 没有可启动的宿主包：音乐卡进荣耀音乐锁屏，其它卡展开原生通知栈
                            if (tier == CardTier.MUSIC) {
                                if (!Island.enterNativeMusicKeyguard()) animateExpandToNative()
                                else onEnteringMusicKeyguard()
                            } else {
                                animateExpandToNative()
                            }
                        } catch (t: Throwable) {
                            LockIslandHook.diag("live: launch host failed: ${t.message}")
                        }
                    }, 300L)
                }
                override fun onOpenNavigation(card: IslandCard) {
                    // v1.3.86 展开卡「打开导航」按钮：保留原卡片内容，仅新增安全启动入口
                    // v1.6.1 荣耀动态实况常由 com.hihonor.assistant 托管，card.pkg 不是地图 App 本身，
                    // 必须先用 naviPackageOf 解析出真实地图包（百度/高德），否则会尝试启动助手空包导致解锁后卡住。
                    val resolvedNav = try { naviPackageOf(card) } catch (_: Throwable) { null }
                    val pkg = resolvedNav
                        ?: card.feed?.pkg?.takeIf { it.isNotEmpty() }
                        ?: card.live?.pkg?.takeIf { it.isNotEmpty() }
                        ?: card.pkg.takeIf { it.isNotEmpty() }
                        ?: ""
                    val pi = card.live?.contentIntent?.takeIf {
                        resolvedNav == null || card.live?.pkg == resolvedNav || card.feed?.pkg == resolvedNav
                    }
                    // v1.6.2 不再自行 dismissWithAction（荣耀上会把锁屏卡住/破坏 SystemUI 布局状态）。
                    // 优先走系统原生通知行点击链路：百度/高德导航通知本来就常驻，交给
                    // StatusBarNotificationActivityStarter/Keyguard 处理解锁与跳转，和原生通知点击完全一致。
                    val navItem = try {
                        val list = collectNotifs().filter { it.sbn.packageName == pkg }
                        list.firstOrNull { it.sbn.notification.category == Notification.CATEGORY_NAVIGATION }
                            ?: list.firstOrNull {
                                val t = it.title + " " + it.text
                                t.contains("导航") || t.contains("步行") || t.contains("骑行") || t.contains("驾车")
                            }
                            ?: list.firstOrNull()
                    } catch (_: Throwable) { null }
                    val navRow = try { navItem?.let { findNativeNotificationRow(it) } } catch (_: Throwable) { null }
                    val lockedNow = isNormalKeyguardLocked()
                    LockIslandHook.diag("live: open nav tapped pkg='$pkg' resolved=$resolvedNav hostPkg='${card.pkg}' hasPi=${pi != null} locked=$lockedNow navItem=${navItem != null} navRow=${navRow != null}")
                    // v1.6.7 锁屏态不再先 closeLiveWindow()：之前点击后卡片立刻收成胶囊，
                    // 解锁转场黑屏期间用户只看到“闪回胶囊”，像没生效。保持大卡直到中转页真正解锁并切到地图 App。
                    if (!lockedNow) closeLiveWindow()
                    handler.postDelayed({
                        try {
                            if (pkg.isEmpty() && pi == null) {
                                LockIslandHook.diag("live: open nav missing target")
                                return@postDelayed
                            }
                            val lockedForLaunch = isNormalKeyguardLocked()
                            if (navRow != null) {
                                if (clickNativeNotificationRow(navRow, pkg)) {
                                    LockIslandHook.diag("live: open nav via native notification row pkg=$pkg locked=$lockedForLaunch")
                                    // 锁屏态由原生通知点击链路弹出解锁，不关闭大卡避免解锁转场黑屏后闪回胶囊
                                    if (!lockedForLaunch) closeLiveWindow()
                                    return@postDelayed
                                }
                            }
                            val launchIntent = if (pkg.isNotEmpty()) {
                                ctx.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                                }
                            } else null
                            if (lockedForLaunch) {
                                // v1.6.11 彻底移除透明中转 Activity（独立窗口会盖住系统密码键盘导致无法输入密码/黑屏）。
                                // 直接在 SystemUI 内拉起系统 bouncer（密码/指纹界面），保持卡片不动；
                                // 解锁完成后由 onStateEntering / tick 检测到锁屏消失再启动地图 App。
                                if (queueNavUnlock(pkg, launchIntent)) {
                                    LockIslandHook.diag("live: open nav -> system bouncer queued pkg=$pkg")
                                } else {
                                    LockIslandHook.diag("live: open nav bouncer unavailable pkg=$pkg")
                                }
                            } else {
                                var ok = false
                                if (pi != null) {
                                    try {
                                        pi.send()
                                        ok = true
                                    } catch (t: Throwable) {
                                        LockIslandHook.diag("live: open nav pi failed: ${t.message}")
                                    }
                                }
                                if (!ok && launchIntent != null) {
                                    ctx.startActivity(launchIntent)
                                    ok = true
                                }
                                LockIslandHook.diag("live: open nav unlocked ok=$ok")
                            }
                        } catch (t: Throwable) {
                            LockIslandHook.diag("live: open nav failed: ${t.message}")
                        }
                    }, 120L)
                }
                override fun onClockToggle(card: IslandCard) {
                    clickDeskClockRowButton(card, "operation_button_action", 0x7f0a03bc, arrayOf("暂停", "继续", "开始"))
                }
                override fun onClockLap(card: IslandCard) {
                    // v1.3.60：秒表「间隔」直接触发原生通知的计次按钮（stopwatch_action_lap）
                    clickDeskClockRowButton(card, "operation_button_meter_times", 0x7f0a03be, arrayOf("间隔", "计次", "lap"))
                }
                override fun onClockClose(card: IslandCard) {
                    // v1.3.60：倒计时/秒表卡片的「直接关闭」按钮 → 原生关闭动作（取消倒计时 / 结束并关闭秒表）
                    val ok = clickDeskClockRowButton(card, "operation_button_close", 0x7f0a03bd, arrayOf("关闭", "取消", "重置"))
                    if (ok) {
                        // 关闭后该卡片通知即被移除，不再以 stickyHold 保留旧卡片页面
                        liveStickyOpen = false
                        lastSignature = ""
                        handler.postDelayed({ tickSafe() }, 260)
                    }
                }
                override fun onRecorderToggle(card: IslandCard) {
                    // v1.3.63：录音展开卡片暂停/继续 → 直接触发录音机通知行原生按钮（Pause / Resume）
                    clickRecorderRowButton(card, "operation_button_play", arrayOf("暂停", "继续"))
                }
                override fun onRecorderStop(card: IslandCard) {
                    // v1.3.63：录音展开卡片红色停止按钮 → 直接触发录音机通知行原生 Stop 动作
                    val ok = clickRecorderRowButton(card, "operation_button_stop", arrayOf("结束", "停止", "关闭"))
                    if (ok) {
                        liveStickyOpen = false
                        lastSignature = ""
                        handler.postDelayed({ tickSafe() }, 300)
                    }
                }
                override fun onFlashlightBrightness(card: IslandCard, percent: Int) {
                    FlashlightSupport.setPercent(percent)
                }
                override fun onFlashlightOff(card: IslandCard) {
                    LockIslandHook.diag("flashlight: power off tapped")
                    FlashlightSupport.turnOff()
                    lastSignature = ""
                    closeLiveWindow()
                }
                override fun onHotspotOff(card: IslandCard) {
                    // v1.3.97 热点展开卡「关闭热点」：直接转发系统热点通知自带的「关闭」动作
                    try {
                        val n = card.notif?.sbn?.notification
                        val actions = n?.actions
                        val action = actions?.firstOrNull { it.title?.toString()?.contains("关闭") == true }
                            ?: actions?.firstOrNull()
                        val title = action?.title?.toString() ?: ""
                        val pi = action?.actionIntent
                        if (pi != null) {
                            pi.send()
                            LockIslandHook.diag("hotspot: close action sent title='$title'")
                        } else {
                            LockIslandHook.diag("hotspot: close action missing actions=${actions?.size ?: 0}")
                        }
                    } catch (t: Throwable) {
                        LockIslandHook.diag("hotspot: close action failed ${t.javaClass.simpleName}: ${t.message}")
                    }
                    HotspotSupport.reset(card.notif?.sbn?.key ?: card.id)
                    liveStickyOpen = false
                    lastSignature = ""
                    closeLiveWindow()
                    handler.postDelayed({ tickSafe() }, 260L)
                }
                override fun onHotspotSettings(card: IslandCard) {
                    // v1.3.98 热点展开卡「热点设置」：优先走系统原生通知行点击链路（与单应用通知胶囊一致），
                    // 由 StatusBarNotificationActivityStarter/Keyguard 正确处理锁屏解锁与跳转，避免自行发送
                    // contentIntent + dismissWithAction 导致系统界面卡住；原生行不可用时才显式启动设置页。
                    val row = try { card.notif?.let { findNativeNotificationRow(it) } } catch (_: Throwable) { null }
                    LockIslandHook.diag("hotspot: settings tapped hasRow=${row != null} locked=${isNormalKeyguardLocked()}")
                    liveStickyOpen = false
                    lastSignature = ""
                    closeLiveWindow()
                    handler.postDelayed({
                        try {
                            if (row != null && clickNativeNotificationRow(row, "android")) {
                                return@postDelayed
                            }
                            val settingsIntent = Intent("android.settings.TETHER_SETTINGS").apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            }
                            if (isNormalKeyguardLocked()) {
                                LockIslandHook.diag("hotspot: settings fallback keyguard")
                                launchAppFromKeyguard("com.android.settings", null, settingsIntent)
                            } else {
                                ctx.startActivity(settingsIntent)
                                LockIslandHook.diag("hotspot: settings fallback direct ok")
                            }
                        } catch (t: Throwable) {
                            LockIslandHook.diag("hotspot: settings failed ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }, 280L)
                }
                override fun onDndToggle(card: IslandCard, toggle: DndToggle) {
                    // v1.4.0 情景模式展开卡三开关：按当前情景规则原地更新对应允许打扰策略
                    val ruleId = DndSupport.ruleIdOf(card.notif?.sbn?.tag)
                    val before = DndSupport.read(ctx, ruleId)?.describe() ?: "null"
                    val after = DndSupport.toggle(ctx, ruleId, toggle)
                    LockIslandHook.diag("dnd: toggle $toggle rule=$ruleId before=$before after=${after?.describe() ?: "null"}")
                    // 不收起卡片、不重置胶囊签名；下一轮 tick 原地刷新开关状态
                    handler.postDelayed({ tickSafe() }, 60L)
                }
                override fun onDndOff(card: IslandCard) {
                    // v1.3.99 免打扰展开卡「关闭免打扰」：优先转发系统通知自带的「关闭」动作
                    var sent = false
                    try {
                        val n = card.notif?.sbn?.notification
                        val actions = n?.actions
                        val action = actions?.firstOrNull { it.title?.toString()?.contains("关闭") == true }
                            ?: actions?.firstOrNull()
                        val title = action?.title?.toString() ?: ""
                        val pi = action?.actionIntent
                        if (pi != null) {
                            pi.send()
                            sent = true
                            LockIslandHook.diag("dnd: close action sent title='$title'")
                        } else {
                            LockIslandHook.diag("dnd: close action missing actions=${actions?.size ?: 0}")
                        }
                    } catch (t: Throwable) {
                        LockIslandHook.diag("dnd: close action failed ${t.javaClass.simpleName}: ${t.message}")
                    }
                    if (!sent) {
                        val ok = DndSupport.disableDnd(ctx)
                        LockIslandHook.diag("dnd: close fallback setInterruptionFilter ok=$ok")
                    }
                    liveStickyOpen = false
                    lastSignature = ""
                    closeLiveWindow()
                    handler.postDelayed({ tickSafe() }, 260L)
                }
                override fun onDndSettings(card: IslandCard) {
                    // v1.3.99 免打扰展开卡「免打扰设置」：优先走原生通知行点击链路，避免锁屏自行发送 contentIntent 卡死
                    val row = try { card.notif?.let { findNativeNotificationRow(it) } } catch (_: Throwable) { null }
                    LockIslandHook.diag("dnd: settings tapped hasRow=${row != null} locked=${isNormalKeyguardLocked()}")
                    liveStickyOpen = false
                    lastSignature = ""
                    closeLiveWindow()
                    handler.postDelayed({
                        try {
                            if (row != null && clickNativeNotificationRow(row, card.pkg.ifEmpty { "com.android.systemui" })) {
                                return@postDelayed
                            }
                            val settingsIntent = Intent().apply {
                                setComponent(android.content.ComponentName(
                                    "com.android.settings",
                                    "com.android.settings.Settings\$ModeSettingsActivity"
                                ))
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            }
                            if (isNormalKeyguardLocked()) {
                                LockIslandHook.diag("dnd: settings fallback keyguard")
                                launchAppFromKeyguard("com.android.settings", null, settingsIntent)
                            } else {
                                ctx.startActivity(settingsIntent)
                                LockIslandHook.diag("dnd: settings fallback direct ok")
                            }
                        } catch (t: Throwable) {
                            LockIslandHook.diag("dnd: settings failed ${t.javaClass.simpleName}: ${t.message}")
                        }
                    }, 280L)
                }
                override fun onNaviMapBind(container: FrameLayout, card: IslandCard): Boolean {
                    val ok = bindNaviMapIntoCard(container, card)
                    if (ok) liveNaviHostId = card.id
                    return ok
                }
                override fun onNaviMapDetach(container: FrameLayout) {
                    if (liveNaviHostId != null) liveNaviHostId = null
                    try { immersiveNavi?.detachFrom(container) } catch (t: Throwable) {
                        LockIslandHook.diag("immersive: detach failed ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            })
            holder.addView(wp.card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            panel.addView(lr, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            liveRoot = lr
            liveHolder = holder
            livePanel = wp
            return lr
        }

        /**
         * v1.3.59 荣耀时钟通知行自带完整的 RemoteViews 控制按钮（秒表：暂停/继续 + 复位；倒计时：暂停/继续），
         * 模块展开卡片不重复实现服务调用，直接点击通知行内对应按钮，由 DeskClock 自己的 PendingIntent 执行，
         * 保证与原生通知、锁屏和桌面组件行为完全一致。
         */
        private fun clickDeskClockRowButton(card: IslandCard?, idName: String, fallbackId: Int, descHints: Array<String>): Boolean {
            try {
                val key = card?.notif?.sbn?.key
                val items = collectNotifs().filter { it.sbn.packageName == "com.hihonor.deskclock" }
                val item = items.firstOrNull { key != null && it.sbn.key == key } ?: items.firstOrNull()
                val row = item?.rowView
                if (row == null) {
                    LockIslandHook.diag("clock: ctrl $idName row missing (items=${items.size})")
                    return false
                }
                var resId = fallbackId
                try {
                    val rid = ctx.resources.getIdentifier(idName, "id", "com.hihonor.deskclock")
                    if (rid != 0) resId = rid
                } catch (_: Throwable) {}
                var btn: View? = null
                // 荣耀通知行是自定义 ViewGroup，findViewById 对部分嵌套 RemoteViews 子节点会失效，这里手动递归按 id 查找
                try {
                    fun findById(v: View): View? {
                        if (v.id == resId) return v
                        if (v is ViewGroup) for (i in 0 until v.childCount) findById(v.getChildAt(i))?.let { return it }
                        return null
                    }
                    btn = findById(row)
                } catch (_: Throwable) {}
                if (btn == null) {
                    fun findByDesc(v: View): View? {
                        val d = try { v.contentDescription?.toString().orEmpty() } catch (_: Throwable) { "" }
                        if (d.isNotEmpty() && descHints.any { d == it || d.contains(it) }) return v
                        if (v is ViewGroup) for (i in 0 until v.childCount) findByDesc(v.getChildAt(i))?.let { return it }
                        return null
                    }
                    try { btn = findByDesc(row) } catch (_: Throwable) {}
                }
                if (btn == null) {
                    val sb = StringBuilder("clock: ctrl $idName button not found res=0x${resId.toString(16)} row=${row.javaClass.simpleName} views:")
                    try {
                        fun dump(v: View, depth: Int, count: IntArray) {
                            if (depth > 16 || count[0] > 60) return
                            val clickable = v.isClickable || v is android.widget.ImageButton
                            if (clickable) {
                                count[0]++
                                val d = try { v.contentDescription?.toString().orEmpty() } catch (_: Throwable) { "" }
                                sb.append(" [id=0x${v.id.toString(16)} cls=${v.javaClass.simpleName} desc=$d vis=${v.visibility} en=${v.isEnabled} clk=${v.isClickable}]")
                            }
                            if (v is ViewGroup) for (i in 0 until v.childCount) dump(v.getChildAt(i), depth + 1, count)
                        }
                        dump(row, 0, intArrayOf(0))
                    } catch (_: Throwable) {}
                    LockIslandHook.diag(sb.toString().take(1800))
                    return false
                }
                val enabled = btn.isEnabled
                val clickable = btn.isClickable
                val clicked = try {
                    // 原生通知行按钮点击同样静音：performClick 默认会触发 ViewRootImpl.playSoundEffect(CLICK)
                    val prevSound = btn.isSoundEffectsEnabled
                    btn.isSoundEffectsEnabled = false
                    try { btn.performClick() } finally { try { btn.isSoundEffectsEnabled = prevSound } catch (_: Throwable) {} }
                } catch (_: Throwable) { false }
                LockIslandHook.diag("clock: ctrl $idName clicked=$clicked enabled=$enabled clickable=$clickable cls=${btn.javaClass.simpleName}")
                lastSignature = ""
                handler.postDelayed({ tickSafe() }, 180)
                return clicked
            } catch (t: Throwable) {
                LockIslandHook.diag("clock: ctrl $idName failed: ${t.message}")
            }
            return false
        }

        /**
         * v1.3.63 荣耀录音机通知行自带 RemoteViews 控制按钮（operation_button_play 暂停/继续、operation_button_stop 停止）。
         * 展开卡片不重复实现广播调用，直接递归查找通知行内按钮并静音 performClick，由录音机自己的 PendingIntent 执行。
         */
        private fun clickRecorderRowButton(card: IslandCard?, idName: String, descHints: Array<String>): Boolean {
            try {
                val key = card?.notif?.sbn?.key
                val items = collectNotifs().filter { it.sbn.packageName == RecorderSupport.PKG }
                val item = items.firstOrNull { key != null && it.sbn.key == key } ?: items.firstOrNull()
                val row = item?.rowView
                if (row == null) {
                    LockIslandHook.diag("recorder: ctrl $idName row missing (items=${items.size})")
                    return false
                }
                var resId = 0
                try {
                    val appRes = ctx.packageManager.getResourcesForApplication(RecorderSupport.PKG)
                    resId = appRes.getIdentifier(idName, "id", RecorderSupport.PKG)
                } catch (_: Throwable) {}
                if (resId == 0) {
                    try {
                        val rid = ctx.resources.getIdentifier(idName, "id", RecorderSupport.PKG)
                        if (rid != 0) resId = rid
                    } catch (_: Throwable) {}
                }
                var btn: View? = null
                try {
                    fun findById(v: View): View? {
                        if (resId != 0 && v.id == resId) return v
                        if (v is ViewGroup) for (i in 0 until v.childCount) findById(v.getChildAt(i))?.let { return it }
                        return null
                    }
                    btn = findById(row)
                } catch (_: Throwable) {}
                if (btn == null) {
                    try {
                        fun findByName(v: View): View? {
                            if (v.id != 0) {
                                val nm = try { v.resources.getResourceEntryName(v.id) } catch (_: Throwable) { "" }
                                if (nm == idName) return v
                            }
                            if (v is ViewGroup) for (i in 0 until v.childCount) findByName(v.getChildAt(i))?.let { return it }
                            return null
                        }
                        btn = findByName(row)
                    } catch (_: Throwable) {}
                }
                if (btn == null) {
                    try {
                        fun findByDesc(v: View): View? {
                            val d = try { v.contentDescription?.toString().orEmpty() } catch (_: Throwable) { "" }
                            if (d.isNotEmpty() && descHints.any { d == it || d.contains(it) }) return v
                            if (v is ViewGroup) for (i in 0 until v.childCount) findByDesc(v.getChildAt(i))?.let { return it }
                            return null
                        }
                        btn = findByDesc(row)
                    } catch (_: Throwable) {}
                }
                if (btn == null) {
                    val sb = StringBuilder("recorder: ctrl $idName button not found res=0x${resId.toString(16)} row=${row.javaClass.simpleName} views:")
                    try {
                        fun dump(v: View, depth: Int, count: IntArray) {
                            if (depth > 16 || count[0] > 60) return
                            val clickable = v.isClickable || v is android.widget.ImageButton || v is android.widget.Button
                            if (clickable) {
                                count[0]++
                                val d = try { v.contentDescription?.toString().orEmpty() } catch (_: Throwable) { "" }
                                val nm = try { if (v.id != 0) v.resources.getResourceEntryName(v.id) else "" } catch (_: Throwable) { "" }
                                sb.append(" [id=$nm cls=${v.javaClass.simpleName} desc=$d vis=${v.visibility} en=${v.isEnabled} clk=${v.isClickable}]")
                            }
                            if (v is ViewGroup) for (i in 0 until v.childCount) dump(v.getChildAt(i), depth + 1, count)
                        }
                        dump(row, 0, intArrayOf(0))
                    } catch (_: Throwable) {}
                    LockIslandHook.diag(sb.toString().take(1800))
                    return false
                }
                val enabled = btn.isEnabled
                val clickable = btn.isClickable
                val clicked = try {
                    val prevSound = btn.isSoundEffectsEnabled
                    btn.isSoundEffectsEnabled = false
                    try { btn.performClick() } finally { try { btn.isSoundEffectsEnabled = prevSound } catch (_: Throwable) {} }
                } catch (_: Throwable) { false }
                LockIslandHook.diag("recorder: ctrl $idName clicked=$clicked enabled=$enabled clickable=$clickable cls=${btn.javaClass.simpleName}")
                lastSignature = ""
                handler.postDelayed({ tickSafe() }, 140)
                handler.postDelayed({ tickSafe() }, 420)
                return clicked
            } catch (t: Throwable) {
                LockIslandHook.diag("recorder: ctrl $idName failed: ${t.message}")
            }
            return false
        }

        private class LiveGeom {
            var leafBottom = -1
            var parentBottom = -1
            var kgBottom = -1
            var stackTop = -1
            var visibleBottom = -1
            var clockLeaf = -1
            var clockBox = -1
        }

        /**
         * 找到锁屏时钟容器：真机 MagicOS 11 上类名不是 ClockViewParent，但资源 id 稳定为
         * com.android.systemui:id/clock_view_container（uiautomator 实测 bounds [84,309][1196,1381]）。
         */
        private fun dumpClockCandidates(panel: ViewGroup) {
            try {
                val sb = StringBuilder("live: clocktree")
                fun walk(v: View, depth: Int, inClock: Boolean) {
                    if (depth > 9) return
                    val idName = try {
                        if (v.id != 0) {
                            val r = v.resources.getResourceEntryName(v.id)
                            val pkg = v.resources.getResourcePackageName(v.id)
                            "$pkg:id/$r"
                        } else ""
                    } catch (_: Throwable) { "" }
                    val cls = v.javaClass.name
                    val isClock = inClock || idName.contains("clock", true) || cls.contains("Clock", true)
                    if (isClock && depth <= 7 && sb.length < 3500) {
                        val loc = IntArray(2); v.getLocationOnScreen(loc)
                        val txt = if (v is android.widget.TextView) " t=\"${v.text}\" ts=${v.textSize}" else ""
                        sb.append("\n  d=$depth id=$idName cls=$cls vis=${v.visibility} wh=${v.width}x${v.height} loc=${loc[0]},${loc[1]} sc=${v.scaleX}/${v.scaleY} tr=${v.translationX}/${v.translationY} piv=${v.pivotX}/${v.pivotY}$txt")
                    }
                    if (v is ViewGroup) {
                        val n = v.childCount.coerceAtMost(30)
                        for (i in 0 until n) walk(v.getChildAt(i), depth + 1, isClock)
                    }
                }
                walk(panel, 0, false)
                LockIslandHook.diag(sb.toString())
            } catch (_: Throwable) {}
        }

        /** 通过布局 top 链计算未变换的时钟基线顶边，忽略模块自身的 scale/translationY，避免反馈漂移导致时钟越缩越往上压日期 */
        private fun clockLayoutTopInPanel(v: View, panel: View): Int {
            var y = 0
            var cur: View? = v
            while (cur != null && cur !== panel) {
                y += cur.top
                cur = cur.parent as? View
            }
            return y
        }

        private fun findClockBox(panel: ViewGroup): View? {
            // 关键：优先 clock_view_container（仅包含大时钟数字的 ClockViewLayout），
            // 不能命中外层 keyguard_clock_container（它把顶部日期/农历一起包含，缩小时会把日期拉下来且数字仍压卡片）。
            // 每次按优先级重新查找，避免早期布局未完成时缓存了外层容器。
            val names = listOf("clock_view_container", "clock_view", "keyguard_clock_view", "keyguard_clock_container")
            for (n in names) {
                val id = try { ctx.resources.getIdentifier(n, "id", "com.android.systemui") } catch (_: Throwable) { 0 }
                if (id == 0) continue
                val v = try { panel.findViewById<View>(id) } catch (_: Throwable) { null }
                if (v != null && v.width > 0 && v.height > 0 && v.visibility == View.VISIBLE) {
                    if (clockBoxRef?.get() !== v) clockBoxRef = java.lang.ref.WeakReference(v)
                    return v
                }
            }
            return null
        }

        /** 找到真正承载大号时钟数字的 TimeMinuteWidget；只缩放它，避免系统 KgInfoViewContainer 动画重置 clock_view_container 的 scale */
        private fun findClockDigitsView(box: View): View? {
            var found: View? = null
            fun walk(v: View, depth: Int) {
                if (found != null || depth > 7 || v.visibility != View.VISIBLE) return
                val cls = v.javaClass.name
                if (cls.contains("TimeMinuteWidget") && v.width > 0 && v.height > 0) {
                    found = v
                    return
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
            try { walk(box, 0) } catch (_: Throwable) {}
            return found
        }

        /** 时钟容器内可见叶节点（时钟数字）的最低点，按容器自身布局坐标计算，不受 scale/translation 影响 */
        private fun clockLeafBottomRel(box: View): Float {
            // 按容器布局坐标（不含 scale/translation）求所有可见后代（含 TimeMinuteWidget 等自绘 ViewGroup 自身）的最低点。
            // 之前只统计“叶子节点”，会漏掉 TimeMinuteWidget 这类内部还有子节点但自身才承载大数字的控件，导致低估实际数字底边。
            var best = 0f
            fun walk(v: View, baseY: Float) {
                if (v.visibility != View.VISIBLE) return
                if (v.width > 0 && v.height > 0) {
                    val b = baseY + v.height
                    if (b > best) best = b
                }
                if (v is ViewGroup && v.childCount > 0) {
                    for (i in 0 until v.childCount) {
                        val ch = v.getChildAt(i)
                        walk(ch, baseY + ch.top)
                    }
                }
            }
            try {
                if (box is ViewGroup) {
                    for (i in 0 until box.childCount) {
                        val ch = box.getChildAt(i)
                        walk(ch, ch.top.toFloat())
                    }
                }
            } catch (_: Throwable) {}
            val fallback = box.height.toFloat()
            return if (best > dpf(40f)) best else fallback
        }

        private fun measureLiveGeom(panel: ViewGroup, pLoc: IntArray): LiveGeom {
            val g = LiveGeom()
            val panelH = panel.height.coerceAtLeast(1)
            fun bottomOf(v: View): Int {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                return loc[1] - pLoc[1] + v.height
            }
            fun leafBottomOf(rootView: View): Int {
                var best = -1
                fun walkLeaf(x: View) {
                    if (x.visibility != View.VISIBLE) return
                    if (x is ViewGroup && x.childCount > 0) {
                        for (i in 0 until x.childCount) walkLeaf(x.getChildAt(i))
                    } else if (x.width > 0 && x.height > 0) {
                        val b = bottomOf(x)
                        if (b > best) best = b
                    }
                }
                try { walkLeaf(rootView) } catch (_: Throwable) {}
                return best
            }
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE) return
                val name = v.javaClass.name
                if (name == LockIslandHook.CLOCK_VIEW_PARENT_CLASS && v.width > 0 && v.height > 0) {
                    val b = bottomOf(v)
                    if (b > g.parentBottom) g.parentBottom = b
                    val lb = leafBottomOf(v)
                    if (lb > g.leafBottom) g.leafBottom = lb
                } else if (name == LockIslandHook.KG_INFO_CONTAINER_CLASS && v.width > 0 && v.height > 0) {
                    val b = bottomOf(v)
                    if (b > g.kgBottom) g.kgBottom = b
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            try { walk(panel) } catch (_: Throwable) {}
            try {
                val box = findClockBox(panel)
                if (box != null) {
                    val bb = bottomOf(box)
                    if (bb in 1 until panelH) g.clockBox = bb
                    val lb = leafBottomOf(box)
                    if (lb in 1 until panelH && (g.clockBox < 0 || lb <= g.clockBox + 2)) g.clockLeaf = lb
                }
            } catch (_: Throwable) {}
            try {
                if (stack.width > 0 && stack.height > 0) {
                    val loc = IntArray(2)
                    stack.getLocationOnScreen(loc)
                    g.stackTop = loc[1] - pLoc[1]
                }
            } catch (_: Throwable) {}
            // 可见时钟底边：叶节点底边 / ClockViewParent 布局底边 / KgInfoViewContainer 底边 三者的最小合理正值。
            // v1.0.0 直接取 ClockViewParent 布局底边（540dp），但其包含大片透明区域（实际数字底边约 362dp），
            // 导致大卡顶边被算到屏幕下部、卡片被压到最底部并盖住手电筒/相机按钮。
            val cands = ArrayList<Int>(5)
            if (g.clockLeaf in 1 until panelH) cands.add(g.clockLeaf)
            if (g.clockBox in 1 until panelH) cands.add(g.clockBox)
            if (g.leafBottom in 1 until panelH) cands.add(g.leafBottom)
            if (g.parentBottom in 1 until panelH) cands.add(g.parentBottom)
            if (g.kgBottom in 1 until panelH) cands.add(g.kgBottom)
            g.visibleBottom = if (cands.isEmpty()) -1 else cands.min()
            return g
        }

        /**
         * 大卡定位（v1.0.1 重写）：
         *  - 底边锚定在底部快捷按钮（手电筒/相机）上沿 - 14dp：不压快捷按钮、不贴屏幕底；
         *  - 顶边不高于时钟可见底边 + 12dp；高度 = min(卡片期望高度, 可用高度)；
         *  - 可用高度不足 280dp 时保持底边不动、放宽顶边以最多容纳 320dp 高度。
         */
        private fun positionLiveCard(animateWidgets: Boolean = false) {
            val holder = liveHolder ?: return
            val panel = panelRoot() ?: return
            val panelW = panel.width.takeIf { it > 0 } ?: stack.width
            val panelH = panel.height.takeIf { it > 0 } ?: return
            if (panelW <= 0 || panelH <= 0) return
            val pLoc = IntArray(2)
            panel.getLocationOnScreen(pLoc)
            var anchorTop = -1
            for (a in listOf(leftShortcut, rightShortcut)) {
                if (a != null && a.isAttachedToWindow && a.width > 0 && a.height > 0) {
                    val aLoc = IntArray(2)
                    a.getLocationOnScreen(aLoc)
                    val t = aLoc[1] - pLoc[1]
                    if (t > (panelH * 0.55f).toInt() && (anchorTop < 0 || t < anchorTop)) anchorTop = t
                }
            }
            // v1.3.0 回退原内联样式：毛玻璃大卡悬浮在锁屏时钟与底部快捷按钮之间，不再铺满整屏
            // v1.5.0 导航卡改为极窄边框全幅地图，左右只留 5dp 缝隙
            val boundIdNow = livePanel?.currentBoundId()
            val boundIsNav = boundIdNow != null && liveCards.firstOrNull { it.id == boundIdNow }?.let { naviPackageOf(it) != null } == true
            val side = if (boundIsNav) dp(5) else dp(14)
            val cardW = (panelW - side * 2).coerceAtLeast(dp(300))
            val bottomLimit = if (anchorTop > 0) anchorTop - dp(10) else panelH - dp(84)
            val minClockTop = dp(132)
            val desiredDp = livePanel?.preferredHeightDp() ?: 340
            val maxH = (bottomLimit - minClockTop - dp(10)).coerceAtLeast(dp(250))
            val cardH = dp(desiredDp).coerceAtMost(maxH).coerceAtLeast(dp(240))
            val cardTop = (bottomLimit - cardH).coerceAtLeast(minClockTop)
            // v1.3.30 先让原生锁屏小组件随卡片顶边上移，再把小部件顶边作为时钟缩放的下边界，三者联动
            var dockTopPanel = Float.NaN
            try { dockTopPanel = updateKeyguardWidgetDock(cardTop, pLoc[1], animateWidgets) } catch (_: Throwable) {}

            val lp = holder.layoutParams as? FrameLayout.LayoutParams
            if (lp == null || lp.width != cardW || lp.height != cardH || lp.topMargin != cardTop || lp.leftMargin != side) {
                holder.layoutParams = FrameLayout.LayoutParams(cardW, cardH).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = side
                    topMargin = cardTop
                }
                holder.requestLayout()
            }
            liveCardW = cardW
            liveCardTop = cardTop
            liveCardH = cardH

            // 计算原生时钟避让比例：大卡（导航）越高，锁屏时钟数字越向日期与卡片之间自动缩小/上移
            var target = 1f
            var shift = 0f
            var dbg = ""
            try {
                val box = findClockBox(panel)
                if (box != null && box.width > 0 && box.height > 0) {
                    val d = findClockDigitsView(box) ?: box
                    // v1.3.17 基线只取布局 top（不受模块已应用的 scale/translationY 影响），避免切换媒体页/普通锁屏后基线累积漂移
                    val dBaseTop = clockLayoutTopInPanel(d, panel).toFloat()
                    val dH = d.height.coerceAtLeast(1).toFloat()
                    val topLimit = dp(128).toFloat()          // 顶部日期行下方留白后的时钟数字顶边上限
                    // 有原生小部件联动时：时钟下边界改为小部件上移后的顶边；无小部件时沿用卡片顶边
                    val bottomLimitClock = if (dockTopPanel.isFinite()) dockTopPanel - dp(9) else cardTop.toFloat() - dp(10)
                    val availH = (bottomLimitClock - topLimit).coerceAtLeast(dp(60).toFloat())
                    val rawTarget = availH / dH
                    target = rawTarget.coerceIn(if (dockTopPanel.isFinite()) 0.28f else 0.48f, 1f)
                    if (target > 0.96f) target = 1f
                    shift = if (target < 1f) (topLimit - dBaseTop) else 0f
                    dbg = " box=${box.width}x${box.height} digits=${d.javaClass.simpleName}:${d.width}x${d.height} dTop=$dBaseTop ty=${d.translationY} sy=${d.scaleY} rawTarget=$rawTarget availH=$availH"
                    if (lastClockDiagSig != dbg) {
                        lastClockDiagSig = dbg
                        LockIslandHook.diag("live: clockdbg$dbg cardTop=$cardTop target=$target shift=$shift")
                    }
                }
            } catch (_: Throwable) {}
            clockCompactTarget = target
            clockCompactShift = shift

            val dens = ctx.resources.displayMetrics.density
            val sig = "inline panel=${panelW}x$panelH side=$side card=${cardW}x$cardH top=$cardTop bottom=$bottomLimit clockScale=$target"
            if (sig != lastLiveGeomSig) {
                lastLiveGeomSig = sig
                LockIslandHook.diag("live: geom $sig")
            }
        }

        /** v1.3.20 普通锁屏紧凑时钟 -> 媒体锁屏原生时钟的单元素连续过渡：等系统真正换上媒体时钟视图后再从旧紧凑态淡入放大到自然态 */
        private fun applyClockHandoffAnimation(retry: Int) {
            if (!clockHandoffPending) return
            val panel = panelRoot()
            val box = panel?.let { findClockBox(it) }
            val c = if (box != null) (findClockDigitsView(box) ?: box) else null
            val old = pageHiddenClock
            // v1.3.20 关键：系统换页需要几百毫秒，旧 TimeMinuteWidget 仍挂在原处时绝不能把它当成新媒体时钟（否则会把 0.64/-33 当成自然态写回时钟基线，时间永久缩水）
            val sameOld = c == null || (old != null && c === old) || c.parent == null
            if (sameOld) {
                if (retry < 24) {
                    handler.postDelayed({ applyClockHandoffAnimation(retry + 1) }, 110L)
                } else {
                    clockHandoffPending = false
                    LockIslandHook.diag("live: clock handoff timeout (new clock view not found, retry=$retry)")
                    restoreClockNaturalHard(animate = false, reason = "handoff-timeout")
                }
                return
            }
            val fromScale = clockHandoffScale.coerceIn(0.46f, 1.02f)
            val fromShift = clockHandoffShift
            clockHandoffPending = false
            try {
                // 旧普通锁屏时钟还原为自然态（1.0/0），下次切回普通锁屏不会再停留在紧凑缩放
                if (old != null && old !== c) {
                    old.animate().cancel()
                    old.scaleX = 1f
                    old.scaleY = 1f
                    old.translationX = 0f
                    old.translationY = 0f
                    old.alpha = 1f
                    old.pivotX = old.width / 2f
                    old.pivotY = old.height / 2f
                }
                // 新媒体时钟视图刚从系统换入：它的自然态就是 1.0/0；若系统自身带有过渡值则夹紧，绝不继承旧视图紧凑基线
                val rawSx = c.scaleX
                val rawSy = c.scaleY
                val rawTy = c.translationY
                val origSx = if (rawSx in 0.9f..1.1f) rawSx else 1f
                val origSy = if (rawSy in 0.9f..1.1f) rawSy else 1f
                val origTx = if (Math.abs(c.translationX) < dp(8)) c.translationX else 0f
                val origTy = if (Math.abs(rawTy) < dp(8)) rawTy else 0f
                val origAlpha = 1f
                val origPivotX = c.pivotX
                val origPivotY = c.pivotY
                pageHiddenClock = c
                clockCompactApplied = false
                clockCompactScaleApplied = 1f
                clockCompactShiftApplied = 0f
                clockOrigSx = origSx
                clockOrigSy = origSy
                clockOrigTx = origTx
                clockOrigTy = origTy
                clockOrigAlpha = origAlpha
                clockOrigPivotX = origPivotX
                clockOrigPivotY = origPivotY
                clockNaturalRestoreUntil = 0L
                c.animate().cancel()
                c.pivotX = c.width / 2f
                c.pivotY = 0f
                c.scaleX = fromScale
                c.scaleY = fromScale
                c.translationX = 0f
                c.translationY = fromShift
                c.alpha = 0.55f
                c.animate().alpha(origAlpha).scaleX(origSx).scaleY(origSy).translationX(origTx).translationY(origTy)
                    .setDuration(340L).setInterpolator(islandSpringSettle)
                    .withEndAction { clockNaturalRestoreUntil = 0L }.start()
                lastClockAppliedScale = origSx
                lastClockAppliedShift = origTy
                LockIslandHook.diag("live: clock handoff -> system style (${c.javaClass.simpleName}) from=$fromScale/$fromShift to=$origSx/$origTy retry=$retry")
            } catch (_: Throwable) {}
        }

        /** v1.3.20 兜底把当前锁屏时钟恢复为系统自然态（1.0 / 0 位移 / 不透明），并修正被污染的时钟基线 */
        private fun restoreClockNaturalHard(animate: Boolean, reason: String) {
            try {
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (animate && nowMs < clockNaturalRestoreUntil) return
                val panel = panelRoot() ?: return
                val box = findClockBox(panel) ?: return
                val c = findClockDigitsView(box) ?: box
                val old = pageHiddenClock
                if (old != null && old !== c && old.parent != null) {
                    old.animate().cancel()
                    old.scaleX = 1f
                    old.scaleY = 1f
                    old.translationX = 0f
                    old.translationY = 0f
                    old.alpha = 1f
                }
                val fromSx = c.scaleX
                val fromSy = c.scaleY
                val fromTy = c.translationY
                val fromAl = c.alpha
                val bad = Math.abs(fromSx - 1f) > 0.004f || Math.abs(fromSy - 1f) > 0.004f ||
                    Math.abs(fromTy) > 0.8f || Math.abs(c.translationX) > 0.8f || fromAl < 0.98f
                c.animate().cancel()
                if (bad) {
                    if (animate) {
                        clockNaturalRestoreUntil = nowMs + 340L
                        c.animate().alpha(1f).scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                            .setDuration(280L).setInterpolator(islandSpringSettle)
                            .withEndAction {
                                if (!liveWindowOpen && !expanded) {
                                    try { c.pivotX = clockOrigPivotX; c.pivotY = clockOrigPivotY } catch (_: Throwable) {}
                                }
                            }.start()
                    } else {
                        clockNaturalRestoreUntil = 0L
                        c.alpha = 1f
                        c.scaleX = 1f
                        c.scaleY = 1f
                        c.translationX = 0f
                        c.translationY = 0f
                        // v1.3.23 瞬时复位时把 pivot 也还原为自然中心，给系统原生过渡一个完全干净的基线
                        val pvx = if (clockOrigPivotX > 0f && clockOrigPivotX <= c.width + 1) clockOrigPivotX else c.width / 2f
                        val pvy = if (clockOrigPivotY > 0f && clockOrigPivotY <= c.height + 1) clockOrigPivotY else c.height / 2f
                        try { c.pivotX = pvx; c.pivotY = pvy } catch (_: Throwable) {}
                    }
                    LockIslandHook.diag("live: clock natural restore ($reason) from=$fromSx/$fromTy alpha=$fromAl -> 1.0/0")
                }
                pageHiddenClock = c
                clockCompactApplied = false
                clockCompactScaleApplied = 1f
                clockCompactShiftApplied = 0f
                clockOrigSx = 1f
                clockOrigSy = 1f
                clockOrigTx = 0f
                clockOrigTy = 0f
                clockOrigAlpha = 1f
                clockOrigPivotX = c.width / 2f
                clockOrigPivotY = c.height / 2f
                lastClockAppliedScale = 1f
                lastClockAppliedShift = 0f
                lastClockScaleLog = ""
            } catch (_: Throwable) {}
        }

        /** v1.3.20 仅在空闲锁屏态发现时钟仍停留在紧凑缩放/位移时兜底恢复，正常系统动画期间不干预 */
        private fun maybeRestoreClockIdle(reason: String, animate: Boolean = true) {
            try {
                if (liveWindowOpen || animatingLive || liveMorphActive || expanded || clockHandoffPending) return
                if (android.os.SystemClock.elapsedRealtime() < clockNaturalRestoreUntil) return
                if (Island.isInMusicKeyguardMode() || LockIslandHook.statusBarState != 1) return
                val panel = panelRoot() ?: return
                val box = findClockBox(panel) ?: return
                val c = findClockDigitsView(box) ?: box
                val curBad = Math.abs(c.scaleX - 1f) > 0.01f || Math.abs(c.translationY) > 1.5f || c.alpha < 0.96f
                val trackedBad = clockCompactApplied || Math.abs(clockCompactScaleApplied - 1f) > 0.01f ||
                    Math.abs(clockCompactShiftApplied) > 1.5f
                if (trackedBad || (c === pageHiddenClock && curBad)) {
                    restoreClockNaturalHard(animate, reason)
                }
            } catch (_: Throwable) {}
        }

        /** v1.3.0 内联大卡展开时抬高/缩小原生锁屏时钟让位；关闭时还原（不再隐藏原生时钟/日期/快捷键） */
        private fun setPageSystemClockHidden(hide: Boolean) {
            val panel = panelRoot() ?: return
            val box = findClockBox(panel) ?: return
            val targetView = findClockDigitsView(box) ?: box
            val c = pageHiddenClock?.takeIf { it.parent != null && it.isAttachedToWindow && it === targetView }
                ?: targetView
            var switchedClock = false
            var switchFromScale = lastClockAppliedScale
            var switchFromShift = lastClockAppliedShift
            if (pageHiddenClock !== c) {
                // v1.3.18 时钟视图在媒体样式(ClockViewLayout)与普通样式(TimeMinuteWidget)间切换时：
                // 还原旧视图前记住刚刚应用的缩放/位移，新视图从旧样式状态连续过渡到新目标，避免时间区域大小瞬间跳变。
                val old = pageHiddenClock
                if (old != null) {
                    if (clockCompactApplied) {
                        switchFromScale = clockCompactScaleApplied
                        switchFromShift = clockCompactShiftApplied
                    } else if (old.isAttachedToWindow) {
                        switchFromScale = old.scaleX.coerceIn(0.46f, 1.05f)
                        switchFromShift = old.translationY
                    }
                    try {
                        old.animate().cancel()
                        old.scaleX = clockOrigSx
                        old.scaleY = clockOrigSy
                        old.translationX = clockOrigTx
                        old.translationY = clockOrigTy
                        old.alpha = clockOrigAlpha
                        old.pivotX = clockOrigPivotX
                        old.pivotY = clockOrigPivotY
                    } catch (_: Throwable) {}
                }
                switchedClock = old != null && old !== c
                pageHiddenClock = c
                clockCompactApplied = false
                clockCompactScaleApplied = 1f
                clockCompactShiftApplied = 0f
                clockOrigSx = c.scaleX
                clockOrigSy = c.scaleY
                clockOrigTx = c.translationX
                clockOrigTy = c.translationY
                clockOrigAlpha = c.alpha
                clockOrigPivotX = c.pivotX
                clockOrigPivotY = c.pivotY
            }
            try {
                if (hide) {
                    val target = clockCompactTarget.coerceIn(0.28f, 1f)
                    val shift = clockCompactShift
                    if (!clockCompactApplied || Math.abs(clockCompactScaleApplied - target) > 0.002f ||
                        Math.abs(clockCompactShiftApplied - shift) > 0.8f) {
                        clockNaturalRestoreUntil = 0L
                        c.animate().cancel()
                        // 直接缩放/移动大号数字控件本身（TimeMinuteWidget），避免被系统 clock_view_container 动画重置
                        c.pivotX = c.width / 2f
                        c.pivotY = 0f
                        if (switchedClock) {
                            // 从上一个时钟样式的避让状态出发（保留位置/尺寸连续性），再平滑到新目标
                            c.scaleX = switchFromScale
                            c.scaleY = switchFromScale
                            c.translationY = switchFromShift
                            c.alpha = 0.55f
                            c.animate().alpha(1f).scaleX(target).scaleY(target).translationY(shift)
                                .setDuration(320L).setInterpolator(islandSpringSettle).start()
                            LockIslandHook.diag("live: clock cross-style from=${switchFromScale}/${switchFromShift} -> $target/$shift")
                        } else {
                            c.alpha = 1f
                            c.animate().scaleX(target).scaleY(target).translationY(shift)
                                .setDuration(280L).setInterpolator(islandSpringSettle).start()
                        }
                        clockCompactApplied = true
                        clockCompactScaleApplied = target
                        clockCompactShiftApplied = shift
                        lastClockAppliedScale = target
                        lastClockAppliedShift = shift
                        val msg = "live: clock compact scale=$target shift=$shift"
                        if (msg != lastClockScaleLog) { lastClockScaleLog = msg; LockIslandHook.diag(msg) }
                    }
                } else {
                    if (clockCompactApplied) {
                        // v1.3.20 基线自检：若历史基线误存成紧凑态(0.64/-33)，还原目标强制回系统自然态，避免时间永久缩水
                        val naturalOrigSx = if (clockOrigSx < 0.9f) 1f else clockOrigSx
                        val naturalOrigSy = if (clockOrigSy < 0.9f) 1f else clockOrigSy
                        val naturalOrigTy = if (Math.abs(clockOrigTy) > dp(20)) 0f else clockOrigTy
                        clockNaturalRestoreUntil = android.os.SystemClock.elapsedRealtime() + 320L
                        c.animate().cancel()
                        c.animate().scaleX(naturalOrigSx).scaleY(naturalOrigSy)
                            .translationX(clockOrigTx).translationY(naturalOrigTy).alpha(clockOrigAlpha)
                            .setDuration(280L).setInterpolator(islandSpringSettle)
                            .withEndAction {
                                clockNaturalRestoreUntil = 0L
                                if (!clockCompactApplied) {
                                    try { c.pivotX = clockOrigPivotX; c.pivotY = clockOrigPivotY } catch (_: Throwable) {}
                                }
                            }.start()
                        LockIslandHook.diag("live: clock restore scale=$clockOrigSx")
                        clockCompactApplied = false
                        clockCompactScaleApplied = 1f
                        clockCompactShiftApplied = 0f
                        lastClockAppliedScale = clockOrigSx
                        lastClockAppliedShift = clockOrigTy
                        lastClockScaleLog = ""
                    }
                }
            } catch (_: Throwable) {}
        }

        /**
         * v1.2.7 全屏页展开时隐藏原锁屏所有原生分支（时钟/日期/快捷按钮/AOD 图标/杂志锁屏提示等），
         * 只保留全屏页本身与“其它服务”胶囊所在路径；关闭时恢复。避免与系统锁屏重合、误触。
         */
        private fun applyNativeKeyguardHidden() {
            val panel = panelRoot() ?: return
            val live = liveRoot ?: return
            val keep = HashSet<View>()
            fun mark(v: View?) {
                var x: View? = v
                while (x != null) { keep.add(x); x = x.parent as? View }
            }
            // 常规亮屏锁屏保留原生快捷按钮（手电筒/相机）；AOD/熄屏态仍隐藏，避免与 AOD 快捷图标重合
            val keepShortcuts = screenInteractive
            if (keepShortcuts) {
                // 从 AOD 切回亮屏锁屏时恢复之前被隐藏的快捷按钮
                val itR = pageHiddenBranches.iterator()
                while (itR.hasNext()) {
                    val pair = itR.next()
                    var under = false
                    var x: View? = pair.first
                    while (x != null) {
                        if (x === leftShortcut || x === rightShortcut) { under = true; break }
                        x = x.parent as? View
                    }
                    if (under) {
                        try { pair.first.visibility = pair.second } catch (_: Throwable) {}
                        itR.remove()
                    }
                }
            }
            mark(live)
            mark(root)
            if (keepShortcuts) {
                mark(leftShortcut)
                mark(rightShortcut)
            }
            // 清理已脱离的隐藏记录
            val it = pageHiddenBranches.iterator()
            while (it.hasNext()) {
                val v = it.next().first
                if (v.parent == null) it.remove()
            }
            var added = 0
            var reShown = 0
            fun walk(v: View) {
                if (v === live || v === root || (keepShortcuts && (v === leftShortcut || v === rightShortcut))) return
                if (v in keep) {
                    if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                    return
                }
                val existing = pageHiddenBranches.firstOrNull { it.first === v }
                if (existing != null) {
                    if (v.visibility != View.INVISIBLE) {
                        v.visibility = View.INVISIBLE
                        reShown++
                    }
                    return
                }
                if (v.visibility != View.GONE) {
                    val orig = v.visibility
                    if (orig != View.INVISIBLE) {
                        pageHiddenBranches.add(v to orig)
                        try { v.animate().cancel() } catch (_: Throwable) {}
                        v.visibility = View.INVISIBLE
                        added++
                    }
                }
            }
            try { walk(panel) } catch (_: Throwable) {}
            if (added > 0 || reShown > 0) {
                LockIslandHook.diag("live: native keyguard hidden added=$added reShown=$reShown total=${pageHiddenBranches.size}")
            }
        }

        private fun restoreNativeKeyguardHidden() {
            if (pageHiddenBranches.isEmpty()) return
            val n = pageHiddenBranches.size
            for ((v, vis) in pageHiddenBranches) {
                try { v.visibility = vis } catch (_: Throwable) {}
            }
            pageHiddenBranches.clear()
            LockIslandHook.diag("live: native keyguard restored count=$n")
        }

        private fun hideNativeKeyguardDate() {
            val p = panelRoot() ?: return
            if (pageHiddenDateViews.isNotEmpty()) {
                val it0 = pageHiddenDateViews.iterator()
                while (it0.hasNext()) { val v = it0.next().first; if (v.parent == null) it0.remove() }
                if (pageHiddenDateViews.isNotEmpty()) return
            }
            val live = liveRoot
            val maxTop = dp(280)
            val found = ArrayList<View>()
            val dateRe = Regex("\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日")
            fun walk(v: View) {
                if (live != null && v === live) return
                if (v is TextView && v.visibility == View.VISIBLE) {
                    val txt = v.text?.toString()?.trim().orEmpty()
                    if (txt.isNotEmpty() && dateRe.containsMatchIn(txt)) {
                        val loc = IntArray(2)
                        v.getLocationOnScreen(loc)
                        if (loc[1] in 0 until maxTop) found.add(v)
                    }
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            try { walk(p) } catch (_: Throwable) {}
            var added = 0
            for (v in found) {
                if (pageHiddenDateViews.any { it.first === v }) continue
                pageHiddenDateViews.add(v to v.alpha)
                try {
                    v.animate().cancel()
                    v.alpha = 0f
                    added++
                    LockIslandHook.diag("live: page hide native date ${v.javaClass.simpleName} id=${try { ctx.resources.getResourceEntryName(v.id) } catch (_: Throwable) { "?" }}")
                } catch (_: Throwable) {}
            }
            if (added == 0 && found.isEmpty() && pageHiddenDateViews.isEmpty()) {
                // 只在首次没找到时记录，避免刷屏
            }
        }

        private fun restoreNativeKeyguardDate() {
            if (pageHiddenDateViews.isEmpty()) return
            val n = pageHiddenDateViews.size
            for ((v, a) in pageHiddenDateViews) {
                try {
                    v.animate().cancel()
                    v.alpha = a
                } catch (_: Throwable) {}
            }
            pageHiddenDateViews.clear()
            LockIslandHook.diag("live: page restore native date count=$n")
        }

        /** 下滑手势隐藏底部胶囊；隐藏后除非 restoreCapsuleFromSwipe 否则 tick 不再显示 */
        private fun hideCapsuleBySwipe(immediate: Boolean = false) {
            liveCapsuleHidden = true
            val r = root ?: return
            val host = capsuleHost
            r.animate().cancel()
            if (immediate) {
                r.alpha = 0f
                r.translationY = dpf(16f)
                r.visibility = View.GONE
                host?.visibility = View.GONE
            } else {
                r.animate()
                    .alpha(0f)
                    .translationY(dpf(16f))
                    .setDuration(140L)
                    .setInterpolator(easeInOut)
                    .withEndAction {
                        if (liveCapsuleHidden) {
                            r.visibility = View.GONE
                            host?.visibility = View.GONE
                        }
                    }
                    .start()
            }
            LockIslandHook.diag("live: swipe-down -> capsule hidden")
        }

        private fun restoreCapsuleFromSwipe() {
            liveCapsuleHidden = false
            lastLiveCapsuleSig = ""
            val r = root ?: return
            r.animate().cancel()
            r.alpha = 1f
            r.translationY = 0f
            r.visibility = View.VISIBLE
            capsuleHost?.visibility = View.VISIBLE
        }

        private fun refreshLiveGlass() {
            try { livePanel?.card?.refreshGlass(true) } catch (_: Throwable) {}
        }

        /** v1.2.7 计算底部胶囊 -> 全屏页的连续缩放/位移起点（ColorOS 锁屏岛式无缝缩放） */
        /** 记录底部胶囊的屏幕矩形，作为展开扩散起点与下滑收起终点 */
        /** 计算某个视图到 panel 的总缩放（含祖先变换），用于还原真实屏幕矩形 */
        private fun effectiveScaleTo(v: View, panel: View?, includeSelf: Boolean = true): FloatArray {
            var sx = 1f
            var sy = 1f
            var cur: View? = if (includeSelf) v else v.parent as? View
            while (cur != null) {
                sx *= cur.scaleX
                sy *= cur.scaleY
                if (cur === panel) break
                cur = cur.parent as? View
            }
            return floatArrayOf(sx, sy)
        }

        /** 记录底部胶囊的屏幕矩形（v1.3.12 取真实可见胶囊视图 692x175，而不是含 pageDots 留白的 692x196 容器），作为形变终点 */
        private fun captureCapsuleMorphRect(panel: ViewGroup) {
            try {
                val front = capsule
                val back = backCapsule
                val candidates = listOfNotNull(front, back, capsuleHost, root)
                val c = candidates.firstOrNull {
                    it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 && it.isAttachedToWindow && it.alpha > 0.05f
                } ?: candidates.firstOrNull { it.width > 0 && it.height > 0 && it.isAttachedToWindow }
                if (c != null) {
                    // v1.3.13 点击瞬间胶囊有按压缩放(0.96)动画，若把它算进形变终点会得到 600x168 而非真实 622x175，
                    // 收尾时卡片与真胶囊错位露出边角；这里先复位胶囊自身按压变换，并只取祖先缩放还原真实布局矩形。
                    if (c === front || c === back) {
                        try {
                            c.animate().cancel()
                            c.scaleX = 1f
                            c.scaleY = 1f
                            c.translationX = 0f
                            c.translationY = 0f
                        } catch (_: Throwable) {}
                    }
                    val loc = IntArray(2)
                    c.getLocationOnScreen(loc)
                    val sc = effectiveScaleTo(c, panel, includeSelf = false)
                    val w = c.width * sc[0]
                    val h = c.height * sc[1]
                    if (w > dp(40) && h > dp(16)) {
                        liveCapsuleW = w
                        liveCapsuleH = h
                        liveCapsuleCx = loc[0] + w / 2f
                        liveCapsuleCy = loc[1] + h / 2f
                        liveCapsuleRectValid = true
                        val src = when (c) {
                            front -> "capsule"
                            back -> "back"
                            capsuleHost -> "host"
                            else -> "root"
                        }
                        LockIslandHook.diag("live: capsule rect src=$src ${w.toInt()}x${h.toInt()} c=${liveCapsuleCx.toInt()},${liveCapsuleCy.toInt()} sc=${sc[0]}/${sc[1]}")
                        return
                    }
                }
            } catch (_: Throwable) {}
            try {
                val ploc = IntArray(2)
                panel.getLocationOnScreen(ploc)
                liveCapsuleW = dpf(198f)
                liveCapsuleH = dpf(50f)
                liveCapsuleCx = ploc[0] + panel.width / 2f
                liveCapsuleCy = ploc[1] + panel.height - dpf(105f)
                liveCapsuleRectValid = true
            } catch (_: Throwable) {}
        }

        /** v1.3.30 扫描锁屏原生小部件 AppWidgetHostView（整窗 + 同进程其它窗口兜底），建立联动记录 */
        private fun scanKeyguardWidgets(force: Boolean = false): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastWidgetScanAt < 450L) return dockedKeyguardWidgets.isNotEmpty()
            lastWidgetScanAt = now
            val panel = panelRoot()
            val found = ArrayList<View>()
            val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<View, Boolean>())
            fun walk(v: View) {
                if (!visited.add(v)) return
                if (v === liveRoot || v === liveHolder || v === root) return
                val cn = v.javaClass.name
                if (cn.contains("AppWidgetHostView")) { found.add(v); return }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            try { (panel?.rootView as? View)?.let { walk(it) } } catch (_: Throwable) {}
            try {
                val wmgCls = Class.forName("android.view.WindowManagerGlobal")
                val inst = wmgCls.getMethod("getInstance").invoke(null)
                val viewsField = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }
                val views = viewsField.get(inst) as? List<*>
                if (views != null) for (rv in views) if (rv is View) walk(rv)
            } catch (_: Throwable) {}
            // 清理已分离/宽度为0的旧记录
            val it = dockedKeyguardWidgets.iterator()
            while (it.hasNext()) {
                val v = it.next()
                if (v.parent == null || !v.isAttachedToWindow) it.remove()
            }
            var added = 0
            for (v in found) {
                if (v.parent == null || v.width <= 0 || v.height <= 0) continue
                if (dockedKeyguardWidgets.none { it === v }) {
                    dockedKeyguardWidgets.add(v)
                    if (!widgetBaseTrans.containsKey(v)) widgetBaseTrans[v] = v.translationY
                    added++
                }
            }
            // 每次扫描都确保祖先不裁剪（收起动画结束后可能已恢复 clip 标记，再次展开需要重新关闭）
            for (v in dockedKeyguardWidgets) ensureWidgetAncestorUnclipped(v)
            // 重新采样原生小部件组基线矩形（屏幕坐标，扣除模块施加的位移）
            var top = Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            for (v in dockedKeyguardWidgets) {
                if (v.parent == null || v.width <= 0 || v.height <= 0 || v.visibility != View.VISIBLE) continue
                val base = widgetBaseTrans[v] ?: 0f
                val applied = v.translationY - base
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                val t = loc[1] - applied
                if (t < top) top = t
                if (t + v.height > bottom) bottom = t + v.height
            }
            if (bottom > 0f) { widgetDockBaseTop = top; widgetDockBaseBottom = bottom }
            if (added > 0) {
                val names = dockedKeyguardWidgets.joinToString(",") { it.javaClass.simpleName }.take(120)
                LockIslandHook.diag("live: widget dock found n=${dockedKeyguardWidgets.size} added=$added classes=$names rect=$top..$bottom")
            } else if (dockedKeyguardWidgets.isEmpty() && !widgetScanWarned) {
                widgetScanWarned = true
                LockIslandHook.diag("live: widget dock scan found none panel=${panel?.javaClass?.name}")
            }
            return dockedKeyguardWidgets.isNotEmpty()
        }

        private fun ensureWidgetAncestorUnclipped(v: View) {
            try {
                var p: android.view.ViewParent? = v.parent
                while (p is ViewGroup) {
                    if (p.parent == null) break // 根窗口无需改 clip
                    val vg = p
                    if (widgetAncestorClips.none { it.first === vg }) {
                        if (vg.clipChildren || vg.clipToPadding) {
                            widgetAncestorClips.add(Triple(vg, vg.clipChildren, vg.clipToPadding))
                            vg.clipChildren = false
                            vg.clipToPadding = false
                        }
                    }
                    p = vg.parent
                }
            } catch (_: Throwable) {}
        }

        private fun restoreWidgetAncestorClips() {
            for ((vg, cc, ctp) in widgetAncestorClips) {
                try { vg.clipChildren = cc; vg.clipToPadding = ctp } catch (_: Throwable) {}
            }
            widgetAncestorClips.clear()
        }

        /**
         * v1.3.30 根据当前卡片顶边把原生锁屏小部件整体上移到卡片上方；返回移动后小部件在 panel 坐标系中的顶边（无小部件返回 NaN）。
         * 与时钟避让共用同一套高度分配：卡片越高 → 小部件越靠上 → 时钟再向上缩放让位，三者联动不重叠。
         */
        private fun updateKeyguardWidgetDock(cardTopPx: Int, panelLocY: Int, animate: Boolean): Float {
            val has = scanKeyguardWidgets(force = animate)
            if (!has || widgetDockBaseBottom <= 0f) return Float.NaN
            val gap = dp(9)
            val cardTopScreen = panelLocY + cardTopPx
            val rawDy = ((cardTopScreen - gap) - widgetDockBaseBottom).coerceAtMost(0f)
            // v1.3.32 超大卡片（如地图导航）：小部件上移幅度过大时改为淡出隐藏，避免挤占时钟把时间压到极小
            val hideForTallCard = rawDy < -dp(150)
            if (hideForTallCard) {
                var changed = false
                if (!widgetsHiddenForLive) {
                    widgetsHiddenForLive = true
                    changed = true
                    LockIslandHook.diag("live: widget dock hide rawDy=$rawDy cardTopScreen=$cardTopScreen base=${widgetDockBaseTop}..${widgetDockBaseBottom}")
                }
                for (v in dockedKeyguardWidgets) {
                    if (v.parent == null) continue
                    val base = widgetBaseTrans[v] ?: 0f
                    val needMove = v.translationY != base || v.alpha != 0f
                    if (!needMove) continue
                    changed = true
                    try {
                        v.animate().cancel()
                        if (animate && v.isAttachedToWindow) {
                            v.animate().alpha(0f).translationY(base).setDuration(220L).setInterpolator(easeOut).start()
                        } else {
                            v.alpha = 0f
                            v.translationY = base
                        }
                    } catch (_: Throwable) {}
                }
                widgetDockTopPanel = Float.NaN
                if (changed) { try { refreshLiveGlass() } catch (_: Throwable) {} }
                return Float.NaN
            }
            if (widgetsHiddenForLive) {
                widgetsHiddenForLive = false
                LockIslandHook.diag("live: widget dock show rawDy=$rawDy cardTopScreen=$cardTopScreen")
                for (v in dockedKeyguardWidgets) {
                    if (v.parent == null) continue
                    try {
                        v.animate().cancel()
                        if (animate && v.isAttachedToWindow) v.animate().alpha(1f).setDuration(220L).start() else v.alpha = 1f
                    } catch (_: Throwable) {}
                }
            }
            var dy = rawDy
            val targetTopScreen = widgetDockBaseTop + dy
            if (targetTopScreen + (widgetDockBaseBottom - widgetDockBaseTop) > cardTopScreen - gap + 1f) {
                dy = (cardTopScreen - gap) - widgetDockBaseBottom
            }
            var changed = false
            for (v in dockedKeyguardWidgets) {
                if (v.parent == null) continue
                val base = widgetBaseTrans[v] ?: 0f
                val target = base + dy
                val needAlpha = v.alpha != 1f
                if (Math.abs(v.translationY - target) < 0.35f && !needAlpha) continue
                changed = true
                try {
                    v.animate().cancel()
                    if (animate && v.isAttachedToWindow) {
                        val a = v.animate().translationY(target).alpha(1f).setDuration(420L).setInterpolator(easeOut)
                        a.start()
                    } else {
                        v.translationY = target
                        v.alpha = 1f
                    }
                } catch (_: Throwable) {}
            }
            if (animate && !widgetDockLogged) {
                widgetDockLogged = true
                LockIslandHook.diag("live: widget dock up dy=$dy base=${widgetDockBaseTop}..${widgetDockBaseBottom} cardTopScreen=$cardTopScreen")
            }
            val topPanel = targetTopScreen - panelLocY
            widgetDockTopPanel = topPanel
            if (changed) {
                try { refreshLiveGlass() } catch (_: Throwable) {}
            }
            return topPanel
        }

        /** v1.3.30 收起/清理后把原生锁屏小部件平滑放回原位，并恢复祖先 clip 设置 */
        private fun restoreKeyguardWidgetsForLive(animate: Boolean = true) {
            val views = ArrayList<View>()
            for (v in dockedKeyguardWidgets) if (v.parent != null) views.add(v)
            var changed = false
            for (v in views) {
                val base = widgetBaseTrans[v] ?: 0f
                if (Math.abs(v.translationY - base) > 0.35f || v.alpha != 1f) changed = true
                try { v.animate().cancel() } catch (_: Throwable) {}
                v.animate().cancel()
                if (animate && v.isAttachedToWindow) {
                    v.animate().translationY(base).alpha(1f).setDuration(300L).setInterpolator(easeOut).start()
                } else {
                    v.translationY = base
                    v.alpha = 1f
                }
            }
            // 保留 dockedKeyguardWidgets / widgetBaseTrans：快速收起后立刻再展开时基线不会错记成动画中间值
            widgetDockTopPanel = Float.NaN
            widgetsHiddenForLive = false
            widgetDockBaseTop = Float.NaN
            widgetDockBaseBottom = Float.NaN
            widgetDockLogged = false
            lastWidgetScanAt = 0L
            if (views.isNotEmpty() && changed) {
                LockIslandHook.diag("live: restore widget dock n=${views.size} animate=$animate")
                try { refreshLiveGlass() } catch (_: Throwable) {}
                handler.postDelayed({ if (!liveWindowOpen) restoreWidgetAncestorClips() }, 420L)
            }
        }

        /** v1.3.11 形变期间隐藏独立的小胶囊：由卡片自身从胶囊矩形弹出/缩回，避免“卡片+小胶囊”两个元素分离 */
        private fun hideCapsuleForMorph() {
            try {
                val r = root ?: return
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
                r.visibility = View.GONE
                animatingCapsule = false
                capsuleAnimDeadline = 0L
                capsuleHost?.let { ch ->
                    ch.animate().cancel()
                    ch.alpha = 1f
                    ch.translationY = 0f
                    ch.scaleX = 1f
                    ch.scaleY = 1f
                    ch.visibility = View.GONE
                }
                resetDeckRestState()
            } catch (_: Throwable) {}
        }

        /** 形变终点与胶囊矩形完全重合后，直接显形真胶囊（不播缩放/淡入，避免视觉上突然冒出） */
        private fun showCapsuleInstantForMorphEnd() {
            try {
                val r = root ?: return
                r.animate().cancel()
                r.alpha = 1f
                r.translationX = 0f
                r.translationY = 0f
                r.scaleX = 1f
                r.scaleY = 1f
                r.visibility = View.VISIBLE
                animatingCapsule = false
                capsuleAnimDeadline = 0L
                capsuleHost?.let { ch ->
                    ch.animate().cancel()
                    ch.alpha = 1f
                    ch.translationY = 0f
                    ch.scaleX = 1f
                    ch.scaleY = 1f
                    ch.visibility = View.VISIBLE
                }
                resetDeckRestState()
                (r.parent as? ViewGroup)?.let { h ->
                    if (h.childCount > 0 && h.getChildAt(h.childCount - 1) !== r) r.bringToFront()
                }
            } catch (_: Throwable) {}
        }

        private fun cancelLiveMorphAnimator() {
            try { liveMorphAnimator?.cancel() } catch (_: Throwable) {}
            liveMorphAnimator = null
        }

        /**
         * v1.3.11 一体化形变核心：m=0 时卡片恰好是底部胶囊的矩形/圆角，m=1 时是完整大卡。
         * 位置、宽高（非等比缩放）、屏幕空间圆角、内容透明度全部由同一个 m 驱动，跟手拖动时实时刷新。
         */
        private fun applyLiveMorph(mRaw: Float) {
            val holder = liveHolder ?: return
            val panel = panelRoot() ?: return
            if (!liveCapsuleRectValid || liveCardW <= 1 || liveCardH <= 1) return
            val m = mRaw.coerceIn(-0.02f, 1.06f)
            liveMorphM = m
            val pLoc = IntArray(2)
            panel.getLocationOnScreen(pLoc)
            val cw = liveCardW.toFloat()
            val ch = liveCardH.toFloat()
            val baseCx = pLoc[0] + dpf(14f) + cw / 2f
            val baseCy = pLoc[1] + liveCardTop + ch / 2f
            val endSx = (liveCapsuleW / cw).coerceIn(0.04f, 1f)
            val endSy = (liveCapsuleH / ch).coerceIn(0.03f, 1f)
            val sx = endSx + (1f - endSx) * m
            val sy = endSy + (1f - endSy) * m
            holder.animate().cancel()
            holder.pivotX = cw / 2f
            holder.pivotY = ch / 2f
            holder.scaleX = sx
            holder.scaleY = sy
            // m>1 为弹出过冲：位移停在静止位置不回弹到下方，只让尺寸轻微过冲
            val posK = (1f - m).coerceAtLeast(0f)
            holder.translationX = (liveCapsuleCx - baseCx) * posK
            holder.translationY = (liveCapsuleCy - baseCy) * posK
            holder.alpha = 1f
            // 屏幕空间圆角：胶囊端半径(capH/2) ↔ 大卡 28dp；除以当前缩放换算成局部椭圆圆角，非等比缩放后仍是正圆角
            val capRadius = liveCapsuleH / 2f
            val mm = m.coerceAtLeast(0f)
            val rScreen = dpf(28f) * mm + capRadius * (1f - mm.coerceAtMost(1f))
            val t = ((m - 0.16f) / 0.58f).coerceIn(0f, 1f)
            val contentA = t * t * (3f - 2f * t)
            try { livePanel?.setMorph(sx, sy, rScreen, contentA) } catch (_: Throwable) {}
            liveMorphActive = true
        }

        /** 结束形变视觉状态：恢复卡片默认裁剪/内容透明度/变换 */
        private fun finishLiveMorphVisual() {
            try { livePanel?.clearMorph() } catch (_: Throwable) {}
            try { immersiveNavi?.setMapHidden(false) } catch (_: Throwable) {}
            val holder = liveHolder
            if (holder != null) {
                holder.animate().cancel()
                holder.scaleX = 1f
                holder.scaleY = 1f
                holder.translationX = 0f
                holder.translationY = 0f
                holder.alpha = 1f
            }
            liveMorphActive = false
            liveMorphM = 1f
        }

        private fun animateLiveMorphTo(
            target: Float,
            durationMs: Long,
            interpolator: android.view.animation.Interpolator,
            end: () -> Unit,
        ) {
            cancelLiveMorphAnimator()
            val start = liveMorphM
            var cancelled = false
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.coerceAtLeast(60L)
                this.interpolator = interpolator
                addUpdateListener { va ->
                    val f = va.animatedValue as Float
                    val v = start + (target - start) * f
                    if (target >= 0.99f) applyLiveMorph(v.coerceIn(-0.02f, 1.06f)) else applyLiveMorph(v.coerceIn(0f, 1f))
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (!cancelled) end()
                    }
                })
            }
            liveMorphAnimator = anim
            anim.start()
        }

        private fun isSelfOrDescendantOf(v: View, ancestor: View): Boolean {
            var cur: View? = v
            while (cur != null) {
                if (cur === ancestor) return true
                cur = cur.parent as? View
            }
            return false
        }

        /** v1.3.15 媒体锁屏上展开内联大卡：把系统原生媒体页（封面/播控面板）平滑收回，只留我们的卡片与底部胶囊 */
        private fun hideNativeMusicPageForLive(animate: Boolean) {
            if (!Island.isInMusicKeyguardMode()) return
            val panel = panelRoot() ?: return
            val pw = panel.width
            val ph = panel.height
            if (pw <= 0 || ph <= 0) return
            val own = listOfNotNull<View>(liveRoot, root, capsuleHost, stack)
            val candidates = ArrayList<View>()
            for (seed in Island.collectNativeMediaViewSeeds()) {
                if (!seed.isAttachedToWindow) continue
                if (own.any { isSelfOrDescendantOf(seed, it) }) continue
                var cur: View? = seed
                var best: View? = null
                while (cur != null) {
                    val c = cur
                    if (c === panel) break
                    if (own.any { isSelfOrDescendantOf(it, c) }) break
                    if (c.width >= pw * 0.72f && c.height >= ph * 0.20f) best = c
                    cur = c.parent as? View
                }
                if (best != null) candidates.add(best)
            }
            // 兜底：类名含 MusicKeyguard 的系统整页容器（含封面背景）
            try {
                val q = ArrayList<View>()
                panel.rootView?.let { q.add(it) }
                var qi = 0
                while (qi < q.size && q.size < 600) {
                    val v = q[qi++]
                    if (v !== panel && v.javaClass.name.contains("musickeyguard", ignoreCase = true) &&
                        v.width >= pw * 0.72f && v.height >= ph * 0.20f &&
                        !own.any { isSelfOrDescendantOf(v, it) || isSelfOrDescendantOf(it, v) }
                    ) candidates.add(v)
                    if (v is ViewGroup) for (i in 0 until v.childCount) q.add(v.getChildAt(i))
                }
            } catch (_: Throwable) {}
            if (candidates.isEmpty()) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastNativeMusicProbeAt > 2000L) {
                    lastNativeMusicProbeAt = now
                    val seeds = Island.collectNativeMediaViewSeeds()
                    LockIslandHook.diag("live: native music page targets none (seeds=${seeds.size} " +
                        seeds.take(8).joinToString(",") { "${it.javaClass.simpleName}(${it.width}x${it.height})" } + ")")
                }
                return
            }
            val targets = candidates.filter { t -> candidates.none { o -> o !== t && isSelfOrDescendantOf(t, o) } }
            var added = false
            for (v in targets) {
                if (nativeMusicHiddenViews.any { it.view === v }) continue
                v.animate().cancel()
                nativeMusicHiddenViews.add(HiddenNativeMusicView(v, v.alpha, v.scaleX, v.scaleY, v.translationY))
                if (animate) {
                    v.animate()
                        .alpha(0f)
                        .scaleX(v.scaleX * 0.94f)
                        .scaleY(v.scaleY * 0.94f)
                        .translationY(v.translationY + dp(54).toFloat())
                        .setDuration(240L)
                        .setInterpolator(easeOut)
                        .start()
                } else {
                    v.alpha = 0f
                    v.scaleX *= 0.94f
                    v.scaleY *= 0.94f
                    v.translationY += dp(54).toFloat()
                }
                added = true
            }
            if (added) {
                LockIslandHook.diag("live: hide native music page n=${targets.size} " +
                    targets.joinToString(",") { "${it.javaClass.simpleName}(${it.width}x${it.height})" } +
                    " animate=$animate")
                try { refreshLiveGlass() } catch (_: Throwable) {}
            }
        }

        /** v1.3.15 把收起的系统原生媒体页放回（卡片收起/熄屏/解锁时调用） */
        private fun restoreNativeMusicPage(animate: Boolean) {
            if (nativeMusicHiddenViews.isEmpty()) return
            val list = ArrayList(nativeMusicHiddenViews)
            nativeMusicHiddenViews.clear()
            for (h in list) {
                val v = h.view
                try { v.animate().cancel() } catch (_: Throwable) {}
                if (animate && v.isAttachedToWindow) {
                    v.animate()
                        .alpha(h.alpha)
                        .scaleX(h.sx)
                        .scaleY(h.sy)
                        .translationY(h.ty)
                        .setDuration(220L)
                        .setInterpolator(easeOut)
                        .start()
                } else {
                    v.alpha = h.alpha
                    v.scaleX = h.sx
                    v.scaleY = h.sy
                    v.translationY = h.ty
                }
            }
            LockIslandHook.diag("live: restore native music page n=${list.size} animate=$animate")
            try { refreshLiveGlass() } catch (_: Throwable) {}
        }

        private fun openLiveWindow(eligible: List<IslandCard>, index: Int) {
            val panel = panelRoot() ?: return
            if (liveWindowOpen || animatingLive) return
            val lr = ensureLiveRoot(panel) ?: return
            val holder = liveHolder ?: return
            liveCards = eligible
            liveIndex = index.coerceIn(0, eligible.size - 1)
            val card = eligible[liveIndex]
            if (card.tier == CardTier.MUSIC || card.media != null) {
                LockIslandHook.diag("live: refuse media custom page -> native music keyguard")
                if (!Island.enterNativeMusicKeyguard()) animateExpandToNative() else onEnteringMusicKeyguard()
                return
            }
            liveWindowOpen = true
            liveStickyOpen = true
            liveStickyCard = card
            liveCapsuleFiltered = false
            notifPriorityUntil = 0L
            notifPriorityReturnId = null
            freshNotifId = null
            freshNotifUntil = 0L
            liveOpenedAt = android.os.SystemClock.elapsedRealtime()
            animatingLive = true
            liveOwnsTouch = false
            liveBlockingOutside = false
            liveSwiping = false
            livePulling = false
            livePullingDown = false
            liveSwipeDetent = false
            liveCapsuleHidden = false
            lastLiveCapsuleSig = ""
            livePrevPinned = pinnedCardId
            livePrevSaved = true
            pinnedCardId = card.id
            val ci = cards.indexOfFirst { it.id == card.id }
            if (ci >= 0) activeCardIndex = ci

            // v1.2.0 全屏实况页：隐藏原通知栈与系统大时钟（页面顶部自绘单行小号时间），保留底部胶囊与快捷按钮
            shouldHideStack = true
            expanded = false
            if (stack.visibility == View.VISIBLE && !animatingCollapse) {
                hideStackKeepRows()
            }
            updateClockAvoidanceState(false, animate = false)
            // 展开动画起点：底部胶囊屏幕位置（必须在底部胶囊被隐藏/切换其它服务之前采集）
            captureCapsuleMorphRect(panel)
            liveSysAnchorRest = Float.NaN
            liveSystemFollow = false
            livePassiveTouch = false
            liveSliderTouch = false
            liveSliderDragging = false
            cancelLiveSystemFollow()
            // v1.6.9 空闲期已预热同一张导航卡：直接复用已画好的地图 Surface，不重新 bind/拆 Surface
            val reusePreloadedNav = livePreloadParked && naviLivePkg(card) != null &&
                livePanel?.currentBoundId() == card.id && livePanel?.isNaviHosted() == true
            livePreloadParked = false
            livePreloadPkg = null
            holder.translationX = 0f
            holder.translationY = 0f
            holder.scaleX = 1f
            holder.scaleY = 1f
            holder.alpha = 1f
            if (reusePreloadedNav) {
                liveNaviHostId = card.id
                livePanel?.update(card, liveIndex, eligible.size)
                LockIslandHook.diag("live: reuse preloaded nav map pkg=${naviLivePkg(card)} card=${card.id}")
            } else {
                livePanel?.bind(card, liveIndex, eligible.size)
            }
            positionLiveCard(animateWidgets = true)
            val anchorRest = findShortcutAnchorTop(panel)
            if (anchorRest > 0) liveSysAnchorRest = anchorRest.toFloat()
            // v1.6.8 先设为 GONE，等 applyLiveMorph(0f) 把卡片缩到胶囊矩形后再显示，避免首帧全尺寸闪一下
            if (Island.isInMusicKeyguardMode()) {
                // v1.3.16 媒体锁屏上展开大卡：直接退出原生音乐锁屏回普通锁屏，由系统收回媒体页并把时间区域切回普通锁屏样式；
                // 收起时若点媒体胶囊则并行重新进入媒体锁屏（恢复媒体页与媒体样式时钟），避免只藏媒体页而时间仍是媒体样式。
                clockHandoffPending = false
                val exited = try { Island.exitNativeMusicKeyguard() } catch (_: Throwable) { false }
                LockIslandHook.diag("live: open on media keyguard -> exit to normal keyguard ok=$exited")
                if (!exited) hideNativeMusicPageForLive(animate = true)
                // 退出音乐锁屏后时钟视图/布局已切换为普通锁屏，重新计算避让几何再应用缩放
                positionLiveCard()
            }
            setPageSystemClockHidden(true)
            handler.postDelayed({
                if (liveWindowOpen && screenInteractive && !animatingLive && !liveMorphActive) {
                    positionLiveCard()
                    setPageSystemClockHidden(true)
                }
            }, 340L)
            // v1.3.11 一体化弹出：隐藏独立小胶囊，卡片本体从胶囊矩形/胶囊圆角/无内容开始弹成大卡
            hideCapsuleForMorph()
            liveMorphActive = true
            liveMorphM = 0f
            applyLiveMorph(0f)
            // 形变期间隐藏常驻地图子表面 alpha（不隐藏 SurfaceView，不销毁 Surface）；子表面不可控时回退旧遮罩
            if (naviLivePkg(card) != null) {
                val mapHidden = try { immersiveNavi?.setMapHidden(true) == true } catch (_: Throwable) { false }
                if (!mapHidden) {
                    try { livePanel?.showMapCover(true) } catch (_: Throwable) {}
                }
            }
            lr.visibility = View.VISIBLE
            // v1.3.12 展开后底部“其它服务”胶囊池：除当前服务外的其它实况/导航/媒体通知胶囊都要显示（媒体点按仍进原生音乐锁屏）
            val othersPool = (cards + eligible).distinctBy { it.id }
                .filter { it.id != card.id && (it.tier == CardTier.MUSIC || it.tier == CardTier.LIVE || it.feed != null) }
            val others = othersPool
            val applyOpenCapsuleFilter = {
                // v1.2.7 全屏页展开后底部不再显示当前服务的小胶囊：
                // 仅有当前服务 → 隐藏底部胶囊；还有其它服务 → 底部只显示其它服务的胶囊
                val host = capsuleHost
                val r = root
                if (r != null && liveWindowOpen) {
                    r.animate().cancel()
                    r.alpha = 1f
                    r.translationY = 0f
                    if (others.isEmpty()) {
                        liveCapsuleFiltered = true
                        lastLiveCapsuleSig = ""
                        r.visibility = View.GONE
                        host?.visibility = View.GONE
                    } else {
                        liveCapsuleFiltered = false
                        cards = others
                        activeCardIndex = 0
                        lastLiveCapsuleSig = ""
                        r.visibility = View.VISIBLE
                        host?.visibility = View.VISIBLE
                        (r.parent as? ViewGroup)?.let { h ->
                            if (h.childCount > 0 && h.getChildAt(h.childCount - 1) !== r) r.bringToFront()
                        }
                        try { renderCurrentCard() } catch (_: Throwable) {}
                    }
                }
            }
            val isNavOpen = card.feed?.type == "nav" || card.live?.isNav == true
            animateLiveMorphTo(1f, if (isNavOpen) 320L else 460L, OvershootInterpolator(if (isNavOpen) 0.45f else 0.72f)) {
                liveMorphM = 1f
                applyLiveMorph(1f)
                finishLiveMorphVisual()
                animatingLive = false
                applyOpenCapsuleFilter()
                refreshLiveGlass()
                try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
            }
            handler.postDelayed({ if (liveWindowOpen) refreshLiveGlass() }, 120L)
            handler.postDelayed({ if (liveWindowOpen) refreshLiveGlass() }, 260L)
            haptic(HapticFeedbackConstants.CONTEXT_CLICK)
            // 以打开流程完成为起点计算防误触窗口，避免页面构建耗时吃掉保护时间
            liveOpenedAt = android.os.SystemClock.elapsedRealtime()
            LockIslandHook.diag("live: open index=$liveIndex/${eligible.size} card=${card.id}")
        }

        /** 收起大卡回到胶囊；auto=true 表示当前实况已结束（tick 自动收起）；onClosed 在形变与真胶囊交接完成后回调 */
        private fun closeLiveWindow(auto: Boolean = false, onClosed: (() -> Unit)? = null) {
            if (!liveWindowOpen && !animatingLive) { onClosed?.invoke(); return }
            val wasOpen = liveWindowOpen
            val startM = if (liveMorphActive && liveMorphM > 0.02f) liveMorphM.coerceIn(0.02f, 1f) else 1f
            restoreKeyguardWidgetsForLive(animate = true)
            liveWindowOpen = false
            liveStickyOpen = false
            liveStickyCard = null
            liveCapsuleFiltered = false
            notifPriorityUntil = 0L
            notifPriorityReturnId = null
            freshNotifId = null
            freshNotifUntil = 0L
            liveOwnsTouch = false
            liveSwiping = false
            livePulling = false
            livePullingDown = false
            liveSwipeDetent = false
            liveForwardToSystem = false
            livePassiveTouch = false
            liveSliderTouch = false
            liveSliderDragging = false
            cancelLiveSystemFollow()
            liveSysAnchorRest = Float.NaN
            try { liveDownEvent?.recycle() } catch (_: Throwable) {}
            liveDownEvent = null
            cancelLiveMorphAnimator()
            // 收起形变期间同样先隐藏地图子表面 alpha（原生玻璃露出，与其它卡片收缩一致）；不可控时回退旧遮罩
            val boundCardPre = livePanel?.currentBoundId()?.let { id -> liveCards.firstOrNull { it.id == id } ?: cards.firstOrNull { it.id == id } }
            if (naviLivePkg(boundCardPre) != null) {
                val mapHidden = try { immersiveNavi?.setMapHidden(true) == true } catch (_: Throwable) { false }
                if (!mapHidden) {
                    try { livePanel?.showMapCover(true) } catch (_: Throwable) {}
                }
            }
            restoreNativeMusicPage(animate = true)
            if (liveEnteringMusicOnClose && clockCompactApplied) {
                // v1.3.23 切回系统媒体页的关键：必须在发起 enterNativeMusicKeyguard() 之前，把普通锁屏时钟的紧凑缩放
                // 瞬时清零（不做 280ms 动画）。系统紧接着会对同一个 TimeMinuteWidget 启动原生「普通钟 -> 媒体紧凑钟」
                // 过渡动画；若这里启动 ViewPropertyAnimator，会和系统动画互相 cancel/抢属性，把系统过渡打断在
                // 「01:39 左置 + 日期右置被裁切」的半程中间态约 0.9 秒。瞬时复位后系统拿到的是自然基线(1.0/0)，
                // 过渡效果与原生直接从锁屏点媒体卡进媒体页一致（约 0.3 秒一气呵成）。
                clockHandoffPending = false
                LockIslandHook.diag("live: entering music -> instant reset normal clock to natural (no animator), defer rest to system animation")
                restoreClockNaturalHard(false, "enter-media-native")
            } else {
                clockHandoffPending = false
                setPageSystemClockHidden(false)
            }
            val holder = liveHolder
            val finishRest = {
                liveCapsuleFiltered = false
                restoreLivePrevPinned()
                if (wasOpen && isNormalKeyguardLocked() && cachedCfg.enabled && !Island.isInMusicKeyguardMode()) {
                    shouldHideStack = cachedCfg.hideOriginal
                    if (shouldHideStack && stack.visibility == View.VISIBLE && !animatingCollapse) {
                        hideStackKeepRows()
                    }
                    updateClockAvoidanceState(shouldHideStack, animate = true)
                }
                lastSignature = ""
                lastLiveCapsuleSig = ""
                tickSafe()
                if (!liveEnteringMusicOnClose && !Island.isInMusicKeyguardMode()) {
                    handler.postDelayed({ if (!liveWindowOpen && !clockHandoffPending) maybeRestoreClockIdle("close-finish") }, 340L)
                }
                try { onClosed?.invoke() } catch (_: Throwable) {}
            }
            val finish = {
                cancelLiveMorphAnimator()
                animatingLive = false
                try { holder?.animate()?.cancel() } catch (_: Throwable) {}
                if (liveCapsuleHidden) {
                    disposeNaviPreload("capsule-hidden")
                    try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
                    liveRoot?.visibility = View.GONE
                    finishLiveMorphVisual()
                    root?.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                    finishRest()
                } else {
                    val canCross = wasOpen && holder != null && holder.width > 0 &&
                        isKeyguardBaseLocked() && cachedCfg.enabled
                    // v1.6.9 锁屏关闭导航卡：标记后台预热，收尾后把卡片容器连同地图停靠到屏幕外，下次展开直接复用
                    val keepPreload = markNaviPreloadAfterClose()
                    if (canCross) {
                        // v1.3.13 收尾细节：先把真实锁屏状态与胶囊内容在卡片背后恢复好（此时卡片恰与胶囊完全重合），
                        // 再让卡片原地 100ms 淡出叠化；liveRoot 必须保持可见直到淡出结束，否则叠化不可见会直接跳变。
                        finishRest()
                        val r = root
                        if (r != null && r.visibility == View.VISIBLE && capsuleHost?.visibility == View.VISIBLE) {
                            showCapsuleInstantForMorphEnd()
                        }
                        resetCapsuleAnimProps()
                        lastLiveCapsuleSig = ""
                        holder!!.alpha = 1f
                        holder.animate().cancel()
                        holder.animate()
                            .alpha(0f)
                            .setDuration(100L)
                            .withEndAction {
                                finishLiveMorphVisual()
                                try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
                                if (keepPreload) {
                                    parkHolderOffscreen("close")
                                } else {
                                    liveRoot?.visibility = View.GONE
                                }
                            }
                            .start()
                    } else {
                        finishLiveMorphVisual()
                        try { livePanel?.showMapCover(false) } catch (_: Throwable) {}
                        if (keepPreload) {
                            parkHolderOffscreen("close")
                        } else {
                            liveRoot?.visibility = View.GONE
                        }
                        finishRest()
                    }
                }
            }
            val canMorph = holder != null && liveCapsuleRectValid && liveCardW > 1 && liveCardH > 1
            if (!canMorph) {
                finish()
                return
            }
            animatingLive = true
            hideCapsuleForMorph()
            liveMorphActive = true
            liveMorphM = startM
            val dur = (140L + 210L * startM).toLong()
            animateLiveMorphTo(0f, dur, PathInterpolator(0.24f, 1f, 0.32f, 1f)) {
                finish()
            }
            LockIslandHook.diag("live: close${if (auto) " (auto)" else ""}")
        }

        /** v1.2.7/v1.3.40 全屏页展开时同步底部胶囊：其它服务胶囊在前，通知胶囊追加在高等级胶囊后方，可横滑查看；无任何胶囊则隐藏 */
        private fun syncLiveOpenCapsule(
            eligible: List<IslandCard>,
            boundId: String?,
            r: View,
            appendCards: List<IslandCard> = emptyList(),
        ) {
            // v1.3.11 一体化形变期间（展开动画/下滑拖动/收起动画）底部胶囊完全由形变中的卡片本体代表，不让 tick 提前显示独立胶囊
            if (animatingLive || livePullingDown || liveMorphActive) return
            val services = if (boundId != null) eligible.filter { it.id != boundId } else eligible
            val seenIds = HashSet<String>(services.size + appendCards.size)
            val others = ArrayList<IslandCard>(services.size + appendCards.size)
            for (c in services) if (seenIds.add(c.id)) others.add(c)
            for (c in appendCards) if (seenIds.add(c.id)) others.add(c)
            if (liveCapsuleHidden || others.isEmpty()) {
                liveCapsuleFiltered = true
                lastLiveCapsuleSig = ""
                if (!animatingCapsule && !animatingLive) {
                    r.animate().cancel()
                    r.alpha = 1f
                    r.translationY = 0f
                    r.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                } else if (r.visibility != View.GONE) {
                    r.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                }
                return
            }
            val prevId = cards.getOrNull(activeCardIndex)?.id
            val fromNotifOverlay = lastLiveCapsuleSig.startsWith("open-notif:")
            var cardsChanged = cards.size != others.size
            if (!cardsChanged) {
                for (i in others.indices) {
                    if (cards[i].id != others[i].id) { cardsChanged = true; break }
                }
            }
            if (cardsChanged) {
                cards = others
                // v1.3.40 3 秒临时通知展示结束回到胶囊池时，默认回到最前面的高等级服务胶囊，通知胶囊排在其后等横滑查看
                val oi = if (!fromNotifOverlay && prevId != null) others.indexOfFirst { it.id == prevId } else -1
                activeCardIndex = if (oi >= 0) oi else 0
                lastLiveCapsuleSig = ""
                lastSignature = ""
            } else if (cards.isNotEmpty()) {
                val oi = if (!fromNotifOverlay && prevId != null) others.indexOfFirst { it.id == prevId } else -1
                activeCardIndex = if (oi >= 0) oi else activeCardIndex.coerceIn(0, cards.size - 1)
            }
            if (liveCapsuleFiltered) {
                liveCapsuleFiltered = false
                lastLiveCapsuleSig = ""
            }
            if (r.visibility != View.VISIBLE) {
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
                r.visibility = View.VISIBLE
                capsuleHost?.visibility = View.VISIBLE
            } else if (!animatingCapsule && capsuleHost?.visibility != View.VISIBLE) {
                capsuleHost?.visibility = View.VISIBLE
            }
            (r.parent as? ViewGroup)?.let { h ->
                if (h.childCount > 0 && h.getChildAt(h.childCount - 1) !== r) r.bringToFront()
            }
            if (!swipingCard && !animatingDeckSwitch) {
                val cur = cards.getOrNull(activeCardIndex)
                if (cur != null) {
                    val csig = buildString {
                        append("open-other:").append(activeCardIndex).append('/').append(cards.size).append('|')
                        append(cur.id).append('|').append(cur.title).append('|').append(cur.subtitle).append('|').append(cur.playing)
                    }
                    if (csig != lastLiveCapsuleSig) {
                        lastLiveCapsuleSig = csig
                        try { renderCurrentCard() } catch (_: Throwable) {}
                    }
                }
            }
        }

        /** v1.3.40 展开大卡时底部胶囊区：
         *  - 新通知/亮屏临时置顶 3 秒：底部只显示通知胶囊（单应用最新一条 / 多应用聚合）；
         *  - 3 秒结束：通知胶囊排在高等级服务胶囊（音乐/实况/导航）后方，默认先显示高等级胶囊，横滑可查看通知胶囊；
         *  - 仅有当前展开服务时：通知胶囊即排在第一位常驻显示；无任何胶囊才隐藏。 */
        private fun syncLiveBottomCapsule(capsulePool: List<IslandCard>, boundId: String?, r: View, allCards: List<IslandCard>) {
            val overlay = allCards.filter { it.tier == CardTier.NORMAL }
            val priorityActive = notifPriorityUntil > SystemClock.elapsedRealtime() && overlay.isNotEmpty()
            if (priorityActive && !animatingLive && !liveMorphActive && !livePullingDown && !animatingCapsule) {
                syncLiveOpenNotifOverlay(overlay, r)
            } else {
                // 高等级服务胶囊在前，通知胶囊追加到末尾作为低等级胶囊，可横滑查看
                syncLiveOpenCapsule(capsulePool, boundId, r, appendCards = overlay)
            }
        }

        private fun syncLiveOpenNotifOverlay(overlayCards: List<IslandCard>, r: View) {
            if (overlayCards.isEmpty()) return
            if (animatingLive || livePullingDown || liveMorphActive) return
            val prevSig = lastLiveCapsuleSig
            val wasHidden = r.visibility != View.VISIBLE || capsuleHost?.visibility != View.VISIBLE
            cards = overlayCards
            activeCardIndex = 0
            if (liveCapsuleFiltered) {
                liveCapsuleFiltered = false
                lastLiveCapsuleSig = ""
            }
            if (wasHidden) {
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
                r.visibility = View.VISIBLE
                capsuleHost?.visibility = View.VISIBLE
            } else if (!animatingCapsule && capsuleHost?.visibility != View.VISIBLE) {
                capsuleHost?.visibility = View.VISIBLE
            }
            (r.parent as? ViewGroup)?.let { h ->
                if (h.childCount > 0 && h.getChildAt(h.childCount - 1) !== r) r.bringToFront()
            }
            val cur = overlayCards[0]
            val csig = buildString {
                append("open-notif:").append(cards.size).append('|')
                append(cur.id).append('|').append(cur.title).append('|').append(cur.subtitle)
                append('|').append(cur.secret).append('|').append(cur.playing)
                cur.stackKeys?.let { append("|sk:").append(it.joinToString(",")) }
            }
            if (csig != lastLiveCapsuleSig && !swipingCard && !animatingDeckSwitch) {
                val enter = !prevSig.startsWith("open-notif:")
                lastLiveCapsuleSig = csig
                lastSignature = ""
                try { ensureCapsuleRestIfIdle() } catch (_: Throwable) {}
                try { renderCurrentCard() } catch (_: Throwable) {}
                if (enter) {
                    r.animate().cancel()
                    r.alpha = 0f
                    r.translationY = dpf(8f)
                    r.animate().alpha(1f).translationY(0f)
                        .setDuration(200L).setInterpolator(easeOut).start()
                }
            }
        }

        private fun restoreLivePrevPinned() {
            if (livePrevSaved) {
                pinnedCardId = livePrevPinned
                livePrevPinned = null
                livePrevSaved = false
                lastSignature = ""
            }
        }

        /** 立即清理实况大卡状态（解锁/进入音乐锁屏时调用，不走动画） */
        private fun dismissLiveWindowState() {
            restoreKeyguardWidgetsForLive(animate = false)
            clockHandoffPending = false
            clockNaturalRestoreUntil = 0L
            restoreNativeMusicPage(animate = false)
            restoreLivePrevPinned()
            cancelLiveMorphAnimator()
            liveWindowOpen = false
            liveStickyOpen = false
            liveStickyCard = null
            liveCapsuleFiltered = false
            notifPriorityUntil = 0L
            notifPriorityReturnId = null
            freshNotifId = null
            freshNotifUntil = 0L
            animatingLive = false
            liveOwnsTouch = false
            liveSwiping = false
            livePulling = false
            livePullingDown = false
            liveSwipeDetent = false
            liveForwardToSystem = false
            livePassiveTouch = false
            liveSliderTouch = false
            liveSliderDragging = false
            cancelLiveSystemFollow()
            liveSysAnchorRest = Float.NaN
            try { liveDownEvent?.recycle() } catch (_: Throwable) {}
            liveDownEvent = null
            liveCapsuleHidden = false
            lastLiveCapsuleSig = ""
            setPageSystemClockHidden(false)
            if (!Island.isInMusicKeyguardMode()) handler.postDelayed({ maybeRestoreClockIdle("dismiss") }, 300L)
            root?.let { r ->
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
            }
            val holder = liveHolder
            holder?.animate()?.cancel()
            if (holder != null) {
                holder.alpha = 1f
                holder.scaleX = 1f
                holder.scaleY = 1f
                holder.translationX = 0f
                holder.translationY = 0f
            }
            try { livePanel?.clearMorph() } catch (_: Throwable) {}
            liveMorphActive = false
            liveMorphM = 1f
            disposeNaviPreload("dismiss")
            livePreloadParked = false
            liveRoot?.visibility = View.GONE
        }

        private fun dispatchCancelToLiveCard(ev: MotionEvent) {
            val cardView = livePanel?.card ?: return
            val cancelEv = MotionEvent.obtain(ev)
            try {
                cancelEv.action = MotionEvent.ACTION_CANCEL
                val cLoc = IntArray(2)
                cardView.getLocationOnScreen(cLoc)
                cancelEv.setLocation(ev.rawX - cLoc[0], ev.rawY - cLoc[1])
                cardView.dispatchTouchEvent(cancelEv)
            } catch (_: Throwable) {
            } finally {
                cancelEv.recycle()
            }
        }

        private fun switchLiveCard(delta: Int) {
            val holder = liveHolder ?: return
            val n = liveCards.size
            if (n <= 1) { springLiveCardBack(); return }
            liveIndex = ((liveIndex + delta) % n + n) % n
            val card = liveCards[liveIndex]
            liveStickyCard = card
            pinnedCardId = card.id
            val ci = cards.indexOfFirst { it.id == card.id }
            if (ci >= 0) activeCardIndex = ci
            val w = holder.width.coerceAtLeast(dp(300))
            val dir = if (delta > 0) 1f else -1f
            holder.animate().cancel()
            holder.animate()
                .translationX(-dir * w * 0.42f)
                .scaleX(0.94f)
                .scaleY(0.96f)
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(easeInOut)
                .withEndAction {
                    holder.translationX = dir * w * 0.42f
                    holder.scaleX = 0.94f
                    holder.scaleY = 0.96f
                    holder.alpha = 0f
                    livePanel?.bind(card, liveIndex, n)
                    positionLiveCard()
                    setPageSystemClockHidden(true)
                    livePanel?.playPageEnterAnimation()
                    holder.animate()
                        .translationX(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(340L)
                        .setInterpolator(islandSpringOut)
                        .withEndAction {
                            lastSignature = ""
                            refreshLiveGlass()
                        }
                        .start()
                }
                .start()
            LockIslandHook.diag("live: switch -> $liveIndex/$n card=${card.id}")
        }

        private fun switchLiveCardTo(card: IslandCard) {
            val target = liveCards.indexOfFirst { it.id == card.id }
            if (target < 0 || liveCards.size <= 1) return
            var delta = (target - liveIndex + liveCards.size) % liveCards.size
            if (delta > liveCards.size / 2) delta -= liveCards.size
            if (delta == 0) return
            switchLiveCard(delta)
        }

        private fun springLiveCardBack() {
            val holder = liveHolder ?: return
            if (liveMorphActive) {
                // 下滑未达阈值：卡片从当前形变进度弹回完整大卡，期间仍不显示独立小胶囊
                hideCapsuleForMorph()
                animatingLive = true
                animateLiveMorphTo(1f, 280L, OvershootInterpolator(0.55f)) {
                    liveMorphM = 1f
                    applyLiveMorph(1f)
                    finishLiveMorphVisual()
                    animatingLive = false
                    lastSignature = ""
                    lastLiveCapsuleSig = ""
                    tickSafe()
                }
                return
            }
            holder.animate().cancel()
            holder.animate()
                .translationX(0f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(340L)
                .setInterpolator(islandSpringSettle)
                .start()
        }

        private fun pointInsideView(v: View?, ev: MotionEvent, slop: Int = 0): Boolean {
            if (v == null || v.width <= 0 || v.height <= 0) return false
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            return ev.rawX >= loc[0] - slop && ev.rawX <= loc[0] + v.width + slop &&
                ev.rawY >= loc[1] - slop && ev.rawY <= loc[1] + v.height + slop
        }

        /** v1.2.9 展开页上滑：已解锁直接回桌面；锁定态拉起原生密码/PIN 输入界面 */
        private fun handleLiveSwipeUpUnlock() {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val kgLocked = try { km?.isKeyguardLocked ?: true } catch (_: Throwable) { true }
            val devLocked = try { km?.isDeviceLocked ?: false } catch (_: Throwable) { false }
            val locked = kgLocked || devLocked || LockIslandHook.statusBarState == 1
            LockIslandHook.diag("live: swipe-up -> ${if (locked) "bouncer" else "home"} (kgLocked=$kgLocked devLocked=$devLocked state=${LockIslandHook.statusBarState})")
            val panel = panelRoot()
            closeLiveWindow()
            handler.postDelayed({
                try {
                    if (locked) {
                        if (!Island.showKeyguardBouncer(panel)) {
                            // 兜底：尝试走系统 HOME 触发锁屏上滑入口，避免停在黑屏
                            val home = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                                addCategory(android.content.Intent.CATEGORY_HOME)
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            ctx.startActivity(home)
                        }
                    } else {
                        val home = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                            addCategory(android.content.Intent.CATEGORY_HOME)
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        }
                        ctx.startActivity(home)
                        try { if (panel != null) XposedHelpers.callMethod(panel, "collapse") } catch (_: Throwable) {}
                    }
                } catch (t: Throwable) {
                    LockIslandHook.diag("live: swipe-up action failed: ${t.message}")
                }
            }, 180L)
        }

        /** v1.3.10 读取底部快捷按钮当前的屏幕顶边（panel 局部坐标），作为系统锁屏上滑拖拽位移的参考 */
        private fun findShortcutAnchorTop(panel: View): Int {
            try {
                val pLoc = IntArray(2)
                panel.getLocationOnScreen(pLoc)
                val panelH = panel.height
                var best = -1
                for (a in listOf(leftShortcut, rightShortcut)) {
                    if (a != null && a.isAttachedToWindow && a.width > 0 && a.height > 0) {
                        val l = IntArray(2)
                        a.getLocationOnScreen(l)
                        val t = l[1] - pLoc[1]
                        if (t > (panelH * 0.55f).toInt() && (best < 0 || t < best)) best = t
                    }
                }
                return best
            } catch (_: Throwable) { return -1 }
        }

        /** 系统解锁拖拽位移：快捷按钮相对展开时静止位置向上移动了多少（负值=上移） */
        private fun sampleLiveSystemAnchorDelta(panel: View): Float {
            val cur = findShortcutAnchorTop(panel)
            if (cur <= 0) return 0f
            val rest = liveSysAnchorRest
            if (rest.isNaN()) { liveSysAnchorRest = cur.toFloat(); return 0f }
            return (cur - rest).coerceIn(-panel.height * 0.78f, panel.height * 0.22f)
        }

        /** 系统锁屏当前的有效透明度（时钟数字到 panel 的祖先 alpha 连乘） */
        private fun sampleLiveSystemAlpha(panel: ViewGroup): Float {
            var a = 1f
            try {
                val box = findClockBox(panel)
                if (box != null) {
                    var v: View? = box
                    while (v != null && v !== panel) {
                        a *= v.alpha.coerceIn(0f, 1f)
                        v = v.parent as? View
                    }
                }
            } catch (_: Throwable) {}
            return a.coerceIn(0f, 1f)
        }

        /** v1.3.10 上滑期间卡片逐帧复刻系统锁屏的位移与淡出：系统动多少卡片动多少，系统淡出多少卡片淡出多少 */
        private fun syncLiveCardWithSystemFade(ev: MotionEvent?) {
            val holder = liveHolder ?: return
            if (!liveWindowOpen) return
            val panel = panelRoot() ?: return
            val sysAlpha = sampleLiveSystemAlpha(panel)
            val delta = sampleLiveSystemAnchorDelta(panel)
            holder.translationY = delta
            val dragFade = if (delta < -1f) (1f + delta / (panel.height.coerceAtLeast(1) * 0.30f)).coerceIn(0.10f, 1f) else 1f
            holder.alpha = Math.min(sysAlpha, dragFade).coerceIn(0f, 1f)
        }

        /** 上滑松手后系统会自己回弹或解锁：继续逐帧跟随系统动画，避免卡片突然跳回/停住 */
        private fun startLiveSystemFollow() {
            cancelLiveSystemFollow()
            if (!liveWindowOpen) return
            liveSystemFollow = true
            val startAt = android.os.SystemClock.elapsedRealtime()
            val run = object : Runnable {
                override fun run() {
                    if (!liveWindowOpen || !liveSystemFollow) { liveSystemFollow = false; return }
                    val panel = panelRoot()
                    if (panel == null) { liveSystemFollow = false; return }
                    syncLiveCardWithSystemFade(null)
                    val holder = liveHolder
                    val ty = holder?.translationY ?: 0f
                    val alpha = holder?.alpha ?: 1f
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startAt
                    if ((Math.abs(ty) < 1.2f && alpha > 0.985f) || elapsed > 850L) {
                        liveSystemFollow = false
                        liveSystemFollowRunnable = null
                        if (liveWindowOpen) {
                            holder?.animate()?.translationY(0f)?.alpha(1f)?.setDuration(120L)?.start()
                        }
                        val a = findShortcutAnchorTop(panel)
                        if (a > 0) liveSysAnchorRest = a.toFloat()
                        return
                    }
                    handler.postDelayed(this, 16L)
                }
            }
            liveSystemFollowRunnable = run
            handler.post(run)
        }

        private fun cancelLiveSystemFollow() {
            liveSystemFollowRunnable?.let { try { handler.removeCallbacks(it) } catch (_: Throwable) {} }
            liveSystemFollowRunnable = null
            liveSystemFollow = false
        }

        /** 被动观察期间判定为下滑/横滑：先给系统补一个 CANCEL 取消它已开始的拖拽，再由模块接管后续手势 */
        private fun takeOverLiveFromSystem(host: View, ev: MotionEvent) {
            try {
                val cancel = MotionEvent.obtain(liveDownEvent?.downTime ?: ev.downTime, ev.eventTime, MotionEvent.ACTION_CANCEL, ev.rawX, ev.rawY, 0)
                host.dispatchTouchEvent(cancel)
                cancel.recycle()
            } catch (_: Throwable) {}
            livePassiveTouch = false
            liveSliderTouch = false
            liveSliderDragging = false
            liveForwardToSystem = false
        }

        /** 被动观察到的轻点：系统未拦截时，手动把 tap 派发给卡片按钮 */
        private fun dispatchLiveCardTap(down: MotionEvent?, up: MotionEvent) {
            val cardView = livePanel?.card ?: return
            try {
                val cLoc = IntArray(2)
                cardView.getLocationOnScreen(cLoc)
                if (down != null) {
                    val d = MotionEvent.obtain(down)
                    d.setLocation(down.rawX - cLoc[0], down.rawY - cLoc[1])
                    cardView.dispatchTouchEvent(d)
                    d.recycle()
                }
                val u = MotionEvent.obtain(up)
                u.setLocation(up.rawX - cLoc[0], up.rawY - cLoc[1])
                cardView.dispatchTouchEvent(u)
                u.recycle()
            } catch (_: Throwable) {}
        }

        /** 下滑收起时底部胶囊保持原位可见、不动画不淡出，卡片被吸回胶囊内部 */
        private fun ensureCapsuleFixedVisible() {
            try {
                liveCapsuleHidden = false
                val r = root ?: return
                r.animate().cancel()
                r.alpha = 1f
                r.translationY = 0f
                r.translationX = 0f
                r.scaleX = 1f
                r.scaleY = 1f
                r.visibility = View.VISIBLE
                capsuleHost?.let { ch ->
                    ch.animate().cancel()
                    ch.alpha = 1f
                    ch.translationY = 0f
                    ch.visibility = View.VISIBLE
                }
                (r.parent as? ViewGroup)?.let { h ->
                    if (h.childCount > 0 && h.getChildAt(h.childCount - 1) !== r) r.bringToFront()
                }
            } catch (_: Throwable) {}
        }

        private fun handleLiveTouch(ev: MotionEvent, host: View): Boolean {
            if (!liveWindowOpen && !animatingLive) return false
            val r = liveRoot ?: return false
            val holder = liveHolder ?: return false
            if (r.parent == null || r.visibility != View.VISIBLE) return false
            val action = ev.actionMasked

            // v1.3.10 被动观察阶段：DOWN 已原样交给系统锁屏，这里只判断手势方向。
            // 确认上滑 → 不补发任何事件，系统从 DOWN 起完整持有手势，与在时钟/空白处上滑的动画 100% 同源；
            // 确认下滑/横滑 → 给系统补 CANCEL 后模块接管，继续使用原有卡片手势。
            if (livePassiveTouch) {
                if (liveForwardToSystem) return false
                if (action == MotionEvent.ACTION_MOVE) {
                    val pdx = ev.rawX - liveDownX
                    val pdy = ev.rawY - liveDownY
                    // v1.3.88 手电筒展开卡亮度滑杆：横向拖动优先于卡片横滑/下拉收起
                    if (liveSliderTouch && Math.abs(pdx) > touchSlop * 0.55f && Math.abs(pdx) >= Math.abs(pdy) * 0.75f) {
                        takeOverLiveFromSystem(host, ev)
                        liveOwnsTouch = true
                        liveSliderDragging = true
                        liveSwiping = false
                        livePulling = false
                        livePullingDown = false
                        liveSwipeDetent = false
                        try { livePanel?.dragFlashlightSliderTo(ev.rawX) } catch (_: Throwable) {}
                        return true
                    }
                    // v1.6.9 放大误触死区：卡片上轻微抖动/小幅上滑不再把整段手势交给系统导致卡片页被退出，
                    // 只有真正刻意上滑（>14dp 且基本竖直）才切换成系统原生上滑解锁
                    val upThreshold = maxOf(touchSlop * 2.6f, dp(14).toFloat())
                    val downThreshold = maxOf(touchSlop * 4.2f, dp(18).toFloat())
                    val sideThreshold = maxOf(touchSlop * 2.4f, dp(14).toFloat())
                    if (pdy < -upThreshold && Math.abs(pdy) > Math.abs(pdx) * 1.35f) {
                        liveForwardToSystem = true
                        liveOwnsTouch = false
                        LockIslandHook.diag("live: swipe-up on card -> native system gesture (continuous from DOWN)")
                        return false
                    } else if (pdy > downThreshold && Math.abs(pdy) > Math.abs(pdx) * 1.4f) {
                        takeOverLiveFromSystem(host, ev)
                        liveOwnsTouch = true
                        livePullingDown = true
                        livePulling = false
                        liveSwiping = false
                        liveSwipeDetent = false
                        if (!liveCapsuleRectValid) panelRoot()?.let { captureCapsuleMorphRect(it) }
                        // v1.3.11 下滑全程不显示独立胶囊：由卡片本体从大卡实时形变回胶囊
                        hideCapsuleForMorph()
                        liveMorphActive = true
                        // 继续走下方统一下滑跟手分支
                    } else if (Math.abs(pdx) > sideThreshold && Math.abs(pdx) > Math.abs(pdy) * 1.35f) {
                        takeOverLiveFromSystem(host, ev)
                        liveOwnsTouch = true
                        liveSwiping = true
                        livePullingDown = false
                        livePulling = false
                        liveSwipeDetent = false
                    } else {
                        return false
                    }
                } else if (action == MotionEvent.ACTION_UP) {
                    val down = liveDownEvent
                    val dx = ev.rawX - liveDownX
                    val dy = ev.rawY - liveDownY
                    // v1.6.9 未达到滑动阈值的手势一律留在卡片页内：小幅抖动当轻点处理，斜向/大位移也吞掉不交回系统，
                    // 避免系统把 UP 当成空白区点击或上滑手势把卡片页退出
                    val isTap = Math.abs(dx) < dp(36) && Math.abs(dy) < dp(36)
                    takeOverLiveFromSystem(host, ev)
                    livePassiveTouch = false
                    liveOwnsTouch = false
                    liveSliderTouch = false
                    liveSliderDragging = false
                    liveDownEvent = null
                    try {
                        if (isTap && animatingLive.not()) {
                            val tx = down?.rawX ?: ev.rawX
                            val ty = down?.rawY ?: ev.rawY
                            livePanel?.dispatchClickAt(tx, ty)
                        }
                    } catch (_: Throwable) {}
                    try { down?.recycle() } catch (_: Throwable) {}
                    return true
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    livePassiveTouch = false
                    liveOwnsTouch = false
                    liveSliderTouch = false
                    liveSliderDragging = false
                    return false
                } else {
                    return false
                }
            }

            val hLoc = IntArray(2)
            holder.getLocationOnScreen(hLoc)
            val x = ev.rawX - hLoc[0]
            val y = ev.rawY - hLoc[1]
            val inside = holder.width > 0 &&
                x >= -dp(8) && x <= holder.width + dp(8) && y >= -dp(8) && y <= holder.height + dp(8)
            if (action == MotionEvent.ACTION_DOWN) {
                if (animatingLive || !liveWindowOpen) {
                    liveOwnsTouch = false
                    liveBlockingOutside = false
                    return false
                }
                if (!inside) {
                    // v1.3.0 内联大卡只占中间区域：卡片之外全部放行给原生锁屏（底部手电筒/相机快捷键、底部胶囊、上滑解锁）
                    liveOwnsTouch = false
                    liveBlockingOutside = false
                    return false
                }
                // v1.3.10：DOWN 不立即拦截，先让系统原生锁屏持有完整手势（上滑动画不再分区域）
                livePassiveTouch = true
                liveOwnsTouch = false
                liveBlockingOutside = false
                liveSwiping = false
                livePulling = false
                livePullingDown = false
                liveSwipeDetent = false
                liveForwardToSystem = false
                liveDownX = ev.rawX
                liveDownY = ev.rawY
                liveSliderDragging = false
                liveSliderTouch = try { livePanel?.isPointInFlashlightSlider(ev.rawX, ev.rawY) == true } catch (_: Throwable) { false }
                try { liveDownEvent?.recycle() } catch (_: Throwable) {}
                liveDownEvent = MotionEvent.obtain(ev)
                return false
            }
            if (!liveOwnsTouch) return false
            if (liveSliderDragging) {
                when (action) {
                    MotionEvent.ACTION_MOVE -> {
                        try { livePanel?.dragFlashlightSliderTo(ev.rawX) } catch (_: Throwable) {}
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        liveSliderDragging = false
                        liveSliderTouch = false
                        liveOwnsTouch = false
                        try { livePanel?.endFlashlightSliderDrag() } catch (_: Throwable) {}
                        try { liveDownEvent?.recycle() } catch (_: Throwable) {}
                        liveDownEvent = null
                        return true
                    }
                    else -> return true
                }
            }
            if (liveBlockingOutside) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    liveOwnsTouch = false
                    liveBlockingOutside = false
                }
                return true
            }

            if (action == MotionEvent.ACTION_MOVE) {
                val dx = ev.rawX - liveDownX
                val dy = ev.rawY - liveDownY
                if (liveSwiping) {
                    val damp = dx * 0.82f
                    holder.translationX = damp
                    holder.alpha = (1f - Math.abs(damp) / (holder.width.coerceAtLeast(1) * 1.15f)).coerceIn(0.55f, 1f)
                    if (Math.abs(dx) > dp(64) && !liveSwipeDetent) {
                        liveSwipeDetent = true
                        haptic(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    return true
                }
                if (livePullingDown) {
                    // v1.3.11 实时跟手：卡片中心跟随手指位移，尺寸/圆角/内容同步向底部胶囊矩形收拢；全程不出现独立小胶囊
                    hideCapsuleForMorph()
                    val valid = liveCapsuleRectValid && liveCardW > 1 && liveCardH > 1
                    if (valid) {
                        val panel = panelRoot()
                        val pLoc = IntArray(2)
                        panel?.getLocationOnScreen(pLoc)
                        val baseCy = pLoc[1].toFloat() + liveCardTop + liveCardH / 2f
                        val dist = (liveCapsuleCy - baseCy).coerceAtLeast(dpf(90f))
                        val prog = (dy / dist).coerceIn(0f, 1f)
                        applyLiveMorph(1f - prog)
                    } else {
                        val t = (dy * 0.62f).coerceAtLeast(0f)
                        holder.translationY = t
                        holder.alpha = (1f - t / (holder.height.coerceAtLeast(1) * 1.45f)).coerceIn(0.45f, 1f)
                    }
                    return true
                }
            }

            if ((liveSwiping || livePulling || livePullingDown) && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                val dx = ev.rawX - liveDownX
                val dy = ev.rawY - liveDownY
                val wasSwiping = liveSwiping
                val wasPullingDown = livePullingDown
                liveSwiping = false
                livePulling = false
                livePullingDown = false
                liveSwipeDetent = false
                liveOwnsTouch = false
                try { liveDownEvent?.recycle() } catch (_: Throwable) {}
                liveDownEvent = null
                if (wasSwiping) {
                    if (action == MotionEvent.ACTION_UP && Math.abs(dx) > dp(72) && liveCards.size > 1) {
                        switchLiveCard(if (dx < 0) 1 else -1)
                    } else {
                        springLiveCardBack()
                    }
                } else if (wasPullingDown) {
                    if (action == MotionEvent.ACTION_UP && (dy > dp(160) || liveMorphM < 0.45f)) {
                        // v1.3.11 下滑超过阈值：卡片从当前跟手形变进度继续收缩/下移/圆角变圆，最终正好变成底部胶囊
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        closeLiveWindow()
                    } else {
                        // 下滑未达阈值：卡片从当前形变进度弹回完整大卡；期间保持独立胶囊隐藏
                        springLiveCardBack()
                    }
                }
                return true
            }

            val cardView = livePanel?.card ?: return false
            val copy = MotionEvent.obtain(ev)
            try {
                val cLoc = IntArray(2)
                cardView.getLocationOnScreen(cLoc)
                copy.setLocation(ev.rawX - cLoc[0], ev.rawY - cLoc[1])
                cardView.dispatchTouchEvent(copy)
            } catch (_: Throwable) {
            } finally {
                copy.recycle()
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    liveOwnsTouch = false
                }
            }
            return true
        }
        // ===================== 锁屏沉浸实况窗 END =====================

        private fun exitIslandImmediate() {
            shouldHideStack = false
            animatingCollapse = false
            animatingCapsule = false
            expandAfterMusicKeyguardExit = false
            liveCapsuleHidden = false
            liveCapsuleFiltered = false
            liveStickyOpen = false
            liveStickyCard = null
            livePullingDown = false
            liveForwardToSystem = false
            livePassiveTouch = false
            liveSliderTouch = false
            liveSliderDragging = false
            resetAllArtRotation()
            cancelLiveSystemFollow()
            liveSysAnchorRest = Float.NaN
            cancelLiveMorphAnimator()
            liveMorphActive = false
            liveMorphM = 1f
            try { liveDownEvent?.recycle() } catch (_: Throwable) {}
            liveDownEvent = null
            lastLiveCapsuleSig = ""
            freshNotifId = null
            freshNotifUntil = 0L
            notifPriorityUntil = 0L
            notifPriorityReturnId = null
            wakeNotifPriorityPending = false
            notifTrackingReady = false
            notifWakeSuppressUntil = 0L
            wakeArriveFiredForScreenOn = false
            val oldNotifHide = notifHideAnim
            notifHideAnim = null
            try { oldNotifHide?.cancel() } catch (_: Throwable) {}
            root?.let { cr -> cr.animate().cancel(); cr.alpha = 1f; cr.translationY = 0f }
            dismissLiveWindowState()
            islandOwnsTouch = false
            swipingCard = false
            pullingExpand = false
            expanded = false
            pinnedCardId = null
            activeCardIndex = 0
            resetCapsuleAnimProps()
            resetStackAnimProps()
            root?.visibility = View.GONE
            restoreStackIfWeHid()
            updateClockAvoidanceState(false, animate = false)
        }

        fun start() {
            LockIslandHook.diag("rust: core available=${RustCore.available} version=${RustCore.version}")
            // v1.6.14 若上次暂停第三方无障碍后 SystemUI 异常重启，启动后兜底恢复
            handler.postDelayed({ try { restoreThirdPartyA11yAfterNavUnlock() } catch (_: Throwable) {} }, 1500L)
            try {
                screenInteractive = (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
            } catch (_: Throwable) {}
            try {
                val recv = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        when (intent?.action) {
                            Intent.ACTION_SCREEN_OFF -> runOnMainSyncOrPost { onScreenPowerChanged(false) }
                            Intent.ACTION_SCREEN_ON -> runOnMainSyncOrPost { onScreenPowerChanged(true) }
                        }
                    }
                }
                val filt = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                }
                try {
                    ctx.registerReceiver(recv, filt, Context.RECEIVER_NOT_EXPORTED)
                } catch (_: Throwable) {
                    ctx.registerReceiver(recv, filt)
                }
                screenPowerReceiver = recv
                LockIslandHook.diag("live: screen power receiver registered interactive=$screenInteractive")
            } catch (t: Throwable) {
                LockIslandHook.diag("live: screen receiver register failed: ${t.message}")
            }
            try {
                val ampRecv = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        if (intent?.action == RecorderAmp.ACTION) {
                            RecorderAmp.pushRaw(intent.getFloatExtra(RecorderAmp.EXTRA_RAW, 0f))
                        }
                    }
                }
                val ampFilter = IntentFilter(RecorderAmp.ACTION)
                try {
                    ctx.registerReceiver(ampRecv, ampFilter, Context.RECEIVER_EXPORTED)
                } catch (_: Throwable) {
                    ctx.registerReceiver(ampRecv, ampFilter)
                }
                recorderAmpReceiver = ampRecv
                LockIslandHook.diag("live: recorder amp receiver registered")
            } catch (t: Throwable) {
                LockIslandHook.diag("live: recorder amp receiver register failed: ${t.message}")
            }
            try {
                stack.viewTreeObserver.addOnPreDrawListener {
                    try {
                        try { syncNativeFlashlightHidden() } catch (_: Throwable) {}
                        if (!isKeyguardBaseLocked()) {
                            // v1.2.7 熄屏/解锁过渡期间均保持 sticky 展开状态；仅用户主动关闭才退出
                            if (liveWindowOpen && liveStickyOpen) {
                                if (screenInteractive) hideLiveStickyForUnlock("preDraw state=${LockIslandHook.statusBarState}")
                            } else if (weHidStack || root?.visibility == View.VISIBLE || expanded || liveWindowOpen) {
                                exitIslandImmediate()
                            }
                        } else if (isNormalKeyguardLocked() && !expanded && !animatingCollapse &&
                            stackAnim == null && !stackSwipePullActive &&
                            cachedCfg.enabled && cachedCfg.hideOriginal &&
                            !liveBouncerGuard && pendingNavLaunchPkg == null
                        ) {
                            if (shouldHideStack && !weHidStack) {
                                hideStackKeepRows()
                            } else if (weHidStack) {
                                // v1.3.81 新通知到达/系统刷新时，SystemUI 会重设原生通知栈的 alpha/translation 并重播显示动画，
                                // 导致原厂通知在胶囊之外闪一下；保持隐藏态时在每帧预绘制前强制压回透明离屏，并取消系统栈动画。
                                val hideTy = dpf(1400f)
                                val drifted = stack.visibility != View.VISIBLE || stack.alpha > 0.001f ||
                                    Math.abs(stack.translationY - hideTy) > 1f ||
                                    Math.abs(stack.scaleX - 1f) > 0.001f || Math.abs(stack.scaleY - 1f) > 0.001f
                                if (drifted) {
                                    stack.animate().cancel()
                                    stack.visibility = View.VISIBLE
                                    stack.alpha = 0f
                                    stack.translationY = hideTy
                                    stack.scaleX = 1f
                                    stack.scaleY = 1f
                                    val nowRe = android.os.SystemClock.elapsedRealtime()
                                    if (nowRe - nativeStackRehideDiagAt > 1500L) {
                                        nativeStackRehideDiagAt = nowRe
                                        LockIslandHook.diag("native stack: re-hidden system reveal before frame")
                                    }
                                }
                            } else if (stack.visibility == View.VISIBLE && stack.alpha > 0.01f) {
                                // v1.3.82 第一条消息到达前岛上没有卡片（已退出/原生通知栈未隐藏）：SystemUI 会先把原厂通知
                                // 画出来等下一轮 400ms tick；在预绘制前发现可展示通知就立刻隐藏原生栈并马上触发 tick 出胶囊，
                                // 避免第一条消息先闪一下系统通知样式。
                                val pendingNotif = try {
                                    collectNotifs().any { it.sbn.packageName != "io.github.sfour1977.honorlive" }
                                } catch (_: Throwable) { false }
                                if (pendingNotif) {
                                    hideStackKeepRows()
                                    if (screenInteractive) {
                                        handler.post { try { if (isNormalKeyguardLocked()) tickSafe() } catch (_: Throwable) {} }
                                    }
                                    val nowRe = android.os.SystemClock.elapsedRealtime()
                                    if (nowRe - nativeStackRehideDiagAt > 800L) {
                                        nativeStackRehideDiagAt = nowRe
                                        LockIslandHook.diag("native stack: pre-hidden first reveal -> kick tick")
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                    true
                }
            } catch (_: Throwable) {}
            handler.postDelayed({
                val cfg = Config.read()
                cachedCfg = cfg
                Island.globalCfg = cfg
                lastDisableFpAvoid = cfg.disableFingerprintAvoidance
                if (cfg.enabled && cfg.disableFingerprintAvoidance) {
                    Island.triggerAreaRefreshForFingerprintToggle()
                }
            }, 600L)
            // v1.6.17 自适应 tick：亮屏 400ms；熄屏/AOD 时降频到 2s（仅做兜底同步，tick 内部直接跳过重活）
            handler.post(object : Runnable {
                override fun run() {
                    try { tick() } catch (t: Throwable) {
                        LockIslandHook.diag("tick failed: ${t.javaClass.name}: ${t.message}")
                    }
                    handler.postDelayed(this, if (screenInteractive) 400L else 2000L)
                }
            })
            // v1.3.25 秒表/倒计时 50ms 原地刷新（无时钟卡片降频到 250ms；熄屏/AOD 降频到 2s 且不刷新 UI）
            handler.post(object : Runnable {
                override fun run() {
                    var active = false
                    if (screenInteractive) {
                        try { active = clockTick() } catch (_: Throwable) {}
                    }
                    val delay = when {
                        !screenInteractive -> 2000L
                        active -> 50L
                        else -> 250L
                    }
                    handler.postDelayed(this, delay)
                }
            })
            // v1.3.88 手电筒状态/亮度监听（独立胶囊与展开滑杆共用）
            try {
                FlashlightSupport.start(ctx)
                FlashlightSupport.addListener(flashlightListener)
            } catch (t: Throwable) {
                LockIslandHook.diag("flashlight: init failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        private fun panelRoot(): ViewGroup? {
            var v: View? = stack
            val fallback: ViewGroup? = stack.parent as? ViewGroup
            while (v != null) {
                if (v.javaClass.name == LockIslandHook.PANEL_CLASS) return v as ViewGroup
                v = v.parent as? View
            }
            return fallback
        }

        private fun naviPackageOf(card: IslandCard): String? {
            val p = card.pkg.lowercase(java.util.Locale.ROOT)
            val direct = when {
                p == "com.baidu.baidumap" || p.contains("baidumap") -> ImmersiveNaviHost.PKG_BAIDU
                p == "com.autonavi.minimap" || p.contains("autonavi") -> ImmersiveNaviHost.PKG_AMAP
                else -> null
            }
            val catNav = card.notif?.sbn?.notification?.category == Notification.CATEGORY_NAVIGATION
            val text = (card.title + " " + card.subtitle).lowercase(java.util.Locale.ROOT)
            val navText = text.contains("导航") || text.contains("骑行") || text.contains("步行") ||
                text.contains("驾车") || text.contains("路线") || text.contains("剩余")
            if (direct != null) {
                if (card.feed?.type == "nav" || card.live?.isNav == true || catNav ||
                    card.tier == CardTier.LIVE || navText
                ) return direct
                return null
            }
            // 荣耀动态实况可能由 com.hihonor.assistant 托管，pkg 不是地图 App 本身，
            // 需按卡片标题/服务名/可见文本识别实际地图来源（例如「百度地图」实况卡）。
            if (card.feed?.type == "nav" || card.live?.isNav == true || card.tier == CardTier.LIVE) {
                val blob = buildString {
                    append(card.title).append(' ').append(card.subtitle).append(' ')
                    append(card.live?.serviceName ?: "").append(' ')
                    card.live?.rawTexts?.forEach { append(it).append(' ') }
                }
                if (blob.contains("百度地图") || blob.contains("baidu", ignoreCase = true)) return ImmersiveNaviHost.PKG_BAIDU
                if (blob.contains("高德") || blob.contains("amap", ignoreCase = true) ||
                    blob.contains("autonavi", ignoreCase = true)
                ) return ImmersiveNaviHost.PKG_AMAP
            }
            return null
        }

        /** v1.4.9 导航展开卡内嵌真实地图：卡片构建时把地图 SurfaceView 放进卡片 Glass 容器底层。 */
        private fun bindNaviMapIntoCard(container: FrameLayout, card: IslandCard): Boolean {
            if (!cachedCfg.enabled || !cachedCfg.immersiveNaviEnabled) return false
            val pkg = naviPackageOf(card) ?: return false
            val host = immersiveNavi ?: ImmersiveNaviHost(ctx).also { immersiveNavi = it }
            host.attachTo(container, card.id, pkg)
            LockIslandHook.diag("immersive: card map requested card=${card.id} pkg=$pkg")
            return true
        }

        /** 动态实况导航卡对应的真实地图包名；普通实况/非导航返回 null */
        private fun naviLivePkg(card: IslandCard?): String? {
            if (card == null) return null
            if (card.live?.isNav != true) return null
            return try { naviPackageOf(card) } catch (_: Throwable) { null }
        }

        /** 按展开卡的同一套几何把卡片容器停靠在屏幕上方（完全不可见），让 SurfaceView 完成布局并保持地图预热 */
        private fun layoutParkedNavCard(panel: ViewGroup): Boolean {
            val holder = liveHolder ?: return false
            val panelW = panel.width.takeIf { it > 0 } ?: stack.width
            val panelH = panel.height.takeIf { it > 0 } ?: return false
            if (panelW <= 0 || panelH <= 0) return false
            val pLoc = IntArray(2)
            panel.getLocationOnScreen(pLoc)
            var anchorTop = -1
            for (a in listOf(leftShortcut, rightShortcut)) {
                if (a != null && a.isAttachedToWindow && a.width > 0 && a.height > 0) {
                    val aLoc = IntArray(2)
                    a.getLocationOnScreen(aLoc)
                    val t = aLoc[1] - pLoc[1]
                    if (t > (panelH * 0.55f).toInt() && (anchorTop < 0 || t < anchorTop)) anchorTop = t
                }
            }
            val side = dp(5)
            val cardW = (panelW - side * 2).coerceAtLeast(dp(300))
            val bottomLimit = if (anchorTop > 0) anchorTop - dp(10) else panelH - dp(84)
            val minClockTop = dp(132)
            val desiredDp = livePanel?.preferredHeightDp() ?: 384
            val maxH = (bottomLimit - minClockTop - dp(10)).coerceAtLeast(dp(250))
            val cardH = dp(desiredDp).coerceAtMost(maxH).coerceAtLeast(dp(240))
            val cardTop = (bottomLimit - cardH).coerceAtLeast(minClockTop)
            // 用负 topMargin 真正把容器布局到窗口上方（不是 translation）：SurfaceView 的独立图层也会随布局位置移出屏幕
            val parkedTop = -(cardH + dp(200))
            val lp = holder.layoutParams as? FrameLayout.LayoutParams
            if (lp == null || lp.width != cardW || lp.height != cardH || lp.topMargin != parkedTop || lp.leftMargin != side) {
                holder.layoutParams = FrameLayout.LayoutParams(cardW, cardH).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = side
                    topMargin = parkedTop
                }
                holder.requestLayout()
            }
            liveCardW = cardW
            liveCardTop = cardTop
            liveCardH = cardH
            try { holder.animate().cancel() } catch (_: Throwable) {}
            holder.pivotX = cardW / 2f
            holder.pivotY = cardH / 2f
            holder.alpha = 1f
            holder.scaleX = 1f
            holder.scaleY = 1f
            holder.translationX = 0f
            holder.translationY = 0f
            return true
        }

        /** 把已绑定的导航卡容器移到屏幕外并隐藏地图 Surface（Surface 与桥接仍存活） */
        private fun parkHolderOffscreen(reason: String) {
            val panel = panelRoot() ?: return
            if (!layoutParkedNavCard(panel)) return
            liveRoot?.visibility = View.VISIBLE
            LockIslandHook.diag("live: park nav holder ($reason) bound=${livePanel?.currentBoundId()}")
        }

        /** 关闭大卡收尾前判断：当前绑定的导航卡是否值得留在后台预热 */
        private fun markNaviPreloadAfterClose(): Boolean {
            val boundId = livePanel?.currentBoundId() ?: return false
            val card = cards.firstOrNull { it.id == boundId }
                ?: liveCards.firstOrNull { it.id == boundId }
                ?: liveStickyCard
            val pkg = naviLivePkg(card) ?: return false
            val cfg = cachedCfg
            if (!cfg.enabled || !cfg.liveWindowEnabled || !cfg.immersiveNaviEnabled) return false
            if (!isKeyguardBaseLocked() || Island.isInMusicKeyguardMode()) return false
            if (livePanel?.isNaviHosted() != true) return false
            livePreloadParked = true
            livePreloadPkg = pkg
            liveNaviHostId = boundId
            return true
        }

        /** 释放导航预热：解锁/卡片结束/设置关闭时调用，断开地图服务并把卡片容器藏起来 */
        private fun disposeNaviPreload(reason: String) {
            if (!livePreloadParked && liveNaviHostId == null) return
            livePreloadParked = false
            livePreloadPkg = null
            liveNaviHostId = null
            try { livePanel?.card?.let { c -> immersiveNavi?.detachFrom(c) } } catch (_: Throwable) {}
            try { immersiveNavi?.update(null, false) } catch (_: Throwable) {}
            if (!liveWindowOpen) liveRoot?.visibility = View.GONE
            LockIslandHook.diag("live: nav preload disposed reason=$reason")
        }

        /** 熄屏时把当前展开的导航卡容器连同地图移到屏幕外（不销毁 Surface），亮屏直接复位复用 */
        private fun parkHolderOffscreenForPowerOff(): Boolean {
            val panel = panelRoot() ?: return false
            val boundId = livePanel?.currentBoundId() ?: return false
            val card = cards.firstOrNull { it.id == boundId } ?: liveCards.firstOrNull { it.id == boundId }
            if (naviLivePkg(card) == null || livePanel?.isNaviHosted() != true) return false
            if (!layoutParkedNavCard(panel)) return false
            liveRoot?.visibility = View.VISIBLE
            return true
        }

        /** 锁屏空闲（无大卡展开）时预热锁屏上第一张动态导航卡：地图卡停靠在屏幕外，SurfaceView 已完成布局并画出地图 */
        private fun preloadNaviIfNeeded(allCards: List<IslandCard>, baseLocked: Boolean, inMusicKeyguard: Boolean) {
            val cfg = cachedCfg
            val allowed = cfg.enabled && cfg.liveWindowEnabled && cfg.immersiveNaviEnabled &&
                baseLocked && !inMusicKeyguard && screenInteractive &&
                !liveWindowOpen && !animatingLive && !liveMorphActive && !expanded &&
                !swipingCard && !animatingDeckSwitch && !liveCapsuleHidden && !isShadeOverlayOpen()
            if (!allowed) return
            val navCard = allCards.firstOrNull { naviLivePkg(it) != null }
            if (navCard == null) {
                if (livePreloadParked) disposeNaviPreload("no-nav-card")
                return
            }
            val pkg = naviLivePkg(navCard) ?: return
            val panel = panelRoot() ?: return
            if (livePreloadParked && livePanel?.currentBoundId() == navCard.id &&
                liveNaviHostId == navCard.id && livePanel?.isNaviHosted() == true) {
                return
            }
            val lr = ensureLiveRoot(panel) ?: return
            liveCards = listOf(navCard)
            liveIndex = 0
            liveNaviHostId = null
            livePanel?.bind(navCard, 0, 1)
            livePreloadPkg = pkg
            livePreloadParked = true
            parkHolderOffscreen("preload")
            lr.visibility = View.VISIBLE
            LockIslandHook.diag("live: preload nav card=${navCard.id} pkg=$pkg")
        }

        /** 锁屏导航卡内嵌地图：展开态保持当前地图；空闲态保持预热地图服务存活。 */
        private fun syncImmersiveNavi(allCards: List<IslandCard>, baseLocked: Boolean, inMusicKeyguard: Boolean) {
            val cfg = cachedCfg
            if (!cfg.enabled || !cfg.immersiveNaviEnabled) {
                immersiveNavi?.update(null, false)
                return
            }
            if (!liveWindowOpen) {
                if (livePreloadParked) {
                    val boundId = livePanel?.currentBoundId()
                    val card = allCards.firstOrNull { boundId != null && it.id == boundId }
                        ?: cards.firstOrNull { boundId != null && it.id == boundId }
                    val pkg = naviLivePkg(card)
                    if (pkg != null && baseLocked && !inMusicKeyguard) {
                        immersiveNavi?.update(pkg, true)
                    } else {
                        disposeNaviPreload("sync-inactive")
                    }
                } else {
                    immersiveNavi?.update(null, false)
                }
                return
            }
            val boundId = livePanel?.currentBoundId()
            val card = allCards.firstOrNull { boundId != null && it.id == boundId }
                ?: liveCards.getOrNull(liveIndex)
                ?: allCards.getOrNull(activeCardIndex)
            val pkg = card?.let { naviPackageOf(it) }
            if (pkg == null) {
                immersiveNavi?.update(null, false)
                return
            }
            val host = immersiveNavi ?: ImmersiveNaviHost(ctx).also { immersiveNavi = it }
            // 熄屏时展开的导航卡已被停靠到屏幕外，地图继续保活不释放；等真正解锁/离开锁屏才释放
            val show = baseLocked && !inMusicKeyguard && !expanded && !isShadeOverlayOpen()
            host.update(pkg, show)
        }

        /** v1.3.95 判断缓存的快捷按钮视图是否仍然有效；锁屏编辑/切换左右快捷按钮时旧视图会被移除重建 */
        private fun isShortcutViewUsable(v: View?): Boolean {
            if (v == null) return false
            val parent = v.parent as? ViewGroup ?: return false
            return v.isAttachedToWindow && parent.isAttachedToWindow && v.width > 0 && v.height > 0 &&
                v.visibility == View.VISIBLE && v.windowVisibility == View.VISIBLE
        }

        private fun resetShortcutSyncState() {
            shortcutSynced = false
            lastShortcutSyncedSide = -1
            lastShortcutSyncedBottom = -1
            lastShortcutSyncedBtnH = -1
            lastShortcutSyncedHostW = -1
            lastShortcutSyncCheckAt = 0L
            pendingShortcutSide = -1
            pendingShortcutBottom = -1
            pendingShortcutBtnH = -1
            pendingShortcutHostW = -1
            pendingShortcutSince = 0L
        }

        private fun findShortcuts(panel: ViewGroup, force: Boolean = false) {
            // v1.3.95 快捷按钮允许单侧开启，也允许在锁屏编辑里随时开关/替换；缓存视图失效时重新绑定当前树里的真实按钮
            val cacheUsable = shortcutPanelRef === panel && isShortcutViewUsable(leftShortcut) && isShortcutViewUsable(rightShortcut)
            if (!force && cacheUsable) return
            var newL: View? = null
            var newR: View? = null
            fun walk(v: View) {
                when (v.javaClass.name) {
                    "com.hihonor.keyguard.view.FlashlightToolLayout" -> if (isShortcutViewUsable(v) && (newL == null || !isShortcutViewUsable(newL))) newL = v
                    "com.hihonor.keyguard.view.BottomToolsLayout" -> if (isShortcutViewUsable(v) && (newR == null || !isShortcutViewUsable(newR))) newR = v
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            try { walk(panel) } catch (_: Throwable) {}
            if (newL == null || newR == null) {
                try {
                    val rootView = panel.rootView
                    if (rootView != null && rootView !== panel) walk(rootView)
                } catch (_: Throwable) {}
            }
            val pickedL = newL ?: leftShortcut?.takeIf { isShortcutViewUsable(it) && (it.parent as? ViewGroup)?.isAttachedToWindow == true }
            val pickedR = newR ?: rightShortcut?.takeIf { isShortcutViewUsable(it) && (it.parent as? ViewGroup)?.isAttachedToWindow == true }
            val changed = pickedL !== leftShortcut || pickedR !== rightShortcut
            leftShortcut = pickedL
            rightShortcut = pickedR
            shortcutPanelRef = panel
            if (changed) {
                resetShortcutSyncState()
                LockIslandHook.diag("probe: shortcuts rebound left=${pickedL != null} right=${pickedR != null}")
            }
        }

        private fun findCircleButton(container: View?): View? {
            if (container == null) return null
            var best: View? = null
            fun walk(v: View) {
                if (v.visibility == View.VISIBLE && v.width in dp(32)..dp(72) && v.height in dp(32)..dp(72)) {
                    if (Math.abs(v.width - v.height) <= dp(8)) {
                        if (best == null || v.width < best!!.width) best = v
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(container)
            return best ?: container
        }

        private fun syncCapsuleToShortcuts(host: ViewGroup) {
            val cHost = capsuleHost ?: return
            val cap = capsule ?: return
            val back = backCapsule ?: return
            // v1.3.93 锁屏快捷按钮在冷启动/解锁过渡期间会继续布局，不能只同步一次后永久冻结；
            // 定期复核真实坐标，布局稳定后自动纠正胶囊位置/宽度，避免胶囊悬空偏到上方。
            val nowCheck = SystemClock.elapsedRealtime()
            if (shortcutSynced && nowCheck - lastShortcutSyncCheckAt < 700L) return
            lastShortcutSyncCheckAt = nowCheck
            if (!host.isAttachedToWindow || host.width <= 0 || host.height <= 0) return
            val panel = panelRoot() ?: host
            findShortcuts(panel)
            val lBtn = findCircleButton(leftShortcut)
            val rBtn = findCircleButton(rightShortcut)
            val lOk = leftShortcut != null && lBtn != null && lBtn.isAttachedToWindow && lBtn.width > 0 && lBtn.height > 0
            val rOk = rightShortcut != null && rBtn != null && rBtn.isAttachedToWindow && rBtn.width > 0 && rBtn.height > 0
            // v1.3.95 左右快捷按钮允许只开一侧（另一侧为“无”）；单侧也能按另一侧对称基准定位胶囊
            if (!lOk && !rOk) return

            val hostLoc = IntArray(2)
            host.getLocationOnScreen(hostLoc)
            val gap = dp(12)
            // v1.3.96 每个候选按钮记录 [对称边距需求, 按钮高度, 宿主坐标系里的垂直中心]
            val candidates = ArrayList<IntArray>(2)
            if (lOk && lBtn != null) {
                val loc = IntArray(2)
                lBtn.getLocationOnScreen(loc)
                val lLeft = loc[0] - hostLoc[0]
                val lTop = loc[1] - hostLoc[1]
                if (lLeft >= 0 && lLeft < host.width && lTop >= 0 && lTop < host.height) {
                    candidates.add(intArrayOf(lLeft + lBtn.width + gap, lBtn.height, lTop + lBtn.height / 2))
                }
            }
            if (rOk && rBtn != null) {
                val loc = IntArray(2)
                rBtn.getLocationOnScreen(loc)
                val rLeft = loc[0] - hostLoc[0]
                val rTop = loc[1] - hostLoc[1]
                if (rLeft > 0 && rLeft < host.width && rTop >= 0 && rTop < host.height) {
                    candidates.add(intArrayOf((host.width - rLeft) + gap, rBtn.height, rTop + rBtn.height / 2))
                }
            }
            // 未完成布局/快捷按钮尚未出现在宿主区域内时跳过，等待下一轮稳定坐标
            if (candidates.isEmpty()) return
            // v1.3.96 长按上滑手电筒/相机快捷按钮时，被拖动的那一侧会持续悬在上方（不是过渡动画，600ms 去抖会误判为稳定）。
            // 始终只跟随仍停靠在底部的那一侧；被抬起的一侧不参与垂直与水平锚点计算，胶囊保持原位。
            val dockedCenterY = candidates.maxOf { it[2] }
            val anchorDistFromBottom = host.height - dockedCenterY
            // 停靠时按钮中心距宿主底部约 60dp；超过 78dp 说明两侧都在被拖动或布局未归位，直接跳过不改位置
            if (anchorDistFromBottom > dp(78)) return
            val sameRow = candidates.filter { Math.abs(it[2] - dockedCenterY) <= dp(18) }
            var sideNeed = -1
            var refBtnH = Int.MAX_VALUE
            for (c in sameRow) {
                sideNeed = Math.max(sideNeed, c[0])
                refBtnH = Math.min(refBtnH, c[1])
            }
            if (sideNeed < 0 || refBtnH == Int.MAX_VALUE) return
            val btnH = refBtnH.coerceIn(dp(44), dp(54))
            val sideMargin = sideNeed.coerceIn(dp(72), dp(112))
            val extraStackSpace = dp(6)
            val bottomMargin = (host.height - dockedCenterY - btnH / 2 - extraStackSpace).coerceIn(dp(10), dp(96))
            // 稳定采样去抖：快捷按钮在解锁上滑/按压/组件切换动画中会临时位移，不能跟着它重排胶囊；
// 只有同一组坐标连续保持约 800ms 才视为真实布局并应用（6px 容差避免反复重排）。
            val sameAsPending = sideMargin == pendingShortcutSide && bottomMargin == pendingShortcutBottom &&
                btnH == pendingShortcutBtnH && host.width == pendingShortcutHostW
            if (!sameAsPending) {
                pendingShortcutSide = sideMargin
                pendingShortcutBottom = bottomMargin
                pendingShortcutBtnH = btnH
                pendingShortcutHostW = host.width
                pendingShortcutSince = nowCheck
                return
            }
            if (nowCheck - pendingShortcutSince < 600L) return
            val unchanged = shortcutSynced &&
                Math.abs(sideMargin - lastShortcutSyncedSide) <= 6 &&
                Math.abs(bottomMargin - lastShortcutSyncedBottom) <= 6 &&
                btnH == lastShortcutSyncedBtnH &&
                host.width == lastShortcutSyncedHostW
            if (unchanged) return
            if (swipingCard || pullingExpand || animatingDeckSwitch || animatingCapsule ||
                animatingLive || liveMorphActive || liveWindowOpen || expanded) return
            lastShortcutSyncedSide = sideMargin
            lastShortcutSyncedBottom = bottomMargin
            lastShortcutSyncedBtnH = btnH
            lastShortcutSyncedHostW = host.width
            capsuleBaseSideMargin = sideMargin
            capsuleBaseWidthPx = (host.width - sideMargin * 2).coerceAtLeast(dp(120))

            val hostLp = cHost.layoutParams as? FrameLayout.LayoutParams ?: return
            hostLp.height = btnH + extraStackSpace
            hostLp.leftMargin = sideMargin
            hostLp.rightMargin = sideMargin
            hostLp.bottomMargin = bottomMargin
            cHost.layoutParams = hostLp

            // 紧贴底部的容器高度，绝不向上覆盖音乐播控卡片区域
            val rootH = bottomMargin + btnH + extraStackSpace + dp(28)
            root?.let { r ->
                when (val rLp = r.layoutParams) {
                    is RelativeLayout.LayoutParams -> {
                        if (rLp.height != rootH) {
                            rLp.height = rootH
                            rLp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                            r.layoutParams = rLp
                        }
                    }
                    is FrameLayout.LayoutParams -> {
                        if (rLp.height != rootH) {
                            rLp.height = rootH
                            rLp.gravity = Gravity.BOTTOM
                            r.layoutParams = rLp
                        }
                    }
                }
            }

            (cap.layoutParams as? FrameLayout.LayoutParams)?.let { capLp ->
                capLp.height = btnH
                cap.layoutParams = capLp
            }
            (back.layoutParams as? FrameLayout.LayoutParams)?.let { bLp ->
                bLp.height = btnH
                back.layoutParams = bLp
            }
            (pageDots?.layoutParams as? FrameLayout.LayoutParams)?.let { dLp ->
                dLp.topMargin = (btnH - dp(7)).coerceAtLeast(0)
                pageDots?.layoutParams = dLp
            }
            (deckClip?.layoutParams as? FrameLayout.LayoutParams)?.let { dlp ->
                dlp.height = btnH + dp(56)
                dlp.topMargin = -dp(30)
                deckClip?.layoutParams = dlp
            }
            val brH = dp(16)
            val brTop = ((btnH - brH) / 2).coerceAtLeast(0)
            (bracketLeft?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = brTop
                bracketLeft?.layoutParams = lp
            }
            (bracketRight?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = brTop
                bracketRight?.layoutParams = lp
            }
            val cornerH = btnH + dp(8)
            bracketCornerLeft?.setCapsuleHeight(btnH)
            bracketCornerRight?.setCapsuleHeight(btnH)
            (bracketCornerLeft?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.height = cornerH
                lp.topMargin = 0
                lp.leftMargin = -dp(3)
                bracketCornerLeft?.layoutParams = lp
            }
            (bracketCornerRight?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.height = cornerH
                lp.topMargin = 0
                lp.rightMargin = -dp(3)
                bracketCornerRight?.layoutParams = lp
            }
            Island.seedColorsFromShortcut(rightShortcut ?: leftShortcut)
            applyAdaptiveAppearance()
            cap.refreshNativeBlur(force = true)
            back.refreshNativeBlur(force = true)
            capsuleHostWidthNow = 0
            capsuleHostWidthGoal = -1
            resetDeckRestState()
            capsuleHostWidthGoal = -1

            shortcutSynced = true
            LockIslandHook.diag(
                "probe: shortcut synced in ${host.javaClass.simpleName} -> capsule h=$btnH side=$sideMargin bottom=$bottomMargin"
            )
        }

        /** v1.3.24 媒体封面黑胶式自转：仅旋转 art 图片本身，圆形裁切/固定描边/布局尺寸均不变 */
        private fun musicTrackKey(card: IslandCard): String {
            val md = card.media?.metadata
            val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: card.title
            val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: card.subtitle
            val album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
            val mediaId = md?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) ?: ""
            val duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            // 网易云/荣耀音乐播放时会把 METADATA_KEY_TITLE 改成滚动歌词，不能用 title 做切歌判定，
            // 否则每滚一句歌词都会把封面旋转角度清零；优先用 mediaId / 时长+歌手+专辑，全缺时才兜底 title。
            val fallbackTitle = if (mediaId.isEmpty() && duration <= 0L) title else ""
            return "$mediaId|$artist|$album|$duration|$fallbackTitle|${card.pkg}"
        }

        private fun cancelArtAnim(slot: CardSlotViews?, resetAngle: Boolean) {
            if (slot == null) return
            val a = slot.artAnim
            slot.artAnim = null
            if (a != null) {
                try { a.cancel() } catch (_: Throwable) {}
            }
            if (resetAngle) slot.art.rotation = 0f
        }

        private fun applyArtAnimPlaying(slot: CardSlotViews, wantPlaying: Boolean) {
            val art = slot.art
            if (!wantPlaying) {
                val a = slot.artAnim ?: return
                try { if (a.isStarted && !a.isPaused) a.pause() } catch (_: Throwable) {}
                return
            }
            val cur = slot.artAnim
            if (cur != null) {
                try {
                    if (cur.isPaused) cur.resume()
                    else if (!cur.isStarted) cur.start()
                } catch (_: Throwable) {}
                return
            }
            val from = art.rotation
            val a = ObjectAnimator.ofFloat(art, View.ROTATION, from, from + 360f).apply {
                duration = 10000L
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
            }
            slot.artAnim = a
            try {
                a.start()
            } catch (t: Throwable) {
                LockIslandHook.diag("art: rotation start failed: ${t.message}")
            }
        }

        private fun pauseAllArtRotation() {
            frontSlot?.artAnim?.let { a -> try { if (a.isStarted && !a.isPaused) a.pause() } catch (_: Throwable) {} }
            backSlot?.artAnim?.let { a -> try { if (a.isStarted && !a.isPaused) a.pause() } catch (_: Throwable) {} }
        }

        private fun updateMusicArtRotation(slot: CardSlotViews, card: IslandCard) {
            val key = musicTrackKey(card)
            if (slot.artTrackKey != key) {
                cancelArtAnim(slot, resetAngle = true)
                slot.artTrackKey = key
                LockIslandHook.diag("art: track changed -> reset angle 0 key=$key")
            }
            applyArtAnimPlaying(slot, card.playing)
        }

        private fun resetArtForNonMusic(slot: CardSlotViews) {
            cancelArtAnim(slot, resetAngle = true)
            slot.artTrackKey = null
            if (slot.art.alpha != 1f) slot.art.alpha = 1f
        }

        private fun resetAllArtRotation() {
            frontSlot?.let { resetArtForNonMusic(it) }
            backSlot?.let { resetArtForNonMusic(it) }
        }

        /** v1.3.25 多条通知聚合胶囊：按实际通知数量动态加宽图标槽；v1.3.84 支持 5 枚（约 75dp，32dp 图标 + 2/3 遮盖） */
        private fun applyStackArtStyle(slot: CardSlotViews, count: Int) {
            val wrap = slot.artWrap
            val lp = wrap.layoutParams as? LinearLayout.LayoutParams ?: return
            val w = dp(NotificationStackDrawable.widthDpForCount(count))
            val h = dp(32)
            val ml = dp(4)
            if (lp.width != w || lp.height != h || lp.leftMargin != ml) {
                lp.width = w
                lp.height = h
                lp.leftMargin = ml
                wrap.layoutParams = lp
            }
            val art = slot.art
            art.scaleType = ImageView.ScaleType.FIT_CENTER
            art.setPadding(0, 0, 0, 0)
            art.background = null
            art.outlineProvider = null
            art.clipToOutline = false
            slot.artRing.visibility = View.GONE
        }

        private fun isClockCard(card: IslandCard?): Boolean {
            if (card == null) return false
            if (card.clock != null) return true
            return card.pkg == "com.hihonor.deskclock" &&
                (card.title.contains("秒表") || card.title.contains("倒计时"))
        }

        private fun isStopwatchCard(card: IslandCard?): Boolean {
            if (card == null) return false
            val c = card.clock
            if (c != null) return !c.countDown
            return card.pkg == "com.hihonor.deskclock" && card.title.contains("秒表")
        }

        private fun isRecorderCard(card: IslandCard?): Boolean {
            if (card == null) return false
            if (card.recorder != null) return true
            if (card.pkg != RecorderSupport.PKG) return false
            // v1.3.67 播放已有录音时系统也会发 soundrecorder 通知/媒体会话，不要误判为“录音中”胶囊
            val isPlayback = card.title.contains("播放") || card.subtitle.contains("播放")
            return !isPlayback && (card.title.contains("录音") || card.title.contains("暂停"))
        }

        private fun isFlashlightCard(card: IslandCard?): Boolean =
            card?.flashlight != null

        private fun isCompactServiceCard(card: IslandCard?): Boolean =
            isClockCard(card) || isRecorderCard(card) || isFlashlightCard(card)

        private fun isTimeDrivenPkg(pkg: String?): Boolean =
            pkg == "com.hihonor.deskclock" || pkg == RecorderSupport.PKG

        /** v1.3.64 时钟标准胶囊右侧状态文案：运行中 / 已暂停 / 已完成 */
        private fun clockStatusText(card: IslandCard?, shown: String? = null): String {
            if (card == null) return ""
            val c = card.clock
            val t = (shown ?: card.subtitle).trim()
            val title = card.title
            return when {
                c?.chronometerVisible == true -> "运行中"
                c?.countDown == true && (title.contains("完成") || title.contains("结束") || t == "00:00" || t == "0:00") -> "已完成"
                else -> "已暂停"
            }
        }

        private fun clockPrimaryColor(): Int =
            if (Island.isDarkForeground) Color.argb(235, 24, 24, 28) else Color.argb(248, 255, 255, 255)

        private fun clockSubColor(): Int =
            if (Island.isDarkForeground) Color.argb(198, 24, 24, 28) else Color.argb(198, 255, 255, 255)

        /** v1.3.28 时钟卡（秒表/倒计时）：标准宽度胶囊 + 加粗大号主数据 + 系统主题风格线性图标 */
        /** v1.3.63 录音卡复用同一套排版，图标改用系统录音应用图标 */
        /** v1.3.64 统一胶囊尺寸：与普通胶囊同宽，左侧图标 + 中间标题/大号时间 + 右侧状态/迷你声波 */
        /** v1.3.88 手电筒卡：与录音同级紧凑胶囊，白底琥珀图标 + 右侧亮度文字 */
        private fun applyClockCardStyle(slot: CardSlotViews, enabled: Boolean, recorder: Boolean = false, recorderPaused: Boolean = false, stopwatch: Boolean = false, flashlight: Boolean = false) {
            val root = slot.root
            val wrap = slot.artWrap
            val art = slot.art
            val texts = slot.texts
            val titleRow = slot.titleRow
            val title = slot.title
            val sub = slot.sub
            val dot = slot.liveDot
            val badge = slot.badge
            val wave = slot.miniWave
            if (enabled) {
                slot.isClockStyle = true
                slot.isRecorderStyle = recorder
                slot.isFlashlightStyle = flashlight
                root.gravity = Gravity.CENTER_VERTICAL
                // v1.3.67 录音采用紧凑标准胶囊；秒表/倒计时使用同样的 32dp 图标托与状态文案，
                // 秒表仅收紧时间字号与边距，保证「00:12.34 + 运行中」完整显示
                val compact = recorder || flashlight
                val wrapDp = when {
                    flashlight -> 30
                    recorder -> 26
                    else -> 32
                }
                val wrapMargin = if (compact) 2 else 4
                root.setPadding(
                    dp(if (compact) 4 else 6), 0,
                    dp(if (flashlight) 9 else if (compact || stopwatch) 8 else 12), 0
                )
                (wrap.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    if (lp.width != dp(wrapDp) || lp.height != dp(wrapDp) || lp.leftMargin != dp(wrapMargin)) {
                        lp.width = dp(wrapDp); lp.height = dp(wrapDp); lp.leftMargin = dp(wrapMargin)
                        wrap.layoutParams = lp
                    }
                }
                texts.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    leftMargin = dp(if (flashlight) 8 else if (compact) 7 else if (stopwatch) 8 else 10)
                    rightMargin = dp(if (compact) 2 else if (stopwatch) 1 else 4)
                }
                titleRow.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                title.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
                title.textSize = if (compact || stopwatch) 13f else 13.5f
                title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                title.letterSpacing = 0f
                sub.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(1) }
                sub.textSize = if (stopwatch) 19.5f else 20.5f
                sub.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                try { sub.fontFeatureSettings = "tnum" } catch (_: Throwable) {}
                sub.letterSpacing = 0f
                sub.setTextColor(clockPrimaryColor())
                // 右侧状态文字（时钟显示 运行中/已暂停/已完成；手电筒显示 亮度 xx%）
                badge.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(if (compact) 0 else if (stopwatch) 4 else 6)
                    rightMargin = dp(if (compact) 0 else if (stopwatch) 0 else 2)
                }
                badge.textSize = if (compact || stopwatch) 10.5f else 11.5f
                badge.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                badge.background = null
                badge.setPadding(0, 0, 0, 0)
                badge.setTextColor(clockSubColor())
                // 右侧迷你声波（录音显示）
                wave.layoutParams = if (compact) {
                    LinearLayout.LayoutParams(dp(32), dp(16)).apply {
                        leftMargin = dp(5); rightMargin = dp(4)
                    }
                } else {
                    LinearLayout.LayoutParams(dp(48), dp(24)).apply {
                        leftMargin = dp(4); rightMargin = dp(2)
                    }
                }
                if (flashlight) {
                    (dot.background as? GradientDrawable)?.setColor(Color.rgb(246, 186, 62))
                    // 手电筒：白色圆形徽章 + 琥珀色手电筒图标（贴合已确认效果图）
                    art.scaleType = ImageView.ScaleType.FIT_CENTER
                    art.setPadding(dp(6), dp(6), dp(6), dp(6))
                    art.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.rgb(246, 242, 236))
                        setStroke(Math.max(1, dpf(0.8f).toInt()), Color.argb(52, 0, 0, 0))
                    }
                    art.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setOval(0, 0, view.width, view.height)
                        }
                    }
                    art.clipToOutline = true
                    art.invalidateOutline()
                    slot.artRing.visibility = View.GONE
                } else if (recorder) {
                    (dot.background as? GradientDrawable)?.setColor(
                        if (recorderPaused) Color.argb(225, 168, 168, 176) else Color.rgb(255, 74, 61)
                    )
                    // 录音胶囊/展开卡直接使用系统录音应用图标，跟随系统图标同步更新
                    art.scaleType = ImageView.ScaleType.FIT_CENTER
                    art.setPadding(0, 0, 0, 0)
                    art.background = null
                    art.outlineProvider = null
                    art.clipToOutline = false
                    slot.artRing.visibility = View.GONE
                } else {
                    (dot.background as? GradientDrawable)?.setColor(Color.argb(238, 143, 223, 115))
                    // 左侧系统主题风格白色线性秒表/沙漏图标 + 磨砂圆底托
                    art.scaleType = ImageView.ScaleType.FIT_CENTER
                    val iconPad = if (compact) 3 else 4
                    art.setPadding(dp(iconPad), dp(iconPad), dp(iconPad), dp(iconPad))
                    art.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        val dark = Island.isDarkForeground
                        setColor(if (dark) Color.argb(30, 0, 0, 0) else Color.argb(28, 255, 255, 255))
                        setStroke(
                            Math.max(1, dpf(0.8f).toInt()),
                            if (dark) Color.argb(58, 0, 0, 0) else Color.argb(76, 255, 255, 255)
                        )
                    }
                    art.outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setOval(0, 0, view.width, view.height)
                        }
                    }
                    art.clipToOutline = true
                    art.invalidateOutline()
                    slot.artRing.visibility = View.GONE
                }
            } else {
                slot.isClockStyle = false
                slot.isRecorderStyle = false
                slot.isFlashlightStyle = false
                slot.clockCompactW = 0
                root.gravity = Gravity.CENTER_VERTICAL
                root.setPadding(dp(6), 0, dp(6), 0)
                (wrap.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    if (lp.width != dp(32) || lp.height != dp(32) || lp.leftMargin != dp(4)) {
                        lp.width = dp(32); lp.height = dp(32); lp.leftMargin = dp(4)
                        wrap.layoutParams = lp
                    }
                }
                texts.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    leftMargin = dp(9)
                    rightMargin = dp(4)
                }
                titleRow.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                title.layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                title.textSize = 12.5f
                title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                title.letterSpacing = 0f
                sub.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
                sub.textSize = 10.5f
                sub.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                try { sub.fontFeatureSettings = "tnum" } catch (_: Throwable) {}
                sub.letterSpacing = 0f
                sub.setTextColor(if (Island.isDarkForeground) Color.argb(175, 24, 24, 28) else Color.argb(185, 255, 255, 255))
                (dot.background as? GradientDrawable)?.setColor(Color.argb(235, 76, 217, 100))
                art.setPadding(0, 0, 0, 0)
                art.background = null
            }
        }

        private fun bindClockGlyph(slot: CardSlotViews, card: IslandCard) {
            val countDown = card.clock?.countDown == true || card.title.contains("倒计时")
            slot.art.alpha = 1f
            slot.art.setImageDrawable(ClockGlyphDrawable(countDown, clockPrimaryColor()))
            slot.art.scaleType = ImageView.ScaleType.FIT_CENTER
            slot.art.visibility = View.VISIBLE
            slot.artRing.visibility = View.GONE
            capsule?.setAccentColor(Color.WHITE)
        }

        /** v1.3.63 录音卡图标：直接绑定系统录音机当前应用图标，图标随系统录音应用保持同步 */
        private fun bindRecorderGlyph(slot: CardSlotViews, card: IslandCard) {
            val paused = card.recorder?.paused == true
            val icon = RecorderSupport.loadAppIcon(ctx)
            if (icon != null) {
                slot.art.setImageDrawable(icon)
            } else {
                slot.art.setImageDrawable(RecorderGlyphDrawable(clockPrimaryColor(), paused))
            }
            slot.art.scaleType = ImageView.ScaleType.FIT_CENTER
            slot.art.setPadding(0, 0, 0, 0)
            slot.art.background = null
            slot.art.visibility = View.VISIBLE
            slot.art.alpha = if (paused) 0.82f else 1f
            slot.artRing.visibility = View.GONE
            capsule?.setAccentColor(Color.rgb(255, 86, 72))
        }

        /** v1.3.88 手电筒卡图标：白底圆形徽章 + 琥珀色手电筒矢量图标 */
        private fun bindFlashlightGlyph(slot: CardSlotViews, card: IslandCard) {
            // v1.6.15 胶囊图标改用 SystemUI 自带手电筒矢量图标，与系统锁屏/胶囊手电筒样式一致
            val sysFlash = FlashlightSupport.loadSystemFlashlightIcon(ctx, Color.WHITE)
            if (sysFlash != null) {
                slot.art.setImageDrawable(sysFlash)
                slot.art.scaleType = ImageView.ScaleType.FIT_CENTER
                slot.art.setPadding(dp(4), dp(4), dp(4), dp(4))
            } else {
                slot.art.setImageDrawable(FlashlightGlyphDrawable(Color.rgb(243, 178, 52)))
                slot.art.scaleType = ImageView.ScaleType.FIT_CENTER
                slot.art.setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            slot.art.visibility = View.VISIBLE
            slot.art.alpha = 1f
            slot.artRing.visibility = View.GONE
            capsule?.setAccentColor(Color.rgb(246, 186, 62))
        }

        /** v1.4.0 情景模式/免打扰卡图标：按当前情景（睡眠/工作/个人/自定义/阅读等）读取通知自带图标与对应配色 */
        private fun bindDndGlyph(slot: CardSlotViews, card: IslandCard) {
            val scenario = card.title.trim().ifEmpty { "免打扰" }
            val colors = DndSupport.badgeColors(scenario)
            val sysIcon = DndSupport.loadScenarioIcon(ctx, card.notif?.sbn?.notification)
            slot.art.setImageDrawable(sysIcon ?: DndMoonGlyphDrawable(Color.WHITE))
            slot.art.scaleType = ImageView.ScaleType.FIT_CENTER
            slot.art.setPadding(dp(6), dp(6), dp(6), dp(6))
            slot.art.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(colors.first, colors.second)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(8f)
                setStroke(Math.max(1, dpf(0.8f).toInt()), Color.argb(56, 255, 255, 255))
            }
            slot.art.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpf(8f))
                }
            }
            slot.art.clipToOutline = true
            slot.art.invalidateOutline()
            slot.art.visibility = View.VISIBLE
            slot.art.alpha = 1f
            slot.artRing.visibility = View.GONE
            capsule?.setAccentColor(DndSupport.accentColor(scenario))
        }

        /** 时钟胶囊贴边宽度：按当前标题/主数据实测宽度计算，左右各留 13dp 均匀边距 */
        private fun measureClockCapsuleWidth(slot: CardSlotViews): Int {
            val titleW = dp(9) + slot.title.paint.measureText(slot.title.text?.toString() ?: "")
            val subW = slot.sub.paint.measureText(slot.sub.text?.toString() ?: "")
            val textW = Math.max(titleW, subW)
            val contentW = dp(32) + dp(10) + textW
            val maxW = if (capsuleBaseWidthPx > 0) capsuleBaseWidthPx else dp(240)
            return Math.ceil((contentW + dp(26)).toDouble()).toInt().coerceIn(dp(112), maxW)
        }

        private fun baseHostWidthPx(): Int {
            val screenW = root?.width?.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
            val side = if (capsuleBaseSideMargin >= 0) capsuleBaseSideMargin else dp(84)
            return (screenW - side * 2).coerceAtLeast(dp(120))
        }

        private fun clockSlotWidth(slot: CardSlotViews?): Int {
            if (slot == null || !slot.isClockStyle) return 0
            return slot.clockCompactW.takeIf { it > 0 } ?: dp(150)
        }

        // v1.3.64 统一所有胶囊为系统标准宽度（与普通/聚合胶囊同宽），不再为时钟/录音单独收窄
        private fun frontHostWidthGoal(): Int = 0

        private fun targetHostWidthGoal(delta: Int): Int = 0

        private fun resolveHostWidthPx(goal: Int): Int {
            val base = baseHostWidthPx()
            return if (goal <= 0) base else goal.coerceIn(dp(104), base)
        }

        /** 设置底部胶囊宿主宽度：时钟卡走紧凑贴边宽度并水平居中，其余卡恢复系统原始宽度 */
        private fun applyCapsuleHostWidthPx(widthPx: Int, freezeBlur: Boolean): Boolean {
            val host = capsuleHost ?: return false
            val lp = host.layoutParams as? FrameLayout.LayoutParams ?: return false
            val base = baseHostWidthPx()
            val w = widthPx.coerceIn(dp(104), base)
            val compact = w < base - 1
            val newWidth = if (compact) w else FrameLayout.LayoutParams.MATCH_PARENT
            val margin = if (compact) 0 else capsuleBaseSideMargin.coerceAtLeast(dp(84))
            val gravity = if (compact) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.BOTTOM
            if (freezeBlur) {
                capsule?.skipBlurOnResize = true
                backCapsule?.skipBlurOnResize = true
            }
            capsuleHostWidthNow = if (compact) w else base
            if (lp.width == newWidth && lp.leftMargin == margin && lp.rightMargin == margin && lp.gravity == gravity) return false
            lp.width = newWidth
            lp.leftMargin = margin
            lp.rightMargin = margin
            lp.gravity = gravity
            host.layoutParams = lp
            return true
        }

        private fun releaseDeckBlurFreeze() {
            capsule?.skipBlurOnResize = false
            backCapsule?.skipBlurOnResize = false
            capsuleHost?.post { try { refreshDeckGlassBlur(force = true) } catch (_: Throwable) {} }
        }

        private fun animateCapsuleHostWidthToGoal(goal: Int, duration: Long = 180L, onEnd: (() -> Unit)? = null) {
            val old = capsuleHostWidthAnim
            capsuleHostWidthAnim = null
            try { old?.cancel() } catch (_: Throwable) {}
            capsuleHostWidthGoal = goal
            val to = resolveHostWidthPx(goal)
            val from = if (capsuleHostWidthNow > 0) capsuleHostWidthNow else resolveHostWidthPx(frontHostWidthGoal())
            if (Math.abs(from - to) <= 1) {
                applyCapsuleHostWidthPx(to, freezeBlur = false)
                releaseDeckBlurFreeze()
                onEnd?.invoke()
                return
            }
            val anim = ValueAnimator.ofFloat(from.toFloat(), to.toFloat())
            anim.duration = duration
            anim.interpolator = easeInOut
            anim.addUpdateListener { va ->
                val w = Math.round((va.animatedValue as Float).toDouble()).toInt()
                applyCapsuleHostWidthPx(w, freezeBlur = true)
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (capsuleHostWidthAnim !== animation) return
                    capsuleHostWidthAnim = null
                    applyCapsuleHostWidthPx(to, freezeBlur = false)
                    releaseDeckBlurFreeze()
                    onEnd?.invoke()
                }
            })
            capsuleHostWidthAnim = anim
            anim.start()
        }

        private fun syncCapsuleHostWidthToFront(animate: Boolean = true) {
            val goal = frontHostWidthGoal()
            val to = resolveHostWidthPx(goal)
            val prevGoal = capsuleHostWidthGoal
            capsuleHostWidthGoal = goal
            val currently = capsuleHostWidthNow
            if (currently > 0 && Math.abs(currently - to) <= 1) {
                applyCapsuleHostWidthPx(to, freezeBlur = false)
                return
            }
            val canAnimate = animate && currently > 0 && prevGoal != -1 && !swipingCard && !animatingDeckSwitch &&
                !animatingCapsule && !liveMorphActive
            if (canAnimate) {
                animateCapsuleHostWidthToGoal(goal, 190L)
            } else {
                val old = capsuleHostWidthAnim
                capsuleHostWidthAnim = null
                try { old?.cancel() } catch (_: Throwable) {}
                applyCapsuleHostWidthPx(to, freezeBlur = false)
                releaseDeckBlurFreeze()
            }
        }

        private fun applyArtStyle(slot: CardSlotViews, isMusic: Boolean) {
            if (slot.lastArtIsMusic == isMusic && isMusic) {
                slot.art.setPadding(0, 0, 0, 0)
                slot.art.background = null
                return
            }
            slot.lastArtIsMusic = isMusic
            val wrap = slot.artWrap
            val art = slot.art
            val ring = slot.artRing
            val lp = wrap.layoutParams as? LinearLayout.LayoutParams ?: return
            if (isMusic) {
                val sz = dp(38)
                if (lp.width != sz || lp.leftMargin != 0) {
                    lp.width = sz; lp.height = sz; lp.leftMargin = 0
                    wrap.layoutParams = lp
                }
                art.scaleType = ImageView.ScaleType.CENTER_CROP
                art.setPadding(0, 0, 0, 0)
                art.background = null
                art.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                art.clipToOutline = true
                art.invalidateOutline()
                ring.visibility = View.VISIBLE
            } else {
                val sz = dp(32)
                val ml = dp(4)
                if (lp.width != sz || lp.leftMargin != ml) {
                    lp.width = sz; lp.height = sz; lp.leftMargin = ml
                    wrap.layoutParams = lp
                }
                art.scaleType = ImageView.ScaleType.FIT_CENTER
                art.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dpf(8f))
                    }
                }
                art.clipToOutline = true
                art.invalidateOutline()
                ring.visibility = View.GONE
            }
        }

        /** 构建 1:1 像素对齐的胶囊内部排版（主胶囊可交互，底层背板纯展示预览） */
        private fun buildCardSlotViews(interactive: Boolean): CardSlotViews {
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
                if (!interactive) {
                    isClickable = false
                    isFocusable = false
                    alpha = backRestContentAlpha
                }
            }

            val wrap = FrameLayout(ctx).apply {
                isClickable = interactive
                isFocusable = false
                if (interactive) {
                    setOnClickListener {
                        LockIslandHook.diag("tap: slot.wrap open=$liveWindowOpen anim=$animatingLive age=${android.os.SystemClock.elapsedRealtime() - liveOpenedAt}ms")
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        // v1.3.13 展开态底部“其它服务”胶囊复用同一套 slot 视图：媒体卡封面的局部点击必须走
                        // “切换其它服务”入口（先收起大卡再进原生音乐锁屏），否则会误入上方胶囊的 keep-sticky 分支，
                        // 导致原生播放页只在展开卡片背后闪一下就退出。
                        if (liveWindowOpen) {
                            if (tryOpenLiveWindowFromCapsule()) return@setOnClickListener
                        }
                        if (showingMusic) {
                            LockIslandHook.diag("tap: albumCover -> opening Honor MusicKeyguard")
                            onEnteringMusicKeyguard()
                            if (!Island.enterNativeMusicKeyguard()) {
                                animateExpandToNative()
                            }
                        } else if (!tryOpenLiveWindowFromCapsule()) {
                            // v1.3.71 单应用通知胶囊：点击直接跳转到对应应用/通知页面，不再展开原生通知栈
                            if (tryLaunchSingleAppNotificationFromCapsule()) return@setOnClickListener
                            // v1.3.13 媒体页上的底部胶囊没有可展开卡时不要退出媒体页展开传统通知栈，避免通知叠片错位
                            if (!Island.isInMusicKeyguardMode()) animateExpandToNative()
                        }
                    }
                }
            }
            val art = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }
            wrap.addView(
                art,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            val ring = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(Math.max(1, (0.65f * ctx.resources.displayMetrics.density).toInt()), Color.argb(74, 255, 255, 255))
                }
            }
            wrap.addView(
                ring,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            content.addView(wrap, LinearLayout.LayoutParams(dp(38), dp(38)))

            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val lDot = View(ctx).apply {
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(235, 76, 217, 100))
                }
            }
            titleRow.addView(lDot, LinearLayout.LayoutParams(dp(5), dp(5)).apply {
                rightMargin = dp(4)
            })
            val titleTv = label("", 12.5f, medium = true)
            titleRow.addView(
                titleTv,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            texts.addView(titleRow)

            val subTv = label("", 10.5f, medium = false).apply {
                setTextColor(Color.argb(185, 255, 255, 255))
            }
            texts.addView(
                subTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            )
            content.addView(
                texts,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(9)
                    rightMargin = dp(4)
                }
            )

            val badgeTv = label("", 10f, medium = true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dpf(9f)
                    setColor(Color.argb(66, 255, 255, 255))
                }
                setPadding(dp(6), dp(3), dp(6), dp(3))
            }
            content.addView(badgeTv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) })

            // v1.3.64 录音卡片右侧迷你实时声波（11 根竖条，后 3 根红色强调）
            val miniWave = RecorderWaveView(ctx, barCount = 11, accentStart = 8).apply {
                visibility = View.GONE
                isFocusable = false
                isClickable = false
            }
            content.addView(miniWave, LinearLayout.LayoutParams(dp(32), dp(16)).apply {
                leftMargin = dp(5)
                rightMargin = dp(4)
            })

            val ppVec = PlayPauseDrawable(true)
            val pBtn = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(42, 255, 255, 255))
                }
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setImageDrawable(ppVec)
                isClickable = interactive
                isFocusable = false
                if (interactive) {
                    setOnClickListener {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        LockIslandHook.diag("tap: playBtn")
                        togglePlay()
                    }
                }
            }
            content.addView(pBtn, LinearLayout.LayoutParams(dp(38), dp(38)))

            return CardSlotViews(
                root = content,
                artWrap = wrap,
                art = art,
                artRing = ring,
                liveDot = lDot,
                title = titleTv,
                sub = subTv,
                badge = badgeTv,
                playBtn = pBtn,
                playPauseVector = ppVec,
                texts = texts,
                titleRow = titleRow,
                miniWave = miniWave,
            )
        }

        private fun makeRootLayoutParams(host: ViewGroup, heightPx: Int): ViewGroup.LayoutParams = when (host) {
            is RelativeLayout -> RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                heightPx
            ).apply {
                addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            }
            is FrameLayout -> FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                heightPx
            ).apply {
                gravity = Gravity.BOTTOM
            }
            else -> ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        private fun ensureRoot(): FrameLayout? {
            root?.let { existing ->
                val curParent = existing.parent as? ViewGroup
                if (curParent != null && existing.isAttachedToWindow) {
                    if (!mountedInBottomTools) {
                        val panel = panelRoot()
                        if (panel != null) {
                            findShortcuts(panel)
                            val toolsHost = (leftShortcut?.parent as? ViewGroup)?.takeIf { it.isAttachedToWindow }
                            if (toolsHost != null && toolsHost !== curParent) {
                                curParent.removeView(existing)
                                toolsHost.addView(existing, makeRootLayoutParams(toolsHost, dp(120)))
                                mountedInBottomTools = true
                                resetShortcutSyncState()
                            }
                        }
                    }
                    return existing
                }
                // v1.3.95 锁屏编辑开关左右快捷按钮/小组件时原生视图树可能重建，旧宿主已脱窗；重新绑定当前快捷区并挂回
                val panel = panelRoot()
                if (panel != null) {
                    findShortcuts(panel, force = true)
                    val toolsHost = (leftShortcut?.parent as? ViewGroup)?.takeIf { it.isAttachedToWindow }
                    val target: ViewGroup = toolsHost ?: panel
                    if (target.isAttachedToWindow) {
                        try { curParent?.removeView(existing) } catch (_: Throwable) {}
                        try { target.addView(existing, makeRootLayoutParams(target, dp(120))) } catch (_: Throwable) {}
                        mountedInBottomTools = toolsHost != null
                        resetShortcutSyncState()
                        LockIslandHook.diag("probe: root remounted into ${target.javaClass.simpleName} (inBottomTools=$mountedInBottomTools)")
                    }
                }
                return existing
            }
            val panel = panelRoot() ?: return null
            if (!probed) { probed = true; probe(panel) }
            findShortcuts(panel, force = true)
            val mountHost: ViewGroup = (leftShortcut?.parent as? ViewGroup)?.also {
                mountedInBottomTools = true
            } ?: panel

            val r = FrameLayout(ctx).apply {
                isClickable = false
                isFocusable = false
                clipChildren = false
                clipToPadding = false
            }

            val initH = dp(50)
            val cHost = FrameLayout(ctx).apply {
                clipChildren = false
                clipToPadding = false
            }
            capsuleHost = cHost

            // v1.3.24 横向滑动时把胶囊卡片裁切在左右括号范围内，避免滑出括号外
            val clipDeck = DropletClipLayout(ctx).apply {
                clipChildren = true
                clipToPadding = false
                isClickable = false
                isFocusable = false
            }
            deckClip = clipDeck
            cHost.addView(
                clipDeck,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    initH + dp(56)
                ).apply {
                    gravity = Gravity.TOP
                    topMargin = -dp(30)
                }
            )

            // 双真玻璃对等胶囊（均可互换为主卡/背板，支持原地无瞬移角色互换）
            fun createGlassDeck(isFront: Boolean): Pair<LiquidGlassCapsuleView, CardSlotViews> {
                val deck = LiquidGlassCapsuleView(ctx, isFrontRole = isFront).apply {
                    elevation = 0f
                    outlineAmbientShadowColor = Color.TRANSPARENT
                    outlineSpotShadowColor = Color.TRANSPARENT
                    setOnClickListener {
                        LockIslandHook.diag("tap: deck front=$isFrontRole open=$liveWindowOpen anim=$animatingLive age=${android.os.SystemClock.elapsedRealtime() - liveOpenedAt}ms")
                        if (!isFrontRole) return@setOnClickListener
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                        if (tryOpenLiveWindowFromCapsule()) return@setOnClickListener
                        if (tryLaunchSingleAppNotificationFromCapsule()) return@setOnClickListener
                        if (Island.isInMusicKeyguardMode()) {
                            LockIslandHook.diag("tap: capsule on music keyguard without expandable card -> ignore")
                            return@setOnClickListener
                        }
                        LockIslandHook.diag("tap: capsule -> expand native notifications")
                        animateExpandToNative()
                    }
                }
                val slot = buildCardSlotViews(interactive = true)
                slot.root.alpha = if (isFront) 1f else currentBackRestContentAlpha()
                applyRoleInteractivity(deck, slot, isFront)
                deck.addView(
                    slot.root,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                return deck to slot
            }

            val (back, bSlot) = createGlassDeck(isFront = false)
            back.apply {
                visibility = View.GONE
                scaleX = backRestScale
                scaleY = backRestScale
                translationY = backRestTy()
                alpha = backRestAlpha
            }
            backCapsule = back
            backSlot = bSlot
            clipDeck.addView(
                back,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                    topMargin = dp(30)
                }
            )

            val (cap, fSlot) = createGlassDeck(isFront = true)
            capsule = cap
            frontSlot = fSlot
            capsuleContent = fSlot.root
            artWrap = fSlot.artWrap

            clipDeck.addView(
                cap,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, initH).apply {
                    gravity = Gravity.TOP
                    topMargin = dp(30)
                }
            )

            // v1.3.24 取消页码指示点（总数量/当前序号），多胶囊改用左右小括号提示可横滑切换
            pageDots = null
            val brW = dp(4)
            val brH = dp(16)
            val brTopInit = ((initH - brH) / 2).coerceAtLeast(0)
            bracketLeft = CapsuleBracketView(ctx, isLeft = true).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            cHost.addView(
                bracketLeft,
                FrameLayout.LayoutParams(brW, brH).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = -dp(7)
                    topMargin = brTopInit
                }
            )
            bracketRight = CapsuleBracketView(ctx, isLeft = false).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            cHost.addView(
                bracketRight,
                FrameLayout.LayoutParams(brW, brH).apply {
                    gravity = Gravity.TOP or Gravity.END
                    rightMargin = -dp(7)
                    topMargin = brTopInit
                }
            )
            // v1.3.24 可选样式：贴合胶囊左下/右下圆弧的小括号
            val cornerW = dp(30)
            val cornerH = initH + dp(8)
            bracketCornerLeft = CapsuleCornerBracketView(ctx, isLeft = true).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
                setCapsuleHeight(initH)
            }
            cHost.addView(
                bracketCornerLeft,
                FrameLayout.LayoutParams(cornerW, cornerH).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = -dp(3)
                    topMargin = 0
                }
            )
            bracketCornerRight = CapsuleCornerBracketView(ctx, isLeft = false).apply {
                visibility = View.GONE
                isClickable = false
                isFocusable = false
                setCapsuleHeight(initH)
            }
            cHost.addView(
                bracketCornerRight,
                FrameLayout.LayoutParams(cornerW, cornerH).apply {
                    gravity = Gravity.TOP or Gravity.END
                    rightMargin = -dp(3)
                    topMargin = 0
                }
            )

            r.addView(cHost, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, initH + dp(6)
            ).apply {
                gravity = Gravity.BOTTOM; leftMargin = dp(84); rightMargin = dp(84); bottomMargin = dp(26)
            })
            mountHost.addView(r, makeRootLayoutParams(mountHost, initH + dp(60)))
            LockIslandHook.diag("probe: root mounted into ${mountHost.javaClass.simpleName} (inBottomTools=$mountedInBottomTools)")
            root = r
            Island.seedColorsFromShortcut(rightShortcut)
            applyAdaptiveAppearance()
            return r
        }

        private fun probe(panel: ViewGroup) {
            try {
                getOverlaySiblings()
                findShortcuts(panel)
            } catch (t: Throwable) { LockIslandHook.diag("probe failed: ${t.message}") }
        }

        private fun isKeyguardBaseLocked(): Boolean {
            if (isShadeOverlayOpen()) return false
            val s = LockIslandHook.statusBarState
            if (s != -1) return s == 1
            return try {
                (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
            } catch (_: Throwable) { false }
        }

        private fun isNormalKeyguardLocked(): Boolean =
            isKeyguardBaseLocked() && !Island.isInMusicKeyguardMode()

        /** v1.6.12 判断系统密码/指纹页是否正在显示（荣耀 StatusBarKeyguardViewManager / KeyguardBouncer 多级兜底） */
        private fun isKeyguardBouncerShowing(): Boolean {
            try {
                val kv = LockIslandHook.keyguardViewManagerRef?.get() ?: return false
                try {
                    val r = XposedHelpers.callMethod(kv, "isBouncerShowing")
                    if (r is Boolean) return r
                } catch (_: Throwable) {}
                try {
                    val b = XposedHelpers.callMethod(kv, "getBouncer") ?: return false
                    try {
                        val r = XposedHelpers.callMethod(b, "isShowing")
                        if (r is Boolean) return r
                    } catch (_: Throwable) {}
                    try {
                        val f = XposedHelpers.findField(b.javaClass, "mShowing")
                        f.isAccessible = true
                        return f.getBoolean(b)
                    } catch (_: Throwable) {}
                } catch (_: Throwable) {}
                try {
                    val f = XposedHelpers.findField(kv.javaClass, "mBouncer")
                    f.isAccessible = true
                    val b = f.get(kv) ?: return false
                    try {
                        val r = XposedHelpers.callMethod(b, "isShowing")
                        if (r is Boolean) return r
                    } catch (_: Throwable) {}
                    try {
                        val f2 = XposedHelpers.findField(b.javaClass, "mShowing")
                        f2.isAccessible = true
                        return f2.getBoolean(b)
                    } catch (_: Throwable) {}
                } catch (_: Throwable) {}
            } catch (_: Throwable) {}
            return false
        }

        /** v1.3.89 手电筒模块胶囊接管展示时，隐藏系统原生「手电筒已开启」胶囊（折叠/展开态均隐藏） */
        private fun shouldSuppressNativeFlashlight(): Boolean {
            val cfg = cachedCfg
            if (!cfg.enabled || !cfg.liveWindowEnabled) return false
            if (!screenInteractive) return false
            if (liveCapsuleHidden) return false
            if (!isKeyguardBaseLocked()) return false
            return FlashlightSupport.state.on
        }

        private fun nativeFlashlightCapsuleContainer(tv: TextView, panel: ViewGroup): View? {
            val panelW = panel.width.takeIf { it > 0 } ?: (stack.width.takeIf { it > 0 } ?: dp(412))
            val maxW = Math.min(panelW.toFloat(), dpf(310f)).toInt()
            val minW = dp(76)
            val minH = dp(36)
            val maxH = dp(96)
            var best: View? = null
            var x: View? = tv
            while (x != null && x !== panel) {
                val w = x.width
                val h = x.height
                if (w >= minW && w <= maxW && h in minH..maxH) best = x
                x = x.parent as? View
            }
            return best
        }

        private fun syncNativeFlashlightHidden() {
            val want = shouldSuppressNativeFlashlight()
            if (!want) {
                restoreNativeFlashlightHidden()
                return
            }
            // 已隐藏的容器持续压回 INVISIBLE（防止系统刷新/动画重新显示）
            val it = nativeFlashlightHidden.iterator()
            while (it.hasNext()) {
                val v = it.next().first
                if (v.parent == null) {
                    it.remove()
                    continue
                }
                if (v.visibility != View.INVISIBLE) {
                    try { v.animate().cancel() } catch (_: Throwable) {}
                    v.visibility = View.INVISIBLE
                }
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (nativeFlashlightHidden.isEmpty() || now - lastNativeFlashlightScanAt > 250L) {
                lastNativeFlashlightScanAt = now
                val panel = panelRoot() ?: return
                val targets = ArrayList<Pair<View, String>>()
                fun isOwnLineage(v: View): Boolean {
                    var x: View? = v
                    while (x != null) {
                        if (x === root || x === liveRoot || x === capsuleHost) return true
                        if (x === panel) break
                        x = x.parent as? View
                    }
                    return false
                }
                fun walk(v: View) {
                    if (isOwnLineage(v)) return
                    if (v is TextView && v.visibility == View.VISIBLE) {
                        val txt = v.text?.toString()?.trim().orEmpty()
                        if (txt == "手电筒已开启" || (txt.length <= 16 && txt.contains("手电筒") && txt.contains("已开启"))) {
                            val c = nativeFlashlightCapsuleContainer(v, panel)
                            if (c != null) targets.add(c to txt)
                        }
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            try { walk(v.getChildAt(i)) } catch (_: Throwable) {}
                        }
                    }
                }
                try { walk(panel) } catch (_: Throwable) {}
                for ((c, txt) in targets) {
                    if (nativeFlashlightHidden.any { it.first === c }) continue
                    val orig = if (c.visibility == View.INVISIBLE) View.VISIBLE else c.visibility
                    try { c.animate().cancel() } catch (_: Throwable) {}
                    c.visibility = View.INVISIBLE
                    nativeFlashlightHidden.add(c to orig)
                    val key = System.identityHashCode(c)
                    if (nativeFlashlightLogged.add(key)) {
                        val idName = try {
                            if (c.id != View.NO_ID) ctx.resources.getResourceEntryName(c.id) else "none"
                        } catch (_: Throwable) { "0x" + Integer.toHexString(c.id) }
                        LockIslandHook.diag(
                            "flashlight: hide native capsule cls=${c.javaClass.name} id=$idName " +
                                "size=${c.width}x${c.height} text='$txt' parent=${c.parent?.javaClass?.simpleName}"
                        )
                    }
                }
            }
        }

        private fun restoreNativeFlashlightHidden() {
            if (nativeFlashlightHidden.isEmpty()) return
            val total = nativeFlashlightHidden.size
            var restored = 0
            for ((v, orig) in nativeFlashlightHidden) {
                try {
                    if (v.parent != null && v.visibility == View.INVISIBLE) {
                        v.visibility = orig
                        restored++
                    }
                } catch (_: Throwable) {}
            }
            nativeFlashlightHidden.clear()
            nativeFlashlightLogged.clear()
            lastNativeFlashlightScanAt = 0L
            if (restored > 0) LockIslandHook.diag("flashlight: restore native capsule restored=$restored/$total")
        }

        /** v1.3.24 保活隐藏：不把原生通知栈设为 INVISIBLE（荣耀会因此塌缩成单条聚焦通知，导致多通知聚合丢失）；改为透明并移出屏幕，保持栈内所有通知行持续绑定 */
        private fun hideStackKeepRows() {
            cancelStackAnimator()
            animatingCollapse = false
            if (!weHidStack) weHidStack = true
            if (stack.visibility != View.VISIBLE) stack.visibility = View.VISIBLE
            if (Math.abs(stack.alpha) > 0.001f || Math.abs(stack.translationY - dpf(1400f)) > 1f ||
                Math.abs(stack.scaleX - 1f) > 0.001f || Math.abs(stack.scaleY - 1f) > 0.001f
            ) {
                stack.animate().cancel()
                stack.alpha = 0f
                stack.translationY = dpf(1400f)
                stack.scaleX = 1f
                stack.scaleY = 1f
            }
        }

        private fun restoreStackIfWeHid() {
            if (weHidStack) {
                weHidStack = false
                if (stack.visibility != View.VISIBLE) stack.visibility = View.VISIBLE
                resetStackAnimProps()
            }
        }

        fun applyGate() {
            runOnMainSyncOrPost {
                try {
                    if (!isKeyguardBaseLocked()) {
                        // v1.2.7 熄屏/进入 AOD/解锁过渡时 statusBarState 会短暂变为未锁屏，都不退出全屏页
                        if (liveWindowOpen && liveStickyOpen) {
                            if (!screenInteractive) {
                                LockIslandHook.diag("live: keep sticky page in applyGate while screen off")
                                tickSafe()
                            } else {
                                hideLiveStickyForUnlock("applyGate state=${LockIslandHook.statusBarState}")
                            }
                        } else {
                            exitIslandImmediate()
                        }
                    } else {
                        tick()
                    }
                } catch (_: Throwable) {}
            }
        }

        private fun fieldsForSbn(cls: Class<*>): List<Field> = sbnFieldCache.computeIfAbsent(cls) {
            val priority = mutableListOf<Field>()
            val others = mutableListOf<Field>()
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java && c != View::class.java && c != ViewGroup::class.java) {
                for (f in c.declaredFields) {
                    val t = f.type
                    if (t.isPrimitive || t == String::class.java || t.isArray) continue
                    try {
                        f.isAccessible = true
                        if (StatusBarNotification::class.java.isAssignableFrom(t) ||
                            t.name.contains("NotificationEntry")
                        ) priority.add(f) else others.add(f)
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            priority + others
        }

        private fun fieldsForEntry(cls: Class<*>): List<Field> = entryFieldCache.computeIfAbsent(cls) {
            val priority = mutableListOf<Field>()
            val others = mutableListOf<Field>()
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    val t = f.type
                    if (t.isPrimitive || t == String::class.java || t.isArray) continue
                    try {
                        f.isAccessible = true
                        if (StatusBarNotification::class.java.isAssignableFrom(t)) priority.add(f)
                        else others.add(f)
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            priority + others
        }

        private fun readRowRedacted(row: View): Boolean? {
            try {
                val hwPublic = XposedHelpers.callMethod(row, "isHwShowingPublic") as? Boolean
                if (hwPublic != null) return hwPublic
            } catch (_: Throwable) {}
            try {
                return XposedHelpers.getBooleanField(row, "mShowingPublic")
            } catch (_: Throwable) {}
            return null
        }

        private fun collectRowTexts(row: View): List<String> {
            val list = ArrayList<String>()
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE) return
                if (v is TextView) {
                    val t = try { v.text?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
                    if (t.isNotEmpty() && t.length <= 48 && !list.contains(t)) list.add(t)
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            try { walk(row) } catch (_: Throwable) {}
            return list.take(12)
        }

        /** v1.3.25 从荣耀时钟自定义通知行中读取 Chronometer 原始状态（即使暂停时 Chronometer 被隐藏也保留实例） */
        private fun readDeskClockInfo(row: View): DeskClockInfo? {
            var chronometer: Chronometer? = null
            fun find(v: View) {
                if (chronometer != null) return
                if (v is Chronometer) {
                    chronometer = v
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) {
                        find(v.getChildAt(i))
                        if (chronometer != null) return
                    }
                }
            }
            try { find(row) } catch (_: Throwable) {}
            val ch = chronometer ?: return null
            val base = try { ch.base } catch (_: Throwable) { -1L }
            val countDown = try {
                ch.isCountDown
            } catch (_: Throwable) {
                try { XposedHelpers.getBooleanField(ch, "mCountDown") } catch (_: Throwable) { false }
            }
            val visible = ch.visibility == View.VISIBLE
            return DeskClockInfo(base, countDown, visible)
        }

        /** v1.3.90 系统手电筒常驻通知（com.android.systemui / flashlight_notification_tag）不进入普通通知池，
         *  否则开灯时会先被当成一条新通知触发 3 秒单胶囊到达动画并混入聚合通知。 */
        private fun isSystemFlashlightNotification(sbn: StatusBarNotification): Boolean {
            if (sbn.packageName != "com.android.systemui") return false
            val tag = sbn.tag ?: ""
            val key = sbn.key ?: ""
            if (tag.equals("flashlight_notification_tag", true) || tag.contains("flashlight", true) ||
                key.contains("flashlight", true)
            ) return true
            val n = sbn.notification
            if ((n.channelId ?: "") == "FLA") return true
            val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            return title == "手电筒已开启" || (title.length <= 16 && title.contains("手电筒") && title.contains("已开启"))
        }

        private fun collectNotifs(): List<NotifItem> {
            val out = LinkedHashMap<String, NotifItem>()
            fun sbnOf(v: View): StatusBarNotification? {
                for (f in fieldsForSbn(v.javaClass)) {
                    try {
                        val value = f.get(v) ?: continue
                        if (value is StatusBarNotification) return value
                        if (value.javaClass.name.contains("NotificationEntry")) {
                            for (ef in fieldsForEntry(value.javaClass)) {
                                try {
                                    val ev = ef.get(value)
                                    if (ev is StatusBarNotification) return ev
                                } catch (_: Throwable) {}
                            }
                        }
                    } catch (_: Throwable) {}
                }
                return null
            }
            fun walk(v: View) {
                val n = v.javaClass.name
                if (n.contains("NotificationRow") || n.contains("ExpandableNotification")) {
                    sbnOf(v)?.let { sbn ->
                        if (isSystemFlashlightNotification(sbn)) return@let
                        val texts = collectRowTexts(v)
                        val clockInfo = if (sbn.packageName == "com.hihonor.deskclock") readDeskClockInfo(v) else null
                        val recorderInfo = if (sbn.packageName == RecorderSupport.PKG) RecorderSupport.read(v) else null
                        out[sbn.key] = NotifItem(sbn, v, readRowRedacted(v), texts, clockInfo, recorderInfo)
                    }
                    return
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(stack)
            return out.values.sortedByDescending { it.sbn.postTime }
        }

        private fun normalNotifSignature(item: NotifItem): String {
            val n = item.sbn.notification
            val extras = n.extras
            val titleCs = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
            val summaryText = extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString() ?: ""
            val hasStandardText = titleCs.isNotEmpty() || item.text.isNotEmpty() ||
                bigText.isNotEmpty() || subText.isNotEmpty() || summaryText.isNotEmpty()
            return buildString {
                append(item.sbn.packageName).append('|')
                append(titleCs).append('|')
                append(item.text).append('|')
                append(bigText).append('|')
                append(subText).append('|')
                append(summaryText).append('|')
                // v1.3.37 锁屏行内 TextViews 会随亮屏/系统刷新波动，仅自定义无标准文案通知才作为更新依据
                if (!hasStandardText) append(item.customTexts.joinToString("\u001f"))
                append('|')
                append(item.sbn.postTime).append('|')
                append(n.`when`).append('|')
                append(extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1).append('|')
                append(extras?.getInt(Notification.EXTRA_PROGRESS_MAX, -1) ?: -1)
            }
        }

        private fun activeMedia(): MediaController? {
            return try {
                val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val sessions = msm.getActiveSessions(null)
                sessions.firstOrNull {
                    it.playbackState?.state == PlaybackState.STATE_PLAYING
                } ?: sessions.firstOrNull()
            } catch (_: Throwable) { null }
        }

        private fun hideContent(): Boolean {
            return try {
                Settings.Secure.getInt(
                    ctx.contentResolver,
                    "lock_screen_allow_private_notifications", 1
                ) == 0
            } catch (_: Throwable) { false }
        }

        private fun extractAlbumBitmap(meta: MediaMetadata?): Bitmap? {
            if (meta == null) return null
            meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)?.let { return it }
            meta.getBitmap(MediaMetadata.METADATA_KEY_ART)?.let { return it }
            meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)?.let { return it }
            for (key in listOf(
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
            )) {
                val uriStr = meta.getString(key) ?: continue
                try {
                    ctx.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.let { return it }
                    }
                } catch (_: Throwable) {}
            }
            return null
        }

        private fun bindMusicArtwork(iv: ImageView?, m: MediaController, updateAccent: Boolean = true) {
            if (iv == null) return
            Island.getNativeAlbumDrawable()?.let { drw ->
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
                return
            }
            extractAlbumBitmap(m.metadata)?.let { bmp ->
                iv.setImageBitmap(bmp)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(null, bmp))
                return
            }
            setAppIcon(iv, m.packageName, updateAccent)
        }

        private fun isBitmapMonochromeWhite(bmp: Bitmap): Boolean {
            return try {
                var visiblePx = 0
                var colorfulPx = 0
                var brightPx = 0
                val hsv = FloatArray(3)
                val stepX = Math.max(1, bmp.width / 16)
                val stepY = Math.max(1, bmp.height / 16)
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        val px = bmp.getPixel(x, y)
                        if (Color.alpha(px) >= 100) {
                            visiblePx++
                            Color.colorToHSV(px, hsv)
                            if (hsv[1] >= 0.20f) colorfulPx++
                            if (hsv[2] >= 0.72f) brightPx++
                        }
                        x += stepX
                    }
                    y += stepY
                }
                visiblePx > 0 && colorfulPx == 0 && brightPx >= visiblePx * 0.7f
            } catch (_: Throwable) { false }
        }

        private fun isDrawableMonochromeWhite(drawable: Drawable): Boolean {
            val bmp = try {
                val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                val c = Canvas(b)
                val old = drawable.copyBounds()
                drawable.setBounds(0, 0, 16, 16)
                drawable.draw(c)
                drawable.bounds = old
                b
            } catch (_: Throwable) { return false }
            return try {
                isBitmapMonochromeWhite(bmp)
            } finally {
                try { bmp.recycle() } catch (_: Throwable) {}
            }
        }

        private fun bitmapHasVisibleContent(bmp: Bitmap): Boolean {
            return try {
                val stepX = Math.max(1, bmp.width / 12)
                val stepY = Math.max(1, bmp.height / 12)
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        if (Color.alpha(bmp.getPixel(x, y)) >= 40) return true
                        x += stepX
                    }
                    y += stepY
                }
                false
            } catch (_: Throwable) { false }
        }

        private fun readOriginalIconColor(v: ImageView): Int {
            return try {
                val c = XposedHelpers.callMethod(v, "getOriginalIconColor") as? Int ?: 0
                // CachingIconView.COLOR_DEFAULT == 1
                if (c == 0 || c == 1 || c == Color.WHITE || Color.alpha(c) < 60) 0 else c
            } catch (_: Throwable) { 0 }
        }

        private fun findRowIconView(row: View?): ImageView? {
            if (row == null) return null
            var visibleMatch: ImageView? = null
            var anyMatch: ImageView? = null
            fun walk(v: View, branchVisible: Boolean) {
                if (visibleMatch != null) return
                val curVis = branchVisible && v.visibility == View.VISIBLE
                if (v is ImageView && v.id == android.R.id.icon && v.drawable != null) {
                    if (curVis) {
                        visibleMatch = v
                        return
                    } else if (anyMatch == null) {
                        anyMatch = v
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i), curVis)
                }
            }
            try {
                if (row is ViewGroup) {
                    for (i in 0 until row.childCount) walk(row.getChildAt(i), true)
                }
            } catch (_: Throwable) {}
            return visibleMatch ?: anyMatch
        }

        /** 像素级直采原厂通知图标 View（原样保留 backgroundTintList / ColorFilter / padding / imageTintList，零失真） */
        private fun captureIconViewBitmap(iconView: ImageView): Bitmap? {
            var target: View = iconView
            if (iconView.background == null && iconView.alpha > 0.9f) {
                val p = iconView.parent as? ViewGroup
                if (p != null && p.background != null &&
                    p.width in dp(20)..dp(52) && p.height in dp(20)..dp(52) &&
                    Math.abs(p.width - p.height) <= dp(4)
                ) {
                    var visChildren = 0
                    for (i in 0 until p.childCount) {
                        if (p.getChildAt(i).visibility == View.VISIBLE) visChildren++
                    }
                    if (visChildren <= 1) target = p
                }
            }
            val tw = target.width
            val th = target.height
            if (tw <= 0 || th <= 0) return null
            val outSz = dp(36).coerceAtLeast(36)
            return try {
                val bmp = Bitmap.createBitmap(outSz, outSz, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.scale(outSz.toFloat() / tw.toFloat(), outSz.toFloat() / th.toFloat())
                target.draw(canvas)
                if (bitmapHasVisibleContent(bmp)) bmp else {
                    bmp.recycle()
                    null
                }
            } catch (_: Throwable) { null }
        }

        private fun cloneIconDrawableWithTint(v: ImageView): Drawable? {
            val src = v.drawable ?: return null
            val d = src.constantState?.newDrawable()?.mutate() ?: src
            try {
                v.colorFilter?.let { d.colorFilter = it }
                v.imageTintList?.let { d.setTintList(it) }
                v.imageTintMode?.let { d.setTintMode(it) }
            } catch (_: Throwable) {}
            return d
        }

        private fun bindNotificationIcon(iv: ImageView?, item: NotifItem, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null

            val iconView = findRowIconView(item.rowView)
            if (iconView != null) {
                val resolvedAccent = readOriginalIconColor(iconView).takeIf { it != 0 }
                    ?: item.sbn.notification.color.takeIf { it != 0 && it != Color.WHITE } ?: 0

                // 1. 优先像素级直采已布局的原厂图标（含青色底睡眠图标与全部第三方应用图标，零 tint 丢失/零误加 padding）
                captureIconViewBitmap(iconView)?.let { bmp ->
                    if (resolvedAccent != 0 && isBitmapMonochromeWhite(bmp)) {
                        iv.background = GradientDrawable().apply {
                            cornerRadius = dpf(8f)
                            setColor(resolvedAccent)
                        }
                        iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                        iv.setImageBitmap(bmp)
                        iv.visibility = View.VISIBLE
                        if (updateAccent) capsule?.setAccentColor(resolvedAccent)
                        return
                    }
                    iv.setImageBitmap(bmp)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(null, bmp))
                    return
                }

                // 2. 尚未完成布局时的安全 Drawable 回退（同步保留原厂 ColorFilter/TintList，不扒丢 tint 的 background）
                cloneIconDrawableWithTint(iconView)?.let { drw ->
                    if (resolvedAccent != 0 && isDrawableMonochromeWhite(drw)) {
                        iv.background = GradientDrawable().apply {
                            cornerRadius = dpf(8f)
                            setColor(resolvedAccent)
                        }
                        iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                        iv.setImageDrawable(drw)
                        iv.visibility = View.VISIBLE
                        if (updateAccent) capsule?.setAccentColor(resolvedAccent)
                        return
                    }
                    iv.setImageDrawable(drw)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
                    return
                }
            }
            try {
                val large = item.sbn.notification.getLargeIcon()?.loadDrawable(ctx)
                if (large != null) {
                    iv.setImageDrawable(large)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(large))
                    return
                }
            } catch (_: Throwable) {}
            try {
                val small = item.sbn.notification.smallIcon?.loadDrawable(ctx)?.mutate()
                if (small != null) {
                    val accent = item.sbn.notification.color.takeIf { it != 0 }
                        ?: Color.argb(64, 255, 255, 255)
                    iv.background = GradientDrawable().apply {
                        cornerRadius = dpf(8f)
                        setColor(accent)
                    }
                    iv.setPadding(dp(6), dp(6), dp(6), dp(6))
                    small.setTint(Color.WHITE)
                    iv.setImageDrawable(small)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) {
                        capsule?.setAccentColor(
                            if (item.sbn.notification.color != 0) item.sbn.notification.color
                            else Color.WHITE
                        )
                    }
                    return
                }
            } catch (_: Throwable) {}
            setAppIcon(iv, item.sbn.packageName, updateAccent)
        }

        private fun bindPlayPauseIcon(iv: ImageView?, vector: PlayPauseDrawable, playing: Boolean) {
            if (iv == null) return
            val fg = if (Island.isDarkForeground) Color.argb(235, 24, 24, 28) else Color.argb(245, 255, 255, 255)
            val nativeDrw = Island.getNativePlayPauseDrawable()
            if (nativeDrw != null) {
                nativeDrw.setTint(fg)
                iv.setImageDrawable(nativeDrw)
            } else {
                vector.setTintColor(fg)
                vector.setPlaying(playing)
                iv.setImageDrawable(vector)
            }
        }

        private fun collectVisibleTexts(v: View?, out: MutableList<String>, limit: Int = 6) {
            if (v == null || out.size >= limit) return
            if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim()?.replace("\n", " ") ?: ""
                if (t.length >= 2 && !out.contains(t)) {
                    out.add(t)
                }
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    collectVisibleTexts(v.getChildAt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }

        /** v1.3.86 导航卡片解析兜底：收集卡片内所有 TextView 文本（含隐藏态数据），供剩余时间/距离/ETA 提取 */
        private fun collectAllTexts(v: View?, out: MutableList<String>, limit: Int = 24) {
            if (v == null || out.size >= limit) return
            if (v is TextView) {
                val t = try { v.text?.toString()?.trim()?.replace("\n", " ") ?: "" } catch (_: Throwable) { "" }
                if (t.length >= 2 && !out.contains(t)) out.add(t)
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    collectAllTexts(v.getChildAt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }

        private fun extractCardViewIconDrawable(cardView: View?): Drawable? {
            if (cardView == null) return null
            val contentRoot = try {
                XposedHelpers.callMethod(cardView, "getCardContentView") as? View
            } catch (_: Throwable) { null } ?: cardView
            var best: Drawable? = null
            var bestScore = Int.MIN_VALUE
            fun walk(v: View) {
                if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
                if (v is ImageView && v.drawable != null) {
                    val w = v.width
                    val h = v.height
                    // 优先选择正方形中等尺寸的应用/服务图标，避开背景大图或极小装饰点
                    val minSide = dp(16)
                    val maxSide = dp(64)
                    val score = if (w in minSide..maxSide && h in minSide..maxSide) {
                        val sqPenalty = Math.abs(w - h)
                        1000 - sqPenalty
                    } else if (w == 0 || h == 0) {
                        val dw = v.drawable.intrinsicWidth
                        val dh = v.drawable.intrinsicHeight
                        if (dw in 24..256 && dh in 24..256 && Math.abs(dw - dh) <= 32) 500 else -100
                    } else -200
                    if (score > bestScore) {
                        bestScore = score
                        best = v.drawable.constantState?.newDrawable()?.mutate() ?: v.drawable
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            try { walk(contentRoot) } catch (_: Throwable) {}
            return if (bestScore > 0) best else null
        }

        private fun parseDynamicCardRecord(record: Any?, view: View?): DynamicLiveItem? {
            if (record == null && view == null) return null
            try {
                val cardView = view ?: try {
                    XposedHelpers.getObjectField(record, "dynamicCardView") as? View
                } catch (_: Throwable) { null }
                if (cardView != null && cardView.visibility == View.GONE) return null
                // 过滤悬浮横幅态，避免锁屏重复
                val isHeadsUp = try {
                    cardView != null && XposedHelpers.getBooleanField(cardView, "mIsHeadsUp")
                } catch (_: Throwable) { false }
                if (isHeadsUp && cardView?.parent !== stack) return null

                val rec = record ?: try {
                    if (cardView != null) XposedHelpers.getObjectField(cardView, "mDynamicCardRecord") else null
                } catch (_: Throwable) { null } ?: return null

                val recClassName = rec.javaClass.name
                val rawKey = try { XposedHelpers.getObjectField(rec, "key") as? String } catch (_: Throwable) { null }
                    ?: try { if (cardView != null) XposedHelpers.callMethod(cardView, "getRecordKey") as? String else null } catch (_: Throwable) { null }
                    ?: "dyn:${System.identityHashCode(rec)}"
                val recPkg = try { XposedHelpers.getObjectField(rec, "packageName") as? String } catch (_: Throwable) { null } ?: ""
                val recService = try { XposedHelpers.getObjectField(rec, "serviceName") as? String } catch (_: Throwable) { null } ?: ""
                val recSmallIcon = try { XposedHelpers.getObjectField(rec, "smallIcon") as? android.graphics.drawable.Icon } catch (_: Throwable) { null }
                val recTs = try { XposedHelpers.getLongField(rec, "cardStartShowTimeStamp") } catch (_: Throwable) { 0L }
                val recBrand = try {
                    val custom = XposedHelpers.getIntField(rec, "customBrandColor")
                    if (custom != 0) custom else XposedHelpers.getIntField(rec, "brandColor")
                } catch (_: Throwable) { 0 }

                // 子类 1：通知型实况卡（NotificationDynamicCardRecord，自带 StatusBarNotification）
                if (recClassName == LockIslandHook.NOTIF_CARD_RECORD_CLASS) {
                    val sbn = try {
                        XposedHelpers.getObjectField(rec, "sbn") as? StatusBarNotification
                    } catch (_: Throwable) { null }
                    if (sbn != null) {
                        val pkg = sbn.packageName.ifEmpty { recPkg }
                        val appName = appLabel(pkg).ifEmpty { recService }
                        val extras = sbn.notification.extras
                        val nTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
                        val nText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
                        val viewTexts = mutableListOf<String>()
                        val contentV = try {
                            if (cardView != null) XposedHelpers.callMethod(cardView, "getCardContentView") as? View else null
                        } catch (_: Throwable) { null } ?: cardView
                        collectVisibleTexts(contentV, viewTexts, 12)
                        val allCardTexts = mutableListOf<String>()
                        collectAllTexts(cardView, allCardTexts)
                        val title = nTitle.ifEmpty { viewTexts.firstOrNull() ?: appName }
                        val sub = when {
                            nText.isNotEmpty() && nText != title -> nText
                            viewTexts.size >= 2 && viewTexts[1] != title -> viewTexts[1]
                            appName.isNotEmpty() && appName != title -> appName
                            else -> "实况通知"
                        }
                        val icon = sbn.notification.getLargeIcon() ?: recSmallIcon ?: sbn.notification.smallIcon
                        val color = sbn.notification.color.takeIf { it != 0 } ?: recBrand
                        val rawTexts = (viewTexts + allCardTexts + listOf(nTitle, nText))
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                        val isNav = looksLikeNavigationService(pkg, appName, recService, sbn.notification.category) ||
                            looksLikeNavigationTexts(rawTexts)
                        return DynamicLiveItem(
                            key = rawKey,
                            pkg = pkg,
                            title = title,
                            subtitle = sub,
                            postTime = if (sbn.postTime > 0L) sbn.postTime else if (recTs > 0L) recTs else System.currentTimeMillis(),
                            cardView = cardView,
                            icon = icon,
                            brandColor = color,
                            backingSbnKey = sbn.key,
                            serviceName = recService,
                            isNav = isNav,
                            rawTexts = rawTexts,
                            contentIntent = try { sbn.notification.contentIntent } catch (_: Throwable) { null },
                        )
                    }
                }

                // 子类 2：交互型实况卡（InteractionDynamicCardRecord：外卖/打车/航班等灵动胶囊卡）
                var pkg = recPkg
                var serviceName = recService
                var capsuleIcon: android.graphics.drawable.Icon? = null
                var brandColor = recBrand
                val capsuleParts = mutableListOf<String>()

                if (recClassName == LockIslandHook.INTERACTION_CARD_RECORD_CLASS) {
                    val displayInfo = try {
                        XposedHelpers.getObjectField(rec, "displayInfo")
                    } catch (_: Throwable) { null }
                    if (displayInfo != null) {
                        try {
                            val hp = XposedHelpers.callMethod(displayInfo, "getHostPackageName") as? String
                            if (!hp.isNullOrBlank()) pkg = hp
                        } catch (_: Throwable) {}
                        try {
                            val sn = XposedHelpers.callMethod(displayInfo, "getServiceName") as? String
                            if (!sn.isNullOrBlank()) serviceName = sn
                        } catch (_: Throwable) {}
                        try {
                            val capInfo = XposedHelpers.callMethod(displayInfo, "getCapsuleInfo")
                            val capData = if (capInfo != null) XposedHelpers.callMethod(capInfo, "getCapsuleData") else null
                            if (capData != null) {
                                try {
                                    val mt = XposedHelpers.callMethod(capData, "getMainText")?.toString()?.trim()
                                    if (!mt.isNullOrBlank() && !capsuleParts.contains(mt)) capsuleParts.add(mt)
                                } catch (_: Throwable) {}
                                try {
                                    @Suppress("UNCHECKED_CAST")
                                    val mc = XposedHelpers.callMethod(capData, "getMainContent") as? Array<String>
                                    mc?.forEach { s ->
                                        val t = s.trim()
                                        if (t.isNotEmpty() && !capsuleParts.contains(t)) capsuleParts.add(t)
                                    }
                                } catch (_: Throwable) {}
                                try {
                                    @Suppress("UNCHECKED_CAST")
                                    val sc = XposedHelpers.callMethod(capData, "getSubContent") as? Array<String>
                                    sc?.forEach { s ->
                                        val t = s.trim()
                                        if (t.isNotEmpty() && !capsuleParts.contains(t)) capsuleParts.add(t)
                                    }
                                } catch (_: Throwable) {}
                                try {
                                    capsuleIcon = XposedHelpers.callMethod(capData, "getFirstIcon") as? android.graphics.drawable.Icon
                                } catch (_: Throwable) {}
                                if (brandColor == 0) {
                                    try {
                                        val cb = XposedHelpers.callMethod(capData, "getCustomBrandColor") as? Int ?: 0
                                        val b = XposedHelpers.callMethod(capData, "getBrandColor") as? Int ?: 0
                                        brandColor = if (cb != 0) cb else b
                                    } catch (_: Throwable) {}
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }

                val appName = if (pkg.isNotEmpty()) appLabel(pkg) else serviceName
                val viewTexts = mutableListOf<String>()
                val contentV = try {
                    if (cardView != null) XposedHelpers.callMethod(cardView, "getCardContentView") as? View else null
                } catch (_: Throwable) { null } ?: cardView
                collectVisibleTexts(contentV, viewTexts, 12)
                val allCardTexts = mutableListOf<String>()
                collectAllTexts(cardView, allCardTexts)

                // 过滤出实时状态/进度文案（剔除纯应用名，保留如「剩余 6 分钟 / 1.2km / 10:26 到达」）
                val isSystemHost = pkg == "com.hihonor.assistant" || pkg == "com.hihonor.android.launcher" ||
                    pkg == "com.android.systemui" || appName.contains("YOYO", ignoreCase = true)
                val statusParts = capsuleParts.filter { it != appName && it != pkg }
                val detailParts = viewTexts.filter { it != appName && it != pkg }
                val rawTexts = (detailParts + statusParts + viewTexts + capsuleParts + allCardTexts)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()

                val title: String
                val subtitle: String
                when {
                    detailParts.isNotEmpty() -> {
                        title = detailParts[0]
                        val extra = detailParts.getOrNull(1)
                            ?: statusParts.firstOrNull { it != title && !title.contains(it) }
                        subtitle = when {
                            extra != null && (isSystemHost || extra.length >= 8 || appName.isEmpty() || extra.contains(appName)) -> extra
                            extra != null -> "$appName · $extra"
                            !isSystemHost && appName.isNotEmpty() -> appName
                            else -> "实况通知"
                        }
                    }
                    statusParts.isNotEmpty() -> {
                        title = statusParts[0]
                        val extra = statusParts.getOrNull(1)
                        subtitle = when {
                            extra != null && (isSystemHost || extra.length >= 8 || appName.isEmpty() || extra.contains(appName)) -> extra
                            extra != null -> "$appName · $extra"
                            !isSystemHost && appName.isNotEmpty() -> appName
                            else -> "实况通知"
                        }
                    }
                    appName.isNotEmpty() -> {
                        title = appName
                        subtitle = serviceName.takeIf {
                            it.isNotEmpty() && it != appName && it.any { ch -> ch.code > 127 }
                        } ?: "实况通知"
                    }
                    else -> return null
                }

                var recContentIntent: PendingIntent? = null
                for (fieldName in listOf("pendingIntent", "contentIntent", "clickIntent", "clickPendingIntent")) {
                    if (recContentIntent != null) break
                    recContentIntent = try {
                        XposedHelpers.getObjectField(rec, fieldName) as? PendingIntent
                    } catch (_: Throwable) { null }
                }
                val isNav = looksLikeNavigationService(pkg, appName, serviceName) || looksLikeNavigationTexts(rawTexts)
                return DynamicLiveItem(
                    key = rawKey,
                    pkg = pkg,
                    title = title,
                    subtitle = subtitle,
                    postTime = if (recTs > 0L) recTs else System.currentTimeMillis(),
                    cardView = cardView,
                    icon = capsuleIcon ?: recSmallIcon,
                    brandColor = brandColor,
                    serviceName = serviceName,
                    isNav = isNav,
                    rawTexts = rawTexts,
                    contentIntent = recContentIntent,
                )
            } catch (_: Throwable) {
                return null
            }
        }

        private fun collectDynamicLiveItems(): List<DynamicLiveItem> {
            val out = LinkedHashMap<String, DynamicLiveItem>()
            // 1. 直接遍历锁屏通知栈内的 DynamicCardView
            fun walk(v: View) {
                if (v.javaClass.name == LockIslandHook.DYNAMIC_CARD_VIEW_CLASS) {
                    parseDynamicCardRecord(null, v)?.let { item -> out[item.key] = item }
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            try { walk(stack) } catch (_: Throwable) {}

            // 2. 补充读取 NotificationCenterCardManager.dynamicCardMap（确保音乐锁屏或折叠态同样可见）
            try {
                val cl = LockIslandHook.systemUiClassLoader
                if (cl != null) {
                    val mgrCls = XposedHelpers.findClass(LockIslandHook.DYNAMIC_CARD_MANAGER_CLASS, cl)
                    val mgr = XposedHelpers.getStaticObjectField(mgrCls, "mNotificationCenterCardManager")
                    if (mgr != null) {
                        val map = XposedHelpers.getObjectField(mgr, "dynamicCardMap") as? Map<*, *>
                        map?.values?.forEach { rec ->
                            parseDynamicCardRecord(rec, null)?.let { item ->
                                if (!out.containsKey(item.key)) out[item.key] = item
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            val list = out.values.sortedByDescending { it.postTime }
            val sig = list.joinToString(";") { "${it.pkg}:${it.title}|${it.subtitle}" }
            if (sig != Island.lastLoggedLiveSig) {
                Island.lastLoggedLiveSig = sig
                if (list.isNotEmpty()) {
                    LockIslandHook.diag("liveCard: count=${list.size} -> $sig")
                }
            }
            return list
        }

        private fun bindLiveIcon(iv: ImageView?, live: DynamicLiveItem, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null

            // 1. 优先用实况胶囊/记录自带图标（如淘宝外卖骑手图标）
            try {
                val drw = live.icon?.loadDrawable(ctx)?.mutate()
                if (drw != null) {
                    iv.setImageDrawable(drw)
                    iv.visibility = View.VISIBLE
                    if (updateAccent) {
                        val aura = if (live.brandColor != 0) live.brandColor else sampleVibrantColor(drw)
                        capsule?.setAccentColor(aura)
                    }
                    return
                }
            } catch (_: Throwable) {}

            // 2. 次选用 DynamicCardView 卡片内图标
            extractCardViewIconDrawable(live.cardView)?.let { drw ->
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) {
                    val aura = if (live.brandColor != 0) live.brandColor else sampleVibrantColor(drw)
                    capsule?.setAccentColor(aura)
                }
                return
            }

            // 3. 兜底使用宿主应用图标
            if (live.pkg.isNotEmpty()) {
                setAppIcon(iv, live.pkg, updateAccent)
                if (updateAccent && live.brandColor != 0) capsule?.setAccentColor(live.brandColor)
            } else {
                iv.visibility = View.GONE
            }
        }

        private fun bindNotificationStack(iv: ImageView?, pkgs: List<String>, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null
            val drw = NotificationStackDrawable(ctx, pkgs)
            iv.setImageDrawable(drw)
            iv.visibility = View.VISIBLE
            if (updateAccent) {
                try { capsule?.setAccentColor(sampleVibrantColor(ctx.packageManager.getApplicationIcon(pkgs.first()), null)) } catch (_: Throwable) {}
            }
        }

        private fun bindFeedIcon(iv: ImageView?, feed: LiveFeed.Feed, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null
            val accent = feedAccent(feed)
            val drw: Drawable = try {
                if (feed.pkg.isNotEmpty()) ctx.packageManager.getApplicationIcon(feed.pkg) else null
            } catch (_: Throwable) { null } ?: FeedGlyphDrawable(feed.type, accent, feed.arrow)
            iv.setImageDrawable(drw)
            iv.visibility = View.VISIBLE
            if (updateAccent) capsule?.setAccentColor(if (feed.accent != 0) feed.accent else accent)
        }

        /** v1.3.37 只有单一应用的通知时不显示「N 条通知」聚合壳，展示该应用最新一条通知（保留全部通知 key 用于更新/移除检测） */
        private fun makeSingleAppNotifCard(list: List<IslandCard>, recency: Map<String, Long> = emptyMap()): IslandCard {
            val ordered = list.sortedByDescending { recency[it.id] ?: it.postTime }
            return ordered.first().copy(
                stackPkgs = null,
                stackKeys = ordered.map { it.id },
            )
        }

        private fun makeNormalGroupCard(list: List<IslandCard>, recency: Map<String, Long> = emptyMap()): IslandCard {
            val ordered = list.sortedByDescending { recency[it.id] ?: it.postTime }
            val distinctPkgs = ordered.map { it.pkg }.filter { it.isNotEmpty() }.distinct()
            return if (distinctPkgs.size <= 1) makeSingleAppNotifCard(ordered, recency)
            else makeNotifStackCard(ordered, recency)
        }

        private fun makeNotifStackCard(list: List<IslandCard>, recency: Map<String, Long> = emptyMap()): IslandCard {
            // v1.3.35 图标按最近通知时间/更新先后从左到右排列，每个应用只占一个图标（最多 3 枚）
            val ordered = list.sortedByDescending { recency[it.id] ?: it.postTime }
            val uniqPkgs = ArrayList<String>(5)
            for (c in ordered) {
                if (c.pkg.isNotEmpty() && !uniqPkgs.contains(c.pkg)) {
                    uniqPkgs.add(c.pkg)
                    if (uniqPkgs.size >= 5) break
                }
            }
            return IslandCard(
                id = "notifstack",
                tier = CardTier.NORMAL,
                pkg = ordered.first().pkg,
                title = "${list.size} 条通知",
                subtitle = "",
                postTime = ordered.first().postTime,
                stackPkgs = uniqPkgs,
                stackKeys = ordered.map { it.id },
                secret = list.any { it.secret },
            )
        }

        /** v1.3.92 热点/网络共享设置常驻通知：从普通通知聚合池移出，作为独立 LIVE 胶囊展示。
         *  该类通知会随连接设备/共享状态反复更新，留在 NORMAL 池会被误判为新通知反复触发 3 秒弹出并混入聚合。 */
        private fun isHotspotSharingNotif(item: NotifItem): Boolean {
            val sbn = item.sbn
            val pkg = sbn.packageName
            val n = sbn.notification
            val tag = (sbn.tag ?: "").lowercase()
            val key = (sbn.key ?: "").lowercase()
            // v1.3.93 真机热点通知由 pkg=android 发出，id=17304237，groupKey=TetheredNotification，
            // 标题为「1 台设备 / 正在共享移动网络…」，正文「已共享 xxx KB」；旧版只看设置包和文本所以漏匹配。
            val groupKey = ((sbn.groupKey ?: "") + " " + (n.group ?: "")).lowercase()
            val title = item.title.trim()
            val body = buildString {
                append(item.text)
                for (t in item.customTexts) { append(' '); append(t) }
            }
            val hay = (title + " " + body).lowercase()
            val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
            val tetherTag = tag.contains("tether") || tag.contains("hotspot") ||
                key.contains("tether") || key.contains("hotspot") ||
                groupKey.contains("tether") || groupKey.contains("hotspot")
            val tetherText = hay.contains("热点") || hay.contains("网络共享") ||
                hay.contains("tether") || hay.contains("hotspot")
            val tetherSystemState = (pkg == "android" || pkg == "com.android.networkstack.tethering") && ongoing &&
                (title == "1 台设备" || hay.contains("正在共享移动网络") || hay.contains("已共享") ||
                    hay.contains("shared"))
            if (tetherTag && ongoing) return true
            if (tetherSystemState) return true
            if (!tetherText && !tetherTag) return false
            val settingsPkg = pkg == "com.android.settings" || pkg == "com.hihonor.systemmanager" ||
                pkg == "com.hihonor.settings" || pkg == "com.hihonor.android.settings"
            val exactTitle = title.contains("热点网络共享") || title == "个人热点" ||
                title == "网络共享" || title == "热点和网络共享" || title == "网络和热点"
            return tetherTag || exactTitle || (settingsPkg && ongoing && tetherText)
        }

        /** v1.3.99 情景模式/免打扰常驻通知：pkg=com.android.systemui，tag=zenmode_notification_tag_MANUAL_RULE，
         *  标题「免打扰」正文「已开启“免打扰”」，extras.zen_mode_notification=true。
         *  将它从普通通知聚合池移出，作为独立 LIVE 胶囊展示，避免混入聚合/反复触发新通知 3 秒置顶。 */
        private fun isZenModeNotif(item: NotifItem): Boolean {
            val sbn = item.sbn
            if (sbn.packageName != "com.android.systemui") return false
            val n = sbn.notification
            val tag = (sbn.tag ?: "").lowercase()
            val key = (sbn.key ?: "").lowercase()
            if (tag.contains("zenmode_notification") || key.contains("zenmode_notification_tag")) return true
            val zenExtra = try {
                n.extras?.getBoolean("zen_mode_notification", false) == true
            } catch (_: Throwable) { false }
            if (zenExtra) return true
            val title = item.title.trim()
            val body = item.text.trim()
            return title == "免打扰" && (body.contains("免打扰") || body.contains("勿扰"))
        }

        private fun buildPriorityCards(
            notifs: List<NotifItem>,
            dynamicLives: List<DynamicLiveItem>,
            m: MediaController?,
            hasMedia: Boolean,
            playing: Boolean,
            privSetting: Boolean,
            feed: LiveFeed.Feed? = null,
            freshNotifId: String? = null,
            normalRecency: Map<String, Long> = emptyMap(),
            flashlightInfo: FlashlightInfo? = null,
        ): List<IslandCard> {
            val musicCards = mutableListOf<IslandCard>()
            val liveCards = mutableListOf<IslandCard>()
            val normalCards = mutableListOf<IslandCard>()

            // 外部实况（feed.json / 广播）演示通道保持最高优先级
            val feedCard: IslandCard? = if (feed != null) IslandCard(
                id = "feed:${feed.id}",
                tier = CardTier.LIVE,
                pkg = feed.pkg,
                title = feed.liveTitle,
                subtitle = feed.liveSubtitle,
                postTime = Long.MAX_VALUE - 1,
                feed = feed,
            ) else null

            if (hasMedia && m != null) {
                val title = m.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "正在播放"
                val artist = m.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
                musicCards.add(
                    IslandCard(
                        id = "media:${m.packageName}",
                        tier = CardTier.MUSIC,
                        pkg = m.packageName,
                        title = title,
                        subtitle = if (artist.isNotEmpty()) artist else appLabel(m.packageName),
                        postTime = Long.MAX_VALUE,
                        media = m,
                        playing = playing,
                    )
                )
            }

            // v1.3.88 手电筒开启时生成独立 LIVE 卡（与录音/时钟同级，不进入普通通知与聚合）
            if (flashlightInfo != null && flashlightInfo.on) {
                liveCards.add(
                    IslandCard(
                        id = "flashlight:main",
                        tier = CardTier.LIVE,
                        pkg = FlashlightSupport.PKG,
                        title = "手电筒",
                        subtitle = flashlightInfo.brightnessText,
                        postTime = flashlightInfo.since.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        flashlight = flashlightInfo,
                    )
                )
            }

            // 先入队荣耀自研 DynamicCardView 实况通知（外卖/打车/航班等），并记录对应 sbnKey 防重复
            val dynamicSbnKeys = HashSet<String>()
            for (live in dynamicLives) {
                live.backingSbnKey?.let { dynamicSbnKeys.add(it) }
                liveCards.add(
                    IslandCard(
                        id = "live:${live.key}",
                        tier = CardTier.LIVE,
                        pkg = live.pkg,
                        title = live.title,
                        subtitle = live.subtitle,
                        postTime = live.postTime,
                        live = live,
                    )
                )
            }

            val mediaPkg = if (hasMedia) m?.packageName else null
            for (item in notifs) {
                if (item.sbn.packageName == "io.github.sfour1977.honorlive") continue
                if (item.sbn.key in dynamicSbnKeys) continue
                if (item.sbn.packageName == RecorderSupport.PKG && item.recorder == null &&
                    (mediaPkg == RecorderSupport.PKG || item.customTexts.any { it.contains("播放") })
                ) continue
                if (mediaPkg != null && item.sbn.packageName == mediaPkg && item.isMediaTransport()) {
                    continue
                }
                val isHotspot = isHotspotSharingNotif(item)
                val isDnd = isZenModeNotif(item)
                val vis = item.sbn.notification.visibility
                val secret = if (isHotspot || isDnd) false else when {
                    vis == Notification.VISIBILITY_PUBLIC -> false
                    item.rowRedacted != null -> item.rowRedacted
                    else -> privSetting || vis == Notification.VISIBILITY_SECRET
                }
                var title = if (secret) appLabel(item.sbn.packageName)
                else item.title.ifEmpty { appLabel(item.sbn.packageName) }
                var sub = if (secret) "通知内容已隐藏" else item.text
                val isRecorderPkg = item.sbn.packageName == RecorderSupport.PKG
                if (!secret && item.sbn.packageName == "com.hihonor.deskclock") {
                    // v1.3.25 荣耀时钟自定义 RemoteViews（秒表/倒计时）：读取真实 Chronometer 状态实时计算完整时间
                    val texts = item.customTexts
                    val time = texts.firstOrNull { DeskClockText.timeRe.matches(it) }
                    title = DeskClockText.titleOf(item.clock, texts)
                    val rest = texts.filter { it != time && it != title && it != appLabel(item.sbn.packageName) && it.length <= 20 }
                    val liveTime = DeskClockText.display(item.sbn.key, item.clock, time ?: "", SystemClock.elapsedRealtime())
                    sub = liveTime.ifEmpty { rest.joinToString(" · ").ifEmpty { "正在运行" } }
                    val dbg = item.customTexts.joinToString("|") +
                        " clock=" + (item.clock?.let { "cd=${it.countDown},vis=${it.chronometerVisible},base=${it.base}" } ?: "null")
                    if (dbg != lastClockTextLog) {
                        lastClockTextLog = dbg
                        LockIslandHook.diag("live: clock texts=[${item.customTexts.joinToString("|")}] $dbg -> $title / $sub")
                    }
                } else if (!secret && isRecorderPkg) {
                    // v1.3.63 荣耀录音机常驻通知：脱离普通通知与聚合，做成与时钟同级的独立实况胶囊
                    val rec = item.recorder
                    title = if (rec?.paused == true) "已暂停" else "录音中"
                    sub = RecorderSupport.display(rec, "", SystemClock.elapsedRealtime())
                    val dbg = "rec=" + (rec?.let { "paused=${it.paused},base=${it.base},text=${it.text}" } ?: "null") +
                        " texts=[" + item.customTexts.joinToString("|") + "] -> $title / $sub"
                    if (dbg != lastRecorderTextLog) {
                        lastRecorderTextLog = dbg
                        LockIslandHook.diag("live: recorder $dbg")
                    }
                } else if (!secret && isDnd) {
                    // v1.4.0 情景模式/免打扰常驻通知：按系统通知实际标题识别当前情景（免打扰/睡眠/个人/工作/自定义等）
                    title = item.title.trim().ifEmpty { "免打扰" }
                    sub = "情景模式 · 已开启"
                } else if (!secret && item.title.isEmpty() && item.customTexts.isNotEmpty()) {
                    title = item.customTexts.first()
                    if (item.text.isEmpty()) sub = item.customTexts.getOrElse(1) { "" }
                }
                val isLive = isRecorderPkg || isHotspot || isDnd || item.isLiveNotification()
                val card = IslandCard(
                    id = "notif:${item.sbn.key}",
                    tier = if (isLive) CardTier.LIVE else CardTier.NORMAL,
                    pkg = item.sbn.packageName,
                    title = title,
                    subtitle = sub,
                    // 热点通知会随流量字节持续更新 postTime，固定为最低实时优先级，避免在胶囊队列里来回跳位
                    postTime = if (isHotspot) 0L else item.sbn.postTime,
                    notif = item,
                    secret = secret,
                    clock = if (item.sbn.packageName == "com.hihonor.deskclock") item.clock else null,
                    recorder = if (isRecorderPkg && !secret) item.recorder else null,
                    isHotspot = isHotspot && !secret,
                    isDnd = isDnd && !secret,
                )
                if (isLive) liveCards.add(card) else normalCards.add(card)
            }

            liveCards.sortByDescending { it.postTime }
            // v1.3.35 普通通知按最近到达/更新时间倒序（更新的应用排前面，用于单卡切换和聚合图标顺序）
            normalCards.sortByDescending { normalRecency[it.id] ?: it.postTime }
            // v1.3.24 多条普通消息聚合成一条原生风格「N 条通知」+ 叠放应用图标
            // v1.3.34 freshNotifId 命中的新通知先拆出来单独成卡展示，其余通知在后方保持聚合/单卡；到期后再合并
            val normalOut = ArrayList<IslandCard>(2)
            if (normalCards.size > 1) {
                val freshIdx = if (freshNotifId != null) normalCards.indexOfFirst { it.id == freshNotifId } else -1
                if (freshIdx >= 0) {
                    val freshCard = normalCards[freshIdx]
                    val rest = normalCards.filterIndexed { i, _ -> i != freshIdx }
                    normalOut.add(freshCard)
                    when {
                        rest.size > 1 -> normalOut.add(makeNormalGroupCard(rest, normalRecency))
                        rest.size == 1 -> normalOut.add(rest[0])
                    }
                } else {
                    normalOut.add(makeNormalGroupCard(normalCards, normalRecency))
                }
            } else if (normalCards.size == 1) {
                normalOut.add(normalCards[0])
            }
            // v1.3.36 取消通知全局最高优先级：默认排在可展开实况/媒体卡之后；
            // 仅在亮屏或新通知到达时由 notifPriorityUntil 临时置顶 3 秒，到期后回到可展开前景卡
            val out = ArrayList<IslandCard>(normalOut.size + musicCards.size + liveCards.size + 1)
            if (feedCard != null) out.add(feedCard)
            out.addAll(musicCards)
            out.addAll(liveCards)
            out.addAll(normalOut)
            return out
        }

        private fun renderPageDots(total: Int, active: Int) {
            pageDots?.update(total, active, Island.isDarkForeground)
        }

        private fun setVisIfChanged(v: View?, vis: Int) {
            if (v != null && v.visibility != vis) v.visibility = vis
        }

        /** v1.3.86 方案 C：导航胶囊折叠态拆出道路名与剩余时间/距离/预计到达 */
        private fun navInfoForCard(card: IslandCard): NavCollapsedInfo? {
            val feed = card.feed
            if (feed != null && feed.type == "nav") {
                val title = card.title.ifEmpty { feed.liveTitle }
                val appName = if (feed.pkg.isNotEmpty()) appLabel(feed.pkg) else ""
                val rawParts = listOf(
                    feed.road, feed.subtitle, feed.remainTime, feed.remainDistance,
                    feed.eta, feed.liveSubtitle,
                ).map { it.trim() }.filter { it.isNotEmpty() && it != title }
                return parseNavCollapsedInfo(
                    title = title,
                    appName = appName,
                    rawParts = rawParts,
                    fallbackSubtitle = feed.road.ifEmpty { feed.subtitle },
                )
            }
            val live = card.live
            if (live != null && live.isNav) {
                val appName = if (live.pkg.isNotEmpty()) appLabel(live.pkg) else ""
                val rawParts = (live.rawTexts + listOf(live.serviceName))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                return parseNavCollapsedInfo(
                    title = card.title.ifEmpty { "导航中" },
                    appName = appName.ifEmpty { live.serviceName },
                    rawParts = rawParts,
                    fallbackSubtitle = card.subtitle,
                )
            }
            return null
        }

        private fun bindCardToSlot(
            slot: CardSlotViews,
            card: IslandCard,
            cardIndex: Int,
            total: Int,
            isFront: Boolean,
        ) {
            slot.boundCardId = card.id
            val multi = total > 1
            if (card.tier == CardTier.MUSIC && card.media != null) {
                if (isFront) {
                    showingMusic = true
                    activeMediaCtrl = card.media
                }
                applyClockCardStyle(slot, false)
                applyArtStyle(slot, isMusic = true)
                setVisIfChanged(slot.liveDot, View.GONE)
                if (slot.title.text?.toString() != card.title) slot.title.text = card.title
                if (slot.sub.text?.toString() != card.subtitle) slot.sub.text = card.subtitle
                setVisIfChanged(slot.sub, if (card.subtitle.isEmpty()) View.GONE else View.VISIBLE)
                bindMusicArtwork(slot.art, card.media, updateAccent = isFront)
                updateMusicArtRotation(slot, card)
                setVisIfChanged(slot.playBtn, View.VISIBLE)
                bindPlayPauseIcon(slot.playBtn, slot.playPauseVector, card.playing)
                setVisIfChanged(slot.badge, View.GONE)
                setVisIfChanged(slot.miniWave, View.GONE)
            } else {
                if (isFront) {
                    showingMusic = false
                    activeMediaCtrl = null
                }
                applyArtStyle(slot, isMusic = false)
                resetArtForNonMusic(slot)
                val clockCard = isClockCard(card)
                val recorderCard = isRecorderCard(card)
                val flashlightCard = isFlashlightCard(card)
                val compactCard = clockCard || recorderCard || flashlightCard
                applyClockCardStyle(
                    slot, compactCard, recorder = recorderCard,
                    recorderPaused = card.recorder?.paused == true,
                    stopwatch = clockCard && isStopwatchCard(card),
                    flashlight = flashlightCard
                )
                setVisIfChanged(slot.liveDot, if (compactCard || card.tier == CardTier.LIVE) View.VISIBLE else View.GONE)
                val navInfo = if (compactCard) null else navInfoForCard(card)
                if (navInfo != null) {
                    // v1.3.86 导航胶囊方案 C：第一行「主文案 + 道路名」，第二行「剩余时间 · 剩余距离 · 预计到达」
                    val titleBase = card.title.ifEmpty { "导航中" }
                    val road = navInfo.road.trim()
                    val detail = navInfo.detail.trim()
                    val display = if (road.isNotEmpty() && road != titleBase) "$titleBase  $road" else titleBase
                    if (slot.title.text?.toString() != display || (slot.title.text is Spanned) != (road.isNotEmpty() && road != titleBase)) {
                        if (road.isNotEmpty() && road != titleBase) {
                            val sb = SpannableStringBuilder(titleBase)
                            val start = sb.length
                            sb.append("  ").append(road)
                            sb.setSpan(RelativeSizeSpan(0.84f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            sb.setSpan(StyleSpan(Typeface.NORMAL), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            sb.setSpan(ForegroundColorSpan(Color.argb(236, 255, 255, 255)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            slot.title.text = sb
                        } else {
                            slot.title.text = titleBase
                        }
                    }
                    if (detail.isNotEmpty()) {
                        if (slot.sub.text?.toString() != detail) slot.sub.text = detail
                        slot.sub.setTextColor(Color.argb(208, 255, 255, 255))
                        setVisIfChanged(slot.sub, View.VISIBLE)
                    } else {
                        setVisIfChanged(slot.sub, View.GONE)
                    }
                } else {
                    if (slot.title.text?.toString() != card.title || slot.title.text is Spanned) {
                        slot.title.text = card.title
                    }
                    val wantSub = if (flashlightCard) "" else card.subtitle
                    if (slot.sub.text?.toString() != wantSub) slot.sub.text = wantSub
                    slot.sub.setTextColor(Color.argb(185, 255, 255, 255))
                    setVisIfChanged(
                        slot.sub,
                        if (flashlightCard || (card.subtitle.isEmpty() && !compactCard)) View.GONE else View.VISIBLE
                    )
                }
                val stackPkgs = card.stackPkgs
                if (compactCard) {
                    // v1.3.28 荣耀时钟秒表/倒计时：系统主题风格线性图标 + 加粗大号主数据
                    // v1.3.63 录音机常驻通知复用同一排版，图标绑定系统录音应用图标
                    // v1.3.64 标准宽度胶囊：时钟右侧显示状态，录音右侧显示迷你实时声波
                    // v1.3.88 手电筒：白底圆形徽章 + 标题 + 右侧亮度文字
                    when {
                        flashlightCard -> bindFlashlightGlyph(slot, card)
                        clockCard -> bindClockGlyph(slot, card)
                        else -> bindRecorderGlyph(slot, card)
                    }
                    slot.clockCompactW = measureClockCapsuleWidth(slot)
                    setVisIfChanged(slot.playBtn, View.GONE)
                    if (flashlightCard) {
                        setVisIfChanged(slot.badge, View.VISIBLE)
                        val bt = FlashlightSupport.state.brightnessText
                        if (slot.badge.text?.toString() != bt) slot.badge.text = bt
                        setVisIfChanged(slot.miniWave, View.GONE)
                    } else if (clockCard) {
                        // v1.3.67 秒表恢复右侧「运行中/已暂停/已完成」状态文案
                        setVisIfChanged(slot.badge, View.VISIBLE)
                        val st = clockStatusText(card)
                        if (slot.badge.text?.toString() != st) slot.badge.text = st
                        setVisIfChanged(slot.miniWave, View.GONE)
                    } else {
                        setVisIfChanged(slot.badge, View.GONE)
                        setVisIfChanged(slot.miniWave, View.VISIBLE)
                        slot.miniWave.setRunning(card.recorder?.paused != true)
                    }
                } else if (stackPkgs != null) {
                    applyStackArtStyle(slot, stackPkgs.size)
                    bindNotificationStack(slot.art, stackPkgs, updateAccent = isFront)
                    setVisIfChanged(slot.playBtn, View.GONE)
                    setVisIfChanged(slot.badge, View.GONE)
                    setVisIfChanged(slot.miniWave, View.GONE)
                } else {
                    val live = card.live
                    val notif = card.notif
                    val feed = card.feed
                    when {
                        feed != null -> bindFeedIcon(slot.art, feed, updateAccent = isFront)
                        live != null -> bindLiveIcon(slot.art, live, updateAccent = isFront)
                        card.isDnd -> bindDndGlyph(slot, card)
                        notif != null -> bindNotificationIcon(slot.art, notif, updateAccent = isFront)
                        else -> setAppIcon(slot.art, card.pkg, updateAccent = isFront)
                    }
                    setVisIfChanged(slot.playBtn, View.GONE)
                    // v1.3.24 取消「当前序号/总数」角标，多胶囊只保留左右小括号提示
                    setVisIfChanged(slot.badge, View.GONE)
                    setVisIfChanged(slot.miniWave, View.GONE)
                }
            }
        }

        /** v1.3.39 全局取消胶囊左右两侧/左下右下角的小括号，不再显示任何括号提示 */
        private fun refreshBracketVisibility() {
            setVisIfChanged(bracketLeft, View.GONE)
            setVisIfChanged(bracketRight, View.GONE)
            setVisIfChanged(bracketCornerLeft, View.GONE)
            setVisIfChanged(bracketCornerRight, View.GONE)
        }

        private fun renderFrontCardOnly() {
            if (cards.isEmpty()) return
            if (activeCardIndex >= cards.size) activeCardIndex = 0
            val card = cards[activeCardIndex]
            val multi = cards.size > 1
            setVisIfChanged(backCapsule, if (multi) View.VISIBLE else View.GONE)
            refreshBracketVisibility()
            renderPageDots(cards.size, activeCardIndex)
            frontSlot?.let { slot ->
                bindCardToSlot(slot, card, activeCardIndex, cards.size, isFront = true)
            }
            if (capsuleBaseSideMargin >= 0) {
                syncCapsuleHostWidthToFront(animate = capsuleHostWidthNow > 0 && !swipingCard && !animatingDeckSwitch)
            }
        }

        private fun renderCurrentCard() {
            if (cards.isEmpty()) return
            val armedAt = pendingSingleArriveAt
            val armedFull = pendingSingleArriveFull
            pendingSingleArriveAt = 0L
            cancelSingleNotifArrive(reset = true)
            renderFrontCardOnly()
            val freshArmed = armedAt > 0L &&
                android.os.SystemClock.elapsedRealtime() - armedAt < 1200L
            if (freshArmed && cards.size == 1 && cards[0].tier == CardTier.NORMAL &&
                screenInteractive && !Island.isInMusicKeyguardMode() && !liveCapsuleHidden &&
                !expanded && !liveWindowOpen &&
                root?.visibility == View.VISIBLE && capsule != null && frontSlot != null) {
                LockIslandHook.diag("notif: single arrive armed consumed full=$armedFull")
                playSingleNotificationArrive(full = armedFull)
            }
            if (cards.size > 1) {
                ensureBackPreviewCard(activeCardIndex + 1)
                // v1.3.19 音乐锁屏会把背板内容 alpha 清 0 防重影；切回普通/展开态其它服务胶囊时必须恢复，避免背板只剩玻璃壳看着像镂空
                if (!swipingCard && !animatingDeckSwitch) {
                    backSlot?.root?.let { bc ->
                        val want = currentBackRestContentAlpha()
                        if (Math.abs(bc.alpha - want) > 0.01f) bc.alpha = want
                    }
                }
            } else {
                backPreviewIndex = -1
                backPreviewSig = ""
            }
        }

        /** v1.3.25 轻量时钟 ticker：胶囊/背板/展开大卡原地刷新秒表百分秒与倒计时，不重绑卡片
         *  v1.3.63 同时刷新荣耀录音机的运行计时与暂停状态（50ms 循环保持胶囊/展开卡平滑同步） */
        private fun clockTick(): Boolean {
            if (!screenInteractive) return false
            val now = SystemClock.elapsedRealtime()
            var active = false
            fun refreshSlot(slot: CardSlotViews?) {
                val boundId = slot?.boundCardId ?: return
                val card = cards.firstOrNull { it.id == boundId } ?: return
                if (isFlashlightCard(card)) {
                    if (slot.root.visibility != View.VISIBLE) return
                    val flTitle = "手电筒"
                    val flBadge = FlashlightSupport.state.brightnessText
                    if (slot.title.text?.toString() != flTitle) slot.title.text = flTitle
                    if (slot.badge.text?.toString() != flBadge) slot.badge.text = flBadge
                    if (slot.badge.visibility != View.VISIBLE) slot.badge.visibility = View.VISIBLE
                    if (slot.sub.visibility != View.GONE) slot.sub.visibility = View.GONE
                    if (slot.miniWave.visibility != View.GONE) slot.miniWave.visibility = View.GONE
                    if (slot.liveDot.visibility != View.VISIBLE) slot.liveDot.visibility = View.VISIBLE
                    return
                }
                val clock = card.clock
                val recorder = isRecorderCard(card)
                if (clock == null && !recorder) return
                if (slot.root.visibility != View.VISIBLE) return
                val newTitle: String
                val shown: String
                if (recorder) {
                    var pausedNow = card.recorder?.paused == true
                    if (card.secret) {
                        newTitle = card.title
                        shown = card.subtitle
                    } else {
                        val liveInfo = RecorderSupport.read(card.notif?.rowView) ?: card.recorder
                        val paused = liveInfo?.paused == true
                        pausedNow = paused
                        newTitle = if (paused) "已暂停" else "录音中"
                        shown = RecorderSupport.display(liveInfo, card.subtitle, now).ifEmpty { "00:00" }
                        val dotColor = if (paused) Color.argb(225, 168, 168, 176) else Color.rgb(255, 74, 61)
                        (slot.liveDot.background as? GradientDrawable)?.setColor(dotColor)
                        val wantAlpha = if (paused) 0.82f else 1f
                        if (Math.abs(slot.art.alpha - wantAlpha) > 0.01f) slot.art.alpha = wantAlpha
                    }
                    // 右侧迷你声波跟随运行/暂停状态
                    if (slot.miniWave.visibility != View.VISIBLE) slot.miniWave.visibility = View.VISIBLE
                    slot.miniWave.setRunning(!pausedNow && !card.secret)
                } else {
                    newTitle = card.title
                    shown = DeskClockText.display(card.notif?.sbn?.key ?: card.id, clock, card.subtitle, now)
                    // v1.3.67 秒表与倒计时均显示右侧状态文案（运行中/已暂停/已完成）
                    val st = clockStatusText(card, shown)
                    if (slot.badge.visibility != View.VISIBLE) slot.badge.visibility = View.VISIBLE
                    if (slot.badge.text?.toString() != st) slot.badge.text = st
                    if (slot.miniWave.visibility != View.GONE) slot.miniWave.visibility = View.GONE
                }
                var textChanged = false
                if (slot.title.text?.toString() != newTitle) {
                    slot.title.text = newTitle
                    textChanged = true
                }
                if (slot.sub.text?.toString() != shown) {
                    slot.sub.text = shown
                    textChanged = true
                }
                if (slot.sub.visibility != View.VISIBLE) slot.sub.visibility = View.VISIBLE
                if (slot.isClockStyle && textChanged) {
                    val newW = measureClockCapsuleWidth(slot)
                    if (newW != slot.clockCompactW) {
                        slot.clockCompactW = newW
                        if (slot === frontSlot && !swipingCard && !animatingDeckSwitch && capsuleHostWidthNow > 0) {
                            val goal = frontHostWidthGoal()
                            val to = resolveHostWidthPx(goal)
                            capsuleHostWidthGoal = goal
                            if (Math.abs(to - capsuleHostWidthNow) > 1) animateCapsuleHostWidthToGoal(goal, 160L)
                            else applyCapsuleHostWidthPx(to, freezeBlur = false)
                        }
                    }
                }
                active = true
            }
            try {
                refreshSlot(frontSlot)
                refreshSlot(backSlot)
            } catch (_: Throwable) {}
            if (liveWindowOpen) {
                try {
                    if (livePanel?.refreshClockText(now) == true) active = true
                    if (livePanel?.refreshRecorderText(now) == true) active = true
                    livePanel?.refreshFlashlight()
                } catch (_: Throwable) {}
            }
            return active
        }

        private fun logStateIfChanged(isLocked: Boolean, liveCount: Int, normalCount: Int, hasMedia: Boolean) {
            val cur = "st=${LockIslandHook.statusBarState} locked=$isLocked ov=${isShadeOverlayOpen()} " +
                "mk=${Island.isInMusicKeyguardMode()} root=${root?.visibility} stack=${stack.visibility} " +
                "weHid=$weHidStack clkSup=$lastClockSuppressed noFpAvoid=${cachedCfg.disableFingerprintAvoidance} " +
                "m=$hasMedia live=$liveCount norm=$normalCount idx=$activeCardIndex/${cards.size} exp=$expanded"
            if (cur != lastDiagState) {
                lastDiagState = cur
                LockIslandHook.diag("gate: $cur")
            }
        }

        private fun tick() {
            syncScreenInteractiveFromPower()
            // v1.6.17 功耗优化：熄屏/AOD 期间不做通知重建、卡片渲染、导航预加载与文件扫描，只做必要保护；
            // 亮屏由 ACTION_SCREEN_ON 广播立即触发 tick 恢复全部逻辑（缺广播时由 2s 兜底轮询唤醒）。
            if (!screenInteractive) {
                try { syncNativeFlashlightHidden() } catch (_: Throwable) {}
                if (pendingNavLaunchPkg != null) {
                    LockIslandHook.diag("nav unlock: screen off -> cancel pending")
                    pendingNavLaunchPkg = null
                    pendingNavLaunchIntent = null
                    pendingNavLaunchAt = 0L
                    pendingNavBouncerSeen = false
                    liveBouncerGuard = false
                    try { restoreThirdPartyA11yAfterNavUnlock() } catch (_: Throwable) {}
                }
                if (liveWindowOpen) {
                    shouldHideStack = true
                    try { if (!animatingCollapse && stack.visibility == View.VISIBLE) hideStackKeepRows() } catch (_: Throwable) {}
                    updateClockAvoidanceState(false, animate = false)
                }
                return
            }
            try { ensureStackAnimIfStale() } catch (_: Throwable) {}
            val cfg = Config.read()
            cachedCfg = cfg
            Island.globalCfg = cfg
            try { syncNativeFlashlightHidden() } catch (_: Throwable) {}
            if (cfg.bracketStyle != lastBracketStyleCfg) {
                lastBracketStyleCfg = cfg.bracketStyle
                bracketCornerStyle = cfg.bracketStyle == 1
                lastSignature = ""
                if (cards.isNotEmpty()) renderFrontCardOnly()
            }
            if (lastDisableFpAvoid != null && lastDisableFpAvoid != cfg.disableFingerprintAvoidance) {
                Island.triggerAreaRefreshForFingerprintToggle()
            }
            lastDisableFpAvoid = cfg.disableFingerprintAvoidance

            val baseLocked = isKeyguardBaseLocked()
            if (!baseLocked) {
                liveBouncerGuard = false
                try { launchPendingNavIfUnlocked() } catch (_: Throwable) {}
            } else {
                val bouncerShowing = try { isKeyguardBouncerShowing() } catch (_: Throwable) { false }
                liveBouncerGuard = bouncerShowing || pendingNavLaunchPkg != null
                if (bouncerShowing && liveWindowOpen) {
                    try { closeLiveWindow() } catch (_: Throwable) {}
                }
                // v1.6.14 密码 bouncer（含待解锁导航）期间保持原生通知栈隐藏（不闪原生面板），且不压回/不改栈显示状态
                if (liveBouncerGuard) {
                    shouldHideStack = false
                    updateClockAvoidanceState(false, animate = false)
                }
                try { checkPendingNavWhileLocked() } catch (_: Throwable) {}
            }
            val keepStickyOff = liveWindowOpen && liveStickyOpen && !screenInteractive
            if (!cfg.enabled || (!baseLocked && !keepStickyOff)) {
                exitIslandImmediate()
                if (!cfg.enabled || !cfg.immersiveNaviEnabled) immersiveNavi?.update(null, false)
                else immersiveNavi?.onKeyguardState(false)
                logStateIfChanged(baseLocked, 0, 0, false)
                return
            }

            val keepSticky = liveWindowOpen && liveStickyOpen && cfg.liveWindowEnabled
            val inMusicKeyguard = Island.isInMusicKeyguardMode()
            if (inMusicKeyguard && liveWindowOpen && !keepSticky) dismissLiveWindowState()
            val liveWindowAllowed = cfg.liveWindowEnabled && (!inMusicKeyguard || keepSticky)
            val feed = if (liveWindowAllowed) LiveFeed.readActive() else null
            val r = ensureRoot() ?: return
            val host = r.parent as? ViewGroup
            if (host != null) syncCapsuleToShortcuts(host)

            val notifs = collectNotifs()
            val dynamicLives = collectDynamicLiveItems()
            val m = if (cfg.musicPriority) activeMedia() else null
            val playing = m?.playbackState?.state == PlaybackState.STATE_PLAYING
            val hasMedia = m != null && (playing || m.metadata != null)
            val priv = hideContent()

            var allCards = buildPriorityCards(
                notifs, dynamicLives, m, hasMedia, playing, priv,
                if (liveWindowAllowed) feed else null, freshNotifId, normalRecencyAt,
                // v1.7.1 原生媒体播放页（音乐锁屏）下也要保留手电筒胶囊：不再跟随 liveWindowAllowed 被屏蔽
                    flashlightInfo = FlashlightSupport.state.takeIf { it.on },
            )

            // v1.3.10 收起动画进行中：tick 不干预卡片/胶囊状态，避免动画被 dismiss 或胶囊重绘打断
            if (animatingLive && !liveWindowOpen) return

            // 记录本轮更新前真实显示在前景的卡片，供新通知/亮屏临时置顶结束后归还前景、以及到期退场动画判断
            val displayedFrontBefore = cards.getOrNull(
                activeCardIndex.coerceIn(0, (cards.size - 1).coerceAtLeast(0))
            )

            // v1.3.34/1.3.35/1.3.36 普通通知：新到/更新先单独展示 3 秒再融合进聚合；
            // 同时任何新到/更新通知与每次亮屏都只获得 3 秒临时置顶优先级，到期归还原可展开前景卡
            val nowMs = SystemClock.elapsedRealtime()
            val wallNow = System.currentTimeMillis()
            val passNormalIds = allCards.filter { it.tier == CardTier.NORMAL }
                .flatMap { it.stackKeys ?: listOf(it.id) }
            val passNormalKeySet = passNormalIds.toSet()
            val prevNotifKeys = lastNotifKeys
            val prevNormalSigs = lastNormalSigs
            val itemById = HashMap<String, NotifItem>(notifs.size)
            for (item in notifs) itemById["notif:${item.sbn.key}"] = item
            val curNormalSigs = HashMap<String, String>(passNormalIds.size)
            for (id in passNormalIds) {
                val item = itemById[id] ?: continue
                curNormalSigs[id] = normalNotifSignature(item)
            }
            val newNormalIds = passNormalIds.filter { it !in prevNotifKeys }
            val updatedNormalIds = passNormalIds.filter { id ->
                id in prevNotifKeys && curNormalSigs[id] != null &&
                    prevNormalSigs[id] != null && prevNormalSigs[id] != curNormalSigs[id]
            }
            val trackingFirstScan = !notifTrackingReady
            notifTrackingReady = true
            // v1.3.37 亮屏 3 秒置顶期间忽略系统唤醒触发的通知刷新（upd），也不拆新消息轮播：
            // 单应用只展示该应用最新通知，多应用只展示聚合通知胶囊
            val wakeSuppressEvents = nowMs < notifWakeSuppressUntil
            val changedEvents = if (trackingFirstScan || wakeSuppressEvents) emptyList() else
                (newNormalIds + updatedNormalIds).distinct()
            val changedEventSet = changedEvents.toSet()
            // v1.3.81 亮屏抑制窗口内（notifWakeSuppressUntil）也识别刚随亮屏出现的新单胶囊：
            // 通知到达把屏幕唤醒时，首轮 tick 的通知会被 wakeSuppressEvents 吞掉，导致单胶囊入场动画永远不触发；
            // 这里仅当唯一 NORMAL 卡片的通知时间就在本次亮屏附近（±4s）时认定为“刚到达”，旧未读通知不重播。
            var wakeSingleArrived = false
            if (wakeSuppressEvents && !wakeArriveFiredForScreenOn && screenInteractive && !trackingFirstScan &&
                allCards.size == 1 && allCards[0].tier == CardTier.NORMAL
            ) {
                val wc = allCards[0]
                val wi = wc.notif
                val wt = wi?.let { maxOf(it.sbn.postTime, it.sbn.notification.`when`) }
                    ?.takeIf { it > 0L } ?: wc.postTime
                val arrivedSinceScreenOff = screenOffWallMs > 0L && wt >= screenOffWallMs - 500L
                val arrivedNearWake = wakeScreenOnWallMs > 0L && wt >= wakeScreenOnWallMs - 4000L
                if (wt > 0L && (arrivedSinceScreenOff || arrivedNearWake)) {
                    wakeSingleArrived = true
                    wakeArriveFiredForScreenOn = true
                    LockIslandHook.diag(
                        "notif: wake single arrived title=${wc.title} age=${wakeScreenOnWallMs - wt}ms " +
                            "sinceOff=${if (arrivedSinceScreenOff) 1 else 0} " +
                            "suppressLeft=${notifWakeSuppressUntil - nowMs}ms"
                    )
                }
            }

            // 维护每个普通通知的最近到达/更新时间（epoch ms），供聚合图标按时间及更新顺序排列
            normalRecencyAt.keys.retainAll(passNormalKeySet)
            for (id in passNormalIds) {
                if (!normalRecencyAt.containsKey(id)) {
                    val item = itemById[id]
                    val base = item?.let { maxOf(it.sbn.postTime, it.sbn.notification.`when`) }
                        ?.takeIf { it > 0L } ?: wallNow
                    normalRecencyAt[id] = base
                }
            }
            if (changedEvents.isNotEmpty()) {
                for (id in changedEvents) normalRecencyAt[id] = wallNow
            }
            lastNormalSigs = curNormalSigs

            val idleForFresh = !liveWindowOpen && !expanded && !swipingCard && !animatingDeckSwitch &&
                !animatingCapsule && !animatingLive && !liveMorphActive && !pullingExpand
            // v1.3.38 展开大卡状态：通知仍可在底部胶囊区临时置顶显示 3 秒，不中断展开页本身
            val liveOverlayContext = liveWindowOpen && screenInteractive
            val liveOverlayReady = liveOverlayContext && !animatingLive && !liveMorphActive &&
                !livePullingDown && !animatingCapsule
            val notifStateIdle = idleForFresh || liveOverlayReady
            var rebuildForFresh = false
            var mergeFreshExpiredOnTick = false
            var priorityExpiredOnTick = false

            // v1.3.36 亮屏临时置顶：亮屏后的第一轮 tick 给通知 3 秒置顶优先级，记录熄屏前前景卡供到期归还
            if (wakeNotifPriorityPending) {
                wakeNotifPriorityPending = false
                if (liveOverlayContext && passNormalIds.isNotEmpty()) {
                    notifPriorityUntil = nowMs + freshNotifHoldMs
                    notifPriorityReturnId = null
                    if (freshNotifId != null) {
                        freshNotifId = null
                        freshNotifUntil = 0L
                        rebuildForFresh = true
                    }
                    LockIslandHook.diag(
                        "notif: wake 3s priority live overlay normals=${passNormalIds.size}"
                    )
                } else if (screenInteractive && idleForFresh && passNormalIds.isNotEmpty()) {
                    val hadPriority = notifPriorityUntil > nowMs
                    if (!hadPriority) notifPriorityReturnId = null
                    val curFg = displayedFrontBefore
                    if (curFg != null && curFg.tier != CardTier.NORMAL) {
                        notifPriorityReturnId = curFg.id
                    } else {
                        val pinnedCard = pinnedCardId?.let { pid -> cards.firstOrNull { it.id == pid } }
                        if (pinnedCard != null && pinnedCard.tier != CardTier.NORMAL) {
                            notifPriorityReturnId = pinnedCard.id
                        }
                    }
                    notifPriorityUntil = nowMs + freshNotifHoldMs
                    pinnedCardId = null
                    if (freshNotifId != null) {
                        freshNotifId = null
                        freshNotifUntil = 0L
                        rebuildForFresh = true
                    }
                    LockIslandHook.diag(
                        "notif: wake 3s priority front normals=${passNormalIds.size} return=${notifPriorityReturnId ?: "base"}"
                    )
                }
            }

            if (changedEvents.isNotEmpty() && (idleForFresh || liveOverlayContext)) {
                // 任何普通通知新到/更新：先开启 3 秒临时置顶；多余通知单独拆出展示 3 秒再融合
                if (liveWindowOpen) {
                    notifPriorityUntil = nowMs + freshNotifHoldMs
                    notifPriorityReturnId = null
                } else {
                    val hadPriority = notifPriorityUntil > nowMs
                    if (!hadPriority) notifPriorityReturnId = null
                    val curFg = displayedFrontBefore
                    if (curFg != null && curFg.tier != CardTier.NORMAL) {
                        notifPriorityReturnId = curFg.id
                    } else if (!hadPriority) {
                        val pinnedCard = pinnedCardId?.let { pid -> cards.firstOrNull { it.id == pid } }
                        if (pinnedCard != null && pinnedCard.tier != CardTier.NORMAL) {
                            notifPriorityReturnId = pinnedCard.id
                        }
                    }
                    notifPriorityUntil = nowMs + freshNotifHoldMs
                    pinnedCardId = null
                }
                if (passNormalIds.size > 1) {
                    val chosen = passNormalIds.firstOrNull { it in changedEventSet } ?: changedEvents.first()
                    val prevFresh = freshNotifId
                    freshNotifId = chosen
                    freshNotifUntil = nowMs + freshNotifHoldMs
                    rebuildForFresh = true
                    LockIslandHook.diag(
                        "notif: fresh standalone 3s id=$chosen total=${passNormalIds.size} " +
                            "new=${newNormalIds.size} upd=${updatedNormalIds.size}" +
                            if (prevFresh != null && prevFresh != chosen) " replace=$prevFresh" else ""
                    )
                } else {
                    if (freshNotifId != null) {
                        freshNotifId = null
                        freshNotifUntil = 0L
                        rebuildForFresh = true
                    }
                    LockIslandHook.diag(
                        "notif: priority 3s single id=${passNormalIds.firstOrNull()} return=${notifPriorityReturnId ?: "base"}"
                    )
                }
            } else if (passNormalIds.size <= 1) {
                if (freshNotifId != null) {
                    freshNotifId = null
                    freshNotifUntil = 0L
                    rebuildForFresh = true
                }
            } else if (changedEvents.isNotEmpty()) {
                // 展开/横滑等操作中不打断；仅清理已不存在的 fresh 通知
                if (freshNotifId != null && !passNormalKeySet.contains(freshNotifId)) {
                    freshNotifId = null
                    freshNotifUntil = 0L
                    rebuildForFresh = true
                }
            } else if (freshNotifId != null) {
                val fid = freshNotifId
                if (fid == null || !passNormalKeySet.contains(fid)) {
                    freshNotifId = null
                    freshNotifUntil = 0L
                    rebuildForFresh = true
                } else if (nowMs >= freshNotifUntil && notifStateIdle) {
                    freshNotifId = null
                    freshNotifUntil = 0L
                    rebuildForFresh = true
                    mergeFreshExpiredOnTick = true
                    LockIslandHook.diag("notif: fresh 3s expired -> merge into aggregate total=${passNormalIds.size}")
                }
            }
            // 3 秒临时置顶到期：展开大卡只撤销底部通知覆盖，普通锁屏归还亮屏/通知覆盖前的前景卡
            if (notifPriorityUntil > 0L && nowMs >= notifPriorityUntil && notifStateIdle) {
                notifPriorityUntil = 0L
                priorityExpiredOnTick = true
                if (liveWindowOpen) {
                    notifPriorityReturnId = null
                    LockIslandHook.diag("notif: priority 3s expired -> live pool restore (notif behind services)")
                } else {
                    val ret = notifPriorityReturnId
                    notifPriorityReturnId = null
                    if (ret != null) pinnedCardId = ret
                    LockIslandHook.diag("notif: priority 3s expired -> return=${ret ?: "base"}")
                }
            }
            if (rebuildForFresh) {
                allCards = buildPriorityCards(
                    notifs, dynamicLives, m, hasMedia, playing, priv,
                    if (liveWindowAllowed) feed else null, freshNotifId, normalRecencyAt,
                    // v1.7.1 原生媒体播放页（音乐锁屏）下也要保留手电筒胶囊：不再跟随 liveWindowAllowed 被屏蔽
                    flashlightInfo = FlashlightSupport.state.takeIf { it.on },
                )
            }

            // v1.3.36 临时置顶生效时把普通通知块整体移到最前，到期后恢复基础排序（通知回到可展开卡之后）
            val notifPriorityActive = notifPriorityUntil > nowMs && allCards.any { it.tier == CardTier.NORMAL }
            if (notifPriorityActive) {
                val frontNormals = allCards.filter { it.tier == CardTier.NORMAL }
                val others = allCards.filter { it.tier != CardTier.NORMAL }
                allCards = frontNormals + others
            } else if (notifPriorityUntil > nowMs && allCards.none { it.tier == CardTier.NORMAL }) {
                notifPriorityUntil = 0L
                notifPriorityReturnId = null
            }

            val cardsDiag = allCards.joinToString("|") { "${it.tier}:${it.title}:${it.stackPkgs?.size ?: 0}" } +
                " notifs=" + notifs.joinToString(",") { "${it.sbn.packageName}:${it.title}" }
            if (cardsDiag != lastCardsDiag) {
                lastCardsDiag = cardsDiag
                LockIslandHook.diag("cards(${allCards.size}): $cardsDiag")
            }

            // v1.3.24/1.3.35 监听新消息到达与同 key 更新：刷新胶囊并把最新通知卡推到首位（实时通知优先显示）
            val curNotifKeys = allCards.filter { it.tier == CardTier.NORMAL }
                .flatMap { it.stackKeys ?: listOf(it.id) }.toSet()
            val newNotifArrived = (changedEvents.isNotEmpty() || wakeSingleArrived) && curNotifKeys.isNotEmpty()
            lastNotifKeys = curNotifKeys
            val forceNotifFront = newNotifArrived && curNotifKeys.isNotEmpty() &&
                !liveWindowOpen && !expanded && !swipingCard && !animatingDeckSwitch
            // v1.3.33 亮屏静止多胶囊时新消息走“后景弹出覆盖前景”过场；熄屏或单卡仍直接刷新
            val popNewNotifOnTick = forceNotifFront && screenInteractive && allCards.size > 1 &&
                !inMusicKeyguard && !liveCapsuleHidden && !animatingLive && !liveMorphActive &&
                !animatingCapsule && !pullingExpand && r.visibility == View.VISIBLE
            if (forceNotifFront) {
                activeCardIndex = 0
                lastSignature = ""
                LockIslandHook.diag(
                    "notif: new message -> refresh capsule front n=${curNotifKeys.size} pop=$popNewNotifOnTick" +
                        if (wakeSingleArrived) " wake=true" else ""
                )
                // v1.3.80 单应用单胶囊到达动画：在识别到新消息时挂起，由随后一次 renderCurrentCard 消费，
                // 避免被其它瞬时动画标志位拦截导致完全无动画
                if (screenInteractive && allCards.size == 1 && allCards[0].tier == CardTier.NORMAL &&
                    !inMusicKeyguard && !liveCapsuleHidden && !expanded && !liveWindowOpen &&
                    !swipingCard && !animatingDeckSwitch && !pullingExpand) {
                    pendingSingleArriveAt = nowMs
                    pendingSingleArriveFull = wakeSingleArrived || !(displayedFrontBefore?.tier == CardTier.NORMAL &&
                        prevNotifKeys.isNotEmpty() && prevNotifKeys == curNotifKeys)
                    LockIslandHook.diag(
                        "notif: single arrive armed full=${pendingSingleArriveFull} " +
                            "animCap=$animatingCapsule animLive=$animatingLive morph=$liveMorphActive"
                    )
                }
            }

            // 音乐锁屏下：强制通知栈停留在 NUMBER(2) 折叠态，底部锁屏岛取代原厂卡片与「● N 个通知」，仅展示非音乐通知
            if (inMusicKeyguard && !keepSticky) {
                immersiveNavi?.update(null, false)
                if (!expanded && !expandAfterMusicKeyguardExit) {
                    Island.collapseStackForMusicKeyguard()
                }
                val nonMusicCards = allCards.filter { it.tier != CardTier.MUSIC }
                cards = nonMusicCards
                shouldHideStack = false
                restoreStackIfWeHid()
                lastClockSuppressed = false
                val liveCount = nonMusicCards.count { it.tier == CardTier.LIVE }
                val normalCount = nonMusicCards.count { it.tier == CardTier.NORMAL }
                if (nonMusicCards.isEmpty() || expanded) {
                    immersiveNavi?.update(null, false)
                    if (!animatingCapsule) {
                        r.visibility = View.GONE
                        capsuleHost?.visibility = View.GONE
                    }
                    // v1.3.24 原生媒体页隐藏模块胶囊时暂停封面自转；退出媒体页后 sig 会重新渲染并按播放状态续转（保留角度）
                    frontSlot?.artAnim?.let { a -> try { if (a.isStarted && !a.isPaused) a.pause() } catch (_: Throwable) {} }
                    backSlot?.artAnim?.let { a -> try { if (a.isStarted && !a.isPaused) a.pause() } catch (_: Throwable) {} }
                    lastSignature = ""
                    logStateIfChanged(true, liveCount, normalCount, hasMedia)
                    return
                }
                activeCardIndex = if (forceNotifFront) 0 else pinnedCardId?.let { pid ->
                    nonMusicCards.indexOfFirst { it.id == pid }.takeIf { it >= 0 }
                } ?: 0
                if (pinnedCardId != null && nonMusicCards.none { it.id == pinnedCardId }) {
                    pinnedCardId = null
                }
                r.visibility = View.VISIBLE
                capsuleHost?.visibility = View.VISIBLE
                ensureCapsuleRestIfIdle()
                refreshDeckGlassBlur()
                if (!swipingCard && !animatingDeckSwitch) {
                    backSlot?.root?.let { bc ->
                        if (bc.alpha > 0.01f) bc.alpha = 0f
                    }
                }
                if (host != null && host.childCount > 0 && host.getChildAt(host.childCount - 1) !== r) {
                    r.bringToFront()
                }
                logStateIfChanged(true, liveCount, normalCount, hasMedia)

                val curCard = nonMusicCards[activeCardIndex]
                val nextCard = if (nonMusicCards.size > 1) nonMusicCards[(activeCardIndex + 1) % nonMusicCards.size] else null
                val sig = buildString {
                    append("mk|").append(activeCardIndex).append('/').append(nonMusicCards.size).append('|')
                    append(curCard.id).append('|').append(curCard.tier).append('|')
                    append(curCard.title).append('|')
                    if (!isTimeDrivenPkg(curCard.notif?.sbn?.packageName) && !isFlashlightCard(curCard)) append(curCard.subtitle)
                    append('|').append(curCard.secret)
                    curCard.stackKeys?.let { append("|sk:").append(it.joinToString(",")) }
                    if (nextCard != null) {
                        append("|next:").append(nextCard.id).append('|').append(nextCard.title).append('|')
                        if (!isTimeDrivenPkg(nextCard.notif?.sbn?.packageName) && !isFlashlightCard(nextCard)) append(nextCard.subtitle)
                        nextCard.stackKeys?.let { append("|nsk:").append(it.joinToString(",")) }
                    }
                }
                if (swipingCard || animatingDeckSwitch) return
                if (sig == lastSignature) return
                lastSignature = sig
                renderCurrentCard()
                return
            }

            cards = allCards
            if (allCards.isEmpty()) {
                immersiveNavi?.update(null, false)
                // v1.2.7 常驻展开页在熄屏/亮屏卡片短暂缺失时保持页面，不因 allCards 为空直接退出
                if (!(liveWindowOpen && liveStickyOpen)) {
                    exitIslandImmediate()
                    // v1.3.82 锁屏零卡片状态保留通知跟踪基线（空集合）：第一条消息到达时仍是“新到达”，
                    // 可正常触发单胶囊首次入场动画；只有解锁/切出锁屏退出时才重新走首扫抑制。
                    if (isKeyguardBaseLocked()) {
                        notifTrackingReady = true
                        lastNotifKeys = emptySet()
                        lastNormalSigs = emptyMap()
                    }
                    logStateIfChanged(true, 0, 0, false)
                    return
                }
            }

            activeCardIndex = if (forceNotifFront) 0 else pinnedCardId?.let { pid ->
                allCards.indexOfFirst { it.id == pid }.takeIf { it >= 0 }
            } ?: 0
            if (pinnedCardId != null && allCards.none { it.id == pinnedCardId }) {
                pinnedCardId = null
            }

            val liveCount = allCards.count { it.tier == CardTier.LIVE }
            val normalCount = allCards.count { it.tier == CardTier.NORMAL }
            try { preloadNaviIfNeeded(allCards, baseLocked, inMusicKeyguard) } catch (t: Throwable) {
                LockIslandHook.diag("immersive: preload failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            try { syncImmersiveNavi(allCards, baseLocked, inMusicKeyguard) } catch (t: Throwable) {
                LockIslandHook.diag("immersive: sync failed: ${t.javaClass.simpleName}: ${t.message}")
            }

            if (liveWindowOpen) {
                // v1.2.7 全屏实况页展开态：底部胶囊只显示“其它服务”（不含当前展开的服务），没有其它服务则隐藏
                shouldHideStack = true
                if (!animatingCollapse && stack.visibility == View.VISIBLE) {
                    hideStackKeepRows()
                }
                updateClockAvoidanceState(false, animate = false)
                val freezeLayout = liveForwardToSystem || liveSystemFollow || livePullingDown || animatingLive || liveMorphActive
                if (screenInteractive) {
                    liveRoot?.visibility = View.VISIBLE
                    if (!freezeLayout) setPageSystemClockHidden(true)
                    if (inMusicKeyguard && !animatingLive && !liveMorphActive && nativeMusicHiddenViews.isEmpty()) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNativeMusicProbeAt > 1200L) {
                            lastNativeMusicProbeAt = now
                            hideNativeMusicPageForLive(animate = false)
                        }
                    }
                } else {
                    if (!parkHolderOffscreenForPowerOff()) {
                        liveRoot?.visibility = View.INVISIBLE
                        setPageSystemClockHidden(false)
                    }
                }

                val eligible = allCards.filter { it.tier != CardTier.MUSIC && (it.tier == CardTier.LIVE || it.feed != null) }
                // v1.3.12 底部胶囊池包含媒体类通知胶囊（以及其它实况/导航），展开卡片下方始终能看到其它服务胶囊
                val capsulePool = allCards.filter { it.tier == CardTier.MUSIC || it.tier == CardTier.LIVE || it.feed != null }
                val boundId = livePanel?.currentBoundId() ?: liveStickyCard?.id
                val ni = if (boundId != null) eligible.indexOfFirst { it.id == boundId } else -1
                val stickyHold = liveStickyOpen &&
                    (!screenInteractive || (SystemClock.elapsedRealtime() - liveLastScreenOnAt < 15_000L))
                if (ni < 0) {
                    // v1.3.60：当前卡片已结束（如秒表复位后通知消失），若还有其它可展示卡片立即切过去，
                    // 不再停留在旧卡上反复出现 row missing，也无需等 stickyHold 15 秒
                    if (eligible.isNotEmpty()) {
                        val nextIdx = 0
                        LockIslandHook.diag("live: bound card ended (id=$boundId) -> switch to ${eligible[nextIdx].id}")
                        liveCards = eligible
                        liveIndex = nextIdx
                        liveStickyCard = eligible[nextIdx]
                        pinnedCardId = eligible[nextIdx].id
                        if (!animatingLive) {
                            try {
                                livePanel?.update(eligible[nextIdx], nextIdx, eligible.size)
                                positionLiveCard()
                            } catch (_: Throwable) {}
                        }
                        syncLiveBottomCapsule(capsulePool, eligible[nextIdx].id, r, allCards)
                        logStateIfChanged(true, liveCount, normalCount, hasMedia)
                        return
                    }
                    if (stickyHold && liveStickyCard != null) {
                        // v1.2.7 熄屏/刚亮屏瞬间卡片数据可能短暂缺失：保持当前全屏页不退出
                        LockIslandHook.diag("live: keep sticky page card transiently absent bound=$boundId screenOn=$screenInteractive")
                        liveStickyCard?.let { sc ->
                            if (!animatingLive) {
                                try { livePanel?.refreshBound(sc) } catch (_: Throwable) {}
                                positionLiveCard()
                            }
                        }
                        syncLiveBottomCapsule(capsulePool, boundId, r, allCards)
                        logStateIfChanged(true, liveCount, normalCount, hasMedia)
                        return
                    }
                    // 对应华为「结束实况窗」：宿主实况已过期/消失 → 自动收起回胶囊
                    LockIslandHook.diag("live: bound card ended (id=$boundId) -> auto collapse")
                    closeLiveWindow(auto = true)
                    return
                }
                liveCards = eligible
                liveIndex = ni
                liveStickyCard = eligible[ni]
                if (!animatingLive) {
                    livePanel?.update(eligible[ni], ni, eligible.size)
                    if (!freezeLayout) {
                        positionLiveCard()
                        if (screenInteractive) setPageSystemClockHidden(true)
                    }
                }
                syncLiveBottomCapsule(capsulePool, eligible[ni].id, r, allCards)
                logStateIfChanged(true, liveCount, normalCount, hasMedia)
                return
            }
            if (!livePreloadParked && liveRoot?.visibility == View.VISIBLE && !liveMorphActive && !animatingLive) {
                dismissLiveWindowState()
            }
            if (screenInteractive) maybeRestoreClockIdle("idle-tick")
            if (r.visibility == View.VISIBLE) ensureCapsuleRestIfIdle()

            if (expanded) {
                shouldHideStack = false
                refreshBracketVisibility()
                if (!animatingCapsule) {
                    r.visibility = View.GONE
                    capsuleHost?.visibility = View.GONE
                }
                restoreStackIfWeHid()
                updateClockAvoidanceState(false, animate = true)
                logStateIfChanged(true, liveCount, normalCount, hasMedia)
                return
            }

            if (liveCapsuleHidden) {
                // 下滑隐藏胶囊后保持隐藏，直到解锁/进入音乐锁屏/重新锁屏
                r.visibility = View.GONE
                capsuleHost?.visibility = View.GONE
            } else {
                r.visibility = View.VISIBLE
                capsuleHost?.visibility = View.VISIBLE
            }
            refreshDeckGlassBlur()
            if (!swipingCard && !animatingDeckSwitch) {
                backSlot?.root?.let { bc ->
                    if (Math.abs(bc.alpha - backRestContentAlpha) > 0.01f) bc.alpha = backRestContentAlpha
                }
            }
            if (host != null && host.childCount > 0 && host.getChildAt(host.childCount - 1) !== r) {
                r.bringToFront()
            }
            shouldHideStack = cfg.hideOriginal && !liveBouncerGuard && pendingNavLaunchPkg == null
            if (shouldHideStack) {
                if (!animatingCollapse && stack.visibility == View.VISIBLE) {
                    hideStackKeepRows()
                }
                updateClockAvoidanceState(true, animate = true)
            } else if (!liveBouncerGuard && pendingNavLaunchPkg == null) {
                restoreStackIfWeHid()
                updateClockAvoidanceState(false, animate = true)
            } else {
                updateClockAvoidanceState(false, animate = true)
            }
            logStateIfChanged(true, liveCount, normalCount, hasMedia)

            val curCard = allCards[activeCardIndex]
            val nextCard = if (allCards.size > 1) allCards[(activeCardIndex + 1) % allCards.size] else null
            val sig = buildString {
                append(activeCardIndex).append('/').append(allCards.size).append('|')
                append(curCard.id).append('|').append(curCard.tier).append('|')
                append(curCard.title).append('|')
                if (!isTimeDrivenPkg(curCard.notif?.sbn?.packageName) && !isFlashlightCard(curCard)) append(curCard.subtitle)
                navInfoForCard(curCard)?.let { append("|nav:").append(it.road).append('|').append(it.detail) }
                append('|').append(curCard.playing).append('|').append(curCard.secret)
                curCard.stackKeys?.let { append("|sk:").append(it.joinToString(",")) }
                if (nextCard != null) {
                    append("|next:").append(nextCard.id).append('|').append(nextCard.title).append('|')
                    if (!isTimeDrivenPkg(nextCard.notif?.sbn?.packageName) && !isFlashlightCard(nextCard)) append(nextCard.subtitle)
                    navInfoForCard(nextCard)?.let { append("|nnav:").append(it.road).append('|').append(it.detail) }
                    append('|').append(nextCard.playing)
                    nextCard.stackKeys?.let { append("|nsk:").append(it.joinToString(",")) }
                }
            }
            if (swipingCard || animatingDeckSwitch) return
            if (sig == lastSignature) return
            lastSignature = sig

            val prevFrontWasNormal = displayedFrontBefore?.tier == CardTier.NORMAL
            val returningToExpandable = (mergeFreshExpiredOnTick || priorityExpiredOnTick) && prevFrontWasNormal &&
                screenInteractive && !expanded && r.visibility == View.VISIBLE && cards.isNotEmpty() &&
                activeCardIndex in cards.indices && cards[activeCardIndex].tier != CardTier.NORMAL
            val singleNormalOnly = allCards.size == 1 && allCards[0].tier == CardTier.NORMAL
            val singleArriveOnTick = forceNotifFront && screenInteractive && singleNormalOnly &&
                !inMusicKeyguard && !liveCapsuleHidden && !animatingLive && !liveMorphActive &&
                !animatingCapsule && !pullingExpand && !swipingCard && !animatingDeckSwitch &&
                r.visibility == View.VISIBLE
            if (forceNotifFront && allCards.size <= 1) {
                LockIslandHook.diag(
                    "notif: single gate screen=$screenInteractive normalOnly=$singleNormalOnly " +
                        "hidden=$liveCapsuleHidden animLive=$animatingLive morph=$liveMorphActive " +
                        "animCap=$animatingCapsule pull=$pullingExpand swipe=$swipingCard " +
                        "deck=$animatingDeckSwitch vis=${r.visibility} cap=${capsule != null} " +
                        "slot=${frontSlot != null} mk=$inMusicKeyguard exp=$expanded"
                )
            }
            if (popNewNotifOnTick && capsule != null && backCapsule != null && frontSlot != null && backSlot != null) {
                playNewNotificationPop()
            } else if (singleArriveOnTick && capsule != null && frontSlot != null) {
                renderCurrentCard()
            } else if (returningToExpandable && capsule != null && backCapsule != null && frontSlot != null && backSlot != null) {
                playNotificationHideToCard(activeCardIndex)
            } else if (mergeFreshExpiredOnTick && screenInteractive && !expanded && r.visibility == View.VISIBLE &&
                activeCardIndex == 0 && cards.isNotEmpty() && cards[0].id == "notifstack"
            ) {
                playNotificationMergeAnimation()
            } else {
                renderCurrentCard()
            }
        }

        private fun setAppIcon(iv: ImageView?, pkg: String, updateAccent: Boolean = true) {
            if (iv == null) return
            iv.setPadding(0, 0, 0, 0)
            iv.background = null
            try {
                val drw = ctx.packageManager.getApplicationIcon(pkg)
                iv.setImageDrawable(drw)
                iv.visibility = View.VISIBLE
                if (updateAccent) capsule?.setAccentColor(sampleVibrantColor(drw))
            } catch (_: Throwable) {
                iv.visibility = View.GONE
            }
        }

        private fun appLabel(pkg: String): String = try {
            ctx.packageManager.getApplicationLabel(
                ctx.packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (_: Throwable) { pkg }

        private fun togglePlay() {
            val m = activeMediaCtrl ?: return
            try {
                val wasPlaying = m.playbackState?.state == PlaybackState.STATE_PLAYING
                if (wasPlaying) m.transportControls.pause()
                else m.transportControls.play()
                // v1.3.24 乐观同步封面自转：点击播放/暂停立即起转/停住，不等待下一轮 400ms tick
                frontSlot?.let { slot ->
                    if (slot.lastArtIsMusic == true && slot.artTrackKey != null) {
                        applyArtAnimPlaying(slot, !wasPlaying)
                    }
                }
                lastSignature = ""
                handler.postDelayed({ tick() }, 80)
            } catch (t: Throwable) { LockIslandHook.diag("media toggle failed: ${t.message}") }
        }
    }
}
