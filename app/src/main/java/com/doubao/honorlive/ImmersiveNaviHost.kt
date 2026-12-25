package com.doubao.honorlive

import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 荣耀锁屏沉浸导航宿主（OPPO Seedling Live Alert / 实况导航协议）。
 *
 * 地图 App（百度地图 22.4 / 高德 17.06）已内置 OPPO 锁屏沉浸导航客户端：
 *   - 宿主在 SystemUI 锁屏窗口里放一个 SurfaceView，把 surfaceView.getHostToken() 作为 hostToken；
 *   - bindService 到地图 App 的沉浸导航 Service，通过 Messenger 发消息 11（hostToken + display/card）；
 *   - App 在自己的进程里用 SurfaceControlViewHost 渲染地图，回消息 21 带 SurfacePackage；
 *   - 宿主调用 surfaceView.setChildSurfacePackage(sp) 把地图显示在锁屏内容下方。
 *
 * 消息协议（与 OPPO SystemUIPlugin IntentionMessenger 一致）：
 *   宿主 -> App: 11 bindHostToken / 12 layoutChange / 13 state(1 show,2 hide,4 startToHide) / 14 unbindHost
 *   App -> 宿主: 21 SurfacePackage / 22 request / 23 result（百度首帧绘制完成 state=1）
 */
internal class ImmersiveNaviHost(
    private val context: Context,
) {
    companion object {
        const val PKG_BAIDU = "com.baidu.BaiduMap"
        const val PKG_AMAP = "com.autonavi.minimap"
        private const val SERVICE_BAIDU = "com.baidu.baidumaps.oem.mapshare.MapShareService"
        private const val SERVICE_AMAP = "com.autonavi.minimap.immersenavi.AMapImmerseNaviService"
        private const val MSG_BIND_HOST = 11
        private const val MSG_LAYOUT_CHANGE = 12
        private const val MSG_STATE = 13
        private const val MSG_UNBIND = 14
        private const val MSG_SURFACE_PACKAGE = 21
        private const val MSG_RESULT = 23
        private const val MSG_BRIDGE_BINDER = 100
        private const val STATE_SHOW = 1
        const val ACTION_BAIDU_BRIDGE = "com.doubao.honorlive.action.BAIDU_NAVI_BRIDGE"
        const val ACTION_BAIDU_BRIDGE_STOP = "com.doubao.honorlive.action.BAIDU_NAVI_BRIDGE_STOP"
        private const val RELEASE_GRACE_MS = 15000L
        private const val BAIDU_FIRST_FRAME_FALLBACK_MS = 1200L
    }

    private val main = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    // 当前嵌入的卡片地图容器
    private var container: FrameLayout? = null
    private var hostCardId: String? = null

    // 当前期望连接的地图包名
    private var desiredPkg: String? = null

    // 绑定状态
    private var boundPkg: String? = null
    private var connecting = false
    private var appMessenger: Messenger? = null
    private var bindSent = false
    private var surfacePackage: SurfaceControlViewHost.SurfacePackage? = null
    private var mapRendered = false
    private var lastStateSent = -1
    private var serviceBound = false
    private var boundByBridge = false
    private var lastFailPkg: String? = null
    private var lastFailAt = 0L

    // v1.6.5 百度首帧前先暂存 SurfacePackage，等 App 发来 23 state=1 再贴上去，避免半成品地图边加载边抖
    private var pendingPackage: SurfaceControlViewHost.SurfacePackage? = null
    private var pendingPackageTimeout: Runnable? = null
    // v1.6.5 熄屏/解锁/卡片收起后保留地图服务一小段时间，短时间重新亮屏直接复用，避免每次重走百度桥接重建 MapShareService
    private var releaseGrace: Runnable? = null
    private var releasePending = false

    // 视图
    private var surfaceView: SurfaceView? = null
    private var lastW = 0
    private var lastH = 0
    private var lastInfo = Rect()
    private var lastCritical = Rect()
    private var lastOrientation = -1
    private var lastBoundsKey = ""

    // 延时任务
    private var bindRetry: Runnable? = null
    private var bindTimeout: Runnable? = null
    private var surfaceReplyTimeout: Runnable? = null

    private val hostMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_SURFACE_PACKAGE -> {
                    val sp = extractSurfacePackage(msg)
                    if (sp == null) {
                        diag("app reply 21 but SurfacePackage null")
                    } else {
                        onSurfacePackage(sp)
                    }
                }
                MSG_RESULT -> {
                    val st = try { msg.data?.getInt("state", 0) } catch (_: Throwable) { 0 }
                    diag("app result 23 state=$st pkg=$boundPkg")
                    if (st == STATE_SHOW) {
                        mapRendered = true
                        attachPendingPackage("firstframe")
                    }
                }
                MSG_BRIDGE_BINDER -> {
                    val binder = try { msg.data?.getBinder("binder") } catch (_: Throwable) { null }
                    if (binder == null) {
                        diag("baidu bridge reply binder=null")
                    } else if (boundPkg == PKG_BAIDU && connecting) {
                        connecting = false
                        cancelBindTimeout()
                        val m = Messenger(binder)
                        appMessenger = m
                        watchBaiduBinder(m, binder)
                        bindSent = false
                        diag("baidu bridge connected")
                        if (desiredPkg == PKG_BAIDU) {
                            trySendBind("bridge")
                            if (bindSent) sendState(STATE_SHOW)
                        }
                    } else {
                        diag("baidu bridge reply ignored boundPkg=$boundPkg connecting=$connecting")
                    }
                }
                else -> diag("app msg what=${msg.what} pkg=$boundPkg")
            }
        }
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val pkg = boundPkg
            if (pkg == null) {
                diag("service connected but boundPkg null (name=$name)")
                return
            }
            connecting = false
            cancelBindTimeout()
            if (service == null) {
                diag("service connected binder=null pkg=$pkg")
                return
            }
            val m = Messenger(service)
            appMessenger = m
            if (pkg == PKG_BAIDU) watchBaiduBinder(m, service)
            bindSent = false
            diag("service connected pkg=$pkg")
            if (desiredPkg == pkg) {
                trySendBind("connected")
                if (bindSent) sendState(STATE_SHOW)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            connecting = false
            diag("service disconnected pkg=$boundPkg")
            appMessenger = null
            bindSent = false
            cancelBindTimeout()
        }

        override fun onBindingDied(name: ComponentName?) {
            diag("service binding died pkg=$boundPkg -> release")
            releaseService("binding-died")
        }

        override fun onNullBinding(name: ComponentName?) {
            diag("service null binding pkg=$boundPkg (onBind returned null)")
            connecting = false
            cancelBindTimeout()
        }
    }

    /** 由卡片绑定回调调用：把地图 SurfaceView 放进导航卡片的占位容器里，并开始连接地图服务。 */
    fun attachTo(target: FrameLayout, cardId: String, pkg: String) {
        cancelScheduledRelease()
        if (container === target && surfaceView?.parent === target) {
            hostCardId = cardId
            update(pkg, true)
            return
        }
        detachCurrentSurface("reattach")
        resetSurfaceBinding("reattach")
        val sv = ensureSurfaceView()
        (sv.parent as? ViewGroup)?.removeView(sv)
        // 地图 SurfaceView 常驻在卡片 Glass 容器的最底层：四周留出 4dp 玻璃边框，content 覆盖在其上。
        // 卡片开合只改变所在窗口位置，不再把 SurfaceView 从容器里拔掉，避免每次展开/亮屏重新 bridge 和首帧渲染。
        val inset = (4f * density).toInt()
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply {
            leftMargin = inset; topMargin = inset; rightMargin = inset; bottomMargin = inset
            gravity = Gravity.TOP or Gravity.START
        }
        target.addView(sv, 0, lp)
        sv.visibility = View.VISIBLE
        // v1.6.12 圆角跟随卡片真实圆角（28dp - 4dp 边），避免四角出现双层圆角缺口
        surfaceCornerRadiusPx = try {
            val cardView = target as? LiveGlassCardView
            if (cardView != null) (cardView.cornerRadiusPx - inset).coerceAtLeast(0f) else 24f * density
        } catch (_: Throwable) { 24f * density }
        applySurfaceCorner(sv)
        // v1.6.1 回退透明隐藏：SurfaceView 的 View alpha 对 SurfacePackage 子表面不可靠，会导致地图整块不显示
        try { sv.animate().cancel() } catch (_: Throwable) {}
        sv.alpha = 1f
        container = target
        hostCardId = cardId
        lastW = 0
        lastH = 0
        lastBoundsKey = ""
        lastFailPkg = null
        diag("attach surface into card=$cardId pkg=$pkg size=${target.width}x${target.height}")
        update(pkg, true)
    }

    /**
     * 形变/停靠期间隐藏地图 SurfaceView 的显示但不销毁 Surface 与地图包：
     * SurfaceView 是独立图层，不受卡片 canvas 圆角裁剪/缩放约束，必须显式隐藏，否则展开/收起瞬间会露出整块地图。
     */
    fun setSurfaceShown(shown: Boolean) {
        val sv = surfaceView ?: return
        val want = if (shown) View.VISIBLE else View.INVISIBLE
        if (sv.visibility != want) {
            try { sv.visibility = want } catch (_: Throwable) {}
            diag("surface shown=$shown")
        }
    }

    /** 卡片重建/切换/关闭时调用：从容器移除 SurfaceView；地图服务保留 6 秒以便短时间重亮屏直接复用。 */
    fun detachFrom(target: FrameLayout) {
        if (container !== target) return
        diag("detach surface from card=$hostCardId")
        container = null
        hostCardId = null
        resetSurfaceBinding("detach")
        detachCurrentSurface("detach")
        scheduleRelease("detach")
    }

    private fun resetSurfaceBinding(reason: String) {
        cancelPendingPackage()
        cancelSurfaceReplyTimeout()
        val old = surfacePackage
        surfacePackage = null
        try { surfaceView?.clearChildSurfacePackage() } catch (_: Throwable) {}
        if (old != null) {
            try { old.release() } catch (_: Throwable) {}
        }
        if (bindSent) sendUnbind()
        bindSent = false
        lastStateSent = -1
        mapRendered = false
        diag("surface reset reason=$reason")
    }

    private fun detachCurrentSurface(reason: String) {
        val sv = surfaceView ?: return
        try {
            (sv.parent as? ViewGroup)?.removeView(sv)
        } catch (_: Throwable) {}
        diag("surface removed reason=$reason")
    }

    /** 每轮 tick 调用：仅当展开的导航卡片处于可见状态时连接地图服务。 */
    fun update(navPkg: String?, shouldShow: Boolean) {
        if (navPkg == null || !shouldShow || container == null) {
            if (desiredPkg != null || boundPkg != null || connecting || appMessenger != null || surfacePackage != null || pendingPackage != null) {
                scheduleRelease("inactive")
            }
            return
        }
        cancelScheduledRelease()
        if (navPkg != desiredPkg) {
            diag("switch target pkg=$navPkg (from=${desiredPkg ?: "none"})")
            releaseService("switch")
            desiredPkg = navPkg
        }
        if (lastFailPkg == navPkg && SystemClock.elapsedRealtime() - lastFailAt < 6000L) return
        ensureBound(navPkg)
        if (appMessenger != null && bindSent) {
            sendState(STATE_SHOW)
        } else if (appMessenger != null) {
            trySendBind("show")
        }
    }

    private fun scheduleRelease(reason: String) {
        if (desiredPkg == null && boundPkg == null && !connecting && appMessenger == null && surfacePackage == null && pendingPackage == null) return
        if (releasePending) return
        releasePending = true
        val r = Runnable {
            releaseGrace = null
            if (releasePending) {
                releasePending = false
                diag("release grace expired reason=$reason")
                releaseInternal(reason)
            }
        }
        releaseGrace = r
        main.postDelayed(r, RELEASE_GRACE_MS)
    }

    private fun cancelScheduledRelease() {
        releasePending = false
        releaseGrace?.let { main.removeCallbacks(it) }
        releaseGrace = null
    }

    /** 锁屏状态切换：解锁时立即释放，避免地图 Service 在桌面继续持有。 */
    fun onKeyguardState(locked: Boolean) {
        if (!locked) {
            // 解锁后地图不需要在桌面继续占用服务，立即释放；锁屏期间不再走 15s 宽限期
            releaseInternal("keyguard-unlock")
        }
    }

    @Volatile private var surfaceCornerRadiusPx: Float = 24f * density
    @Volatile private var mapSurfaceHidden = false

    /**
     * v1.6.13 形变期间隐藏地图子表面（SurfacePackage 的 SurfaceControl）本身而不是盖一块不透明纯色遮罩：
     * 子表面常驻不销毁，仅把 alpha 设 0，卡片收缩时露出的是原生玻璃底，与其它卡片收缩一致，不再泛白高亮。
     * 返回 true 表示已成功控制（无 SurfacePackage 时返回 false，由调用方回退旧遮罩）。
     */
    fun setMapHidden(hidden: Boolean): Boolean {
        mapSurfaceHidden = hidden
        return applyMapSurfaceAlpha()
    }

    private fun applyMapSurfaceAlpha(): Boolean {
        val sp = surfacePackage ?: return false
        return try {
            val sc = XposedHelpers.callMethod(sp, "getSurfaceControl") ?: return false
            val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
            val tx = txCls.getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(tx, "setAlpha", sc, if (mapSurfaceHidden) 0f else 1f)
            XposedHelpers.callMethod(tx, "apply")
            true
        } catch (t: Throwable) {
            diag("setMapHidden failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun applySurfaceCorner(sv: SurfaceView) {
        try {
            val sc = sv.surfaceControl ?: return
            val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
            val tx = txCls.getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(tx, "setCornerRadius", sc, surfaceCornerRadiusPx)
            XposedHelpers.callMethod(tx, "apply")
        } catch (t: Throwable) {
            diag("setCornerRadius failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun ensureSurfaceView(): SurfaceView {
        surfaceView?.let { return it }
        val sv = SurfaceView(context).apply {
            setZOrderMediaOverlay(false)
            setZOrderOnTop(false)
            setBackgroundColor(Color.TRANSPARENT)
            holder.setFormat(PixelFormat.TRANSPARENT)
            visibility = View.VISIBLE
            isClickable = false
            isFocusable = false
        }
        // 卡片被移出窗口后 Surface 可能被销毁重建，重建时重新贴上已保存的 SurfacePackage 与圆角
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                diag("surface created size=${sv.width}x${sv.height}")
                applySurfaceCorner(sv)
                val sp = surfacePackage
                if (sp != null) {
                    try {
                        sv.setChildSurfacePackage(sp)
                        diag("surface created -> reattach SurfacePackage")
                    } catch (t: Throwable) {
                        diag("reattach SurfacePackage on created failed: ${t.message}")
                    }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                applySurfaceCorner(sv)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                diag("surface destroyed")
            }
        })
        sv.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            val w = r - l
            val h = b - t
            if (w > 0 && h > 0 && (w != lastW || h != lastH || l != ol || t != ot)) {
                updateBounds(w, h)
                applySurfaceCorner(sv)
            }
        }
        surfaceView = sv
        return sv
    }

    private fun updateBounds(w: Int, h: Int) {
        lastW = w
        lastH = h
        lastOrientation = context.resources.configuration.orientation
        // 卡片内小地图：display 参数按卡片地图区域的真实像素尺寸计算，
        // infoBounds 留少量边距、底部给文字叠加区留空间；criticalBounds 为 100x100px 重点区域。
        val edge = (8f * density).toInt().coerceAtMost(h / 8).coerceAtLeast(1)
        val bottomReserve = minOf((60f * density).toInt(), (h * 0.30f).toInt()).coerceAtLeast(edge)
        val bottom = (h - bottomReserve).coerceAtLeast(edge + 1)
        val info = Rect(0, edge, w, bottom).also {
            if (it.bottom <= it.top) it.bottom = it.top + 1
        }
        val half = 50
        val cy = minOf((h * 0.55f).toInt(), info.bottom - half)
            .coerceAtLeast((info.top + half).coerceAtMost(h - half))
            .coerceAtLeast(half.coerceAtMost(h / 2))
        val critical = Rect(
            (w / 2 - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (w / 2 + half).coerceAtMost(w),
            (cy + half).coerceAtMost(h)
        )
        lastInfo = info
        lastCritical = critical
        val key = "$w,$h,${lastOrientation},${info.left},${info.top},${info.right},${info.bottom},${critical.left},${critical.top},${critical.right},${critical.bottom}"
        if (key == lastBoundsKey) return
        lastBoundsKey = key
        diag("bounds ${w}x$h info=${info.toShortString()} critical=${critical.toShortString()}")
        if (appMessenger != null) {
            if (!bindSent) trySendBind("bounds") else sendLayoutChange()
        }
    }

    private fun markBindFail(pkg: String, reason: String, detail: String = "") {
        lastFailPkg = pkg
        lastFailAt = SystemClock.elapsedRealtime()
        connecting = false
        if (boundPkg == pkg) boundPkg = null
        appMessenger = null
        serviceBound = false
        boundByBridge = false
        diag("bind failed pkg=$pkg reason=$reason${if (detail.isNotEmpty()) " detail=$detail" else ""}")
    }

    private fun ensureBound(pkg: String) {
        if (boundPkg == pkg && (appMessenger != null || connecting)) return
        if (boundPkg != null || connecting) releaseService("rebind")
        if (pkg == PKG_BAIDU) {
            // 百度服务声明了 OPPO 专属 signature 权限，荣耀上 SystemUI 直接被 system_server 拒绝 bindService。
            // 改由百度 App 进程内的 Xposed 桥接直接实例化 MapShareService.onBind()，再把 binder 回传给宿主。
            boundPkg = pkg
            connecting = true
            bindSent = false
            surfacePackage = null
            mapRendered = false
            serviceBound = false
            boundByBridge = true
            try {
                val intent = Intent(ACTION_BAIDU_BRIDGE).apply {
                    setPackage(PKG_BAIDU)
                    addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    putExtra("replyTo", hostMessenger)
                }
                context.sendBroadcast(intent)
                diag("send baidu bridge broadcast")
            } catch (t: Throwable) {
                markBindFail(pkg, "bridge-send", "${t.javaClass.simpleName}: ${t.message}")
                return
            }
            cancelBindTimeout()
            bindTimeout = Runnable {
                if (connecting && boundPkg == pkg) {
                    markBindFail(pkg, "bridge-timeout", "确认 LSPosed 已勾选 com.baidu.BaiduMap 作用域")
                }
            }.also { main.postDelayed(it, 5000L) }
            return
        }
        val comp = ComponentName(pkg, SERVICE_AMAP)
        boundPkg = pkg
        connecting = true
        bindSent = false
        surfacePackage = null
        mapRendered = false
        serviceBound = false
        boundByBridge = false
        val intent = Intent().apply { setComponent(comp) }
        try {
            val ok = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            diag("bindService pkg=$pkg ok=$ok")
            if (!ok) {
                markBindFail(pkg, "bindService-false")
                return
            }
            serviceBound = true
        } catch (t: Throwable) {
            markBindFail(pkg, "bindService-exception", "${t.javaClass.simpleName}: ${t.message}")
            return
        }
        cancelBindTimeout()
        val pkgRef = pkg
        bindTimeout = Runnable {
            if (connecting && boundPkg == pkgRef) {
                markBindFail(pkgRef, "bind-timeout")
            }
        }.also { main.postDelayed(it, 5000L) }
    }

    /** 监听百度桥接 binder 死亡：百度进程被系统回收/重启后清掉旧连接并自动重连，避免一直往死 binder 发消息卡住。 */
    private fun watchBaiduBinder(m: Messenger, binder: IBinder) {
        try {
            binder.linkToDeath({
                main.post {
                    if (appMessenger !== m) return@post
                    diag("baidu bridge binder died -> reset")
                    appMessenger = null
                    bindSent = false
                    connecting = false
                    serviceBound = false
                    boundByBridge = false
                    boundPkg = null
                    cancelPendingPackage()
                    cancelBindRetry()
                    val pkg = desiredPkg
                    if (pkg == PKG_BAIDU && container != null) {
                        lastFailPkg = null
                        main.postDelayed({
                            if (desiredPkg == PKG_BAIDU) ensureBound(PKG_BAIDU)
                        }, 300L)
                    }
                }
            }, 0)
        } catch (t: Throwable) {
            diag("linkToDeath baidu failed: ${t.message}")
        }
    }

    private fun trySendBind(reason: String) {
        val messenger = appMessenger ?: return
        val pkg = boundPkg ?: return
        if (bindSent) return
        if (container == null || !desiredPkg.equals(pkg)) return
        val sv = surfaceView ?: return
        if (!sv.isAttachedToWindow || sv.width <= 0 || sv.height <= 0) {
            diag("trySendBind($reason): surface not ready (attached=${sv.isAttachedToWindow} w=${sv.width} h=${sv.height})")
            scheduleBindRetry(reason, pkg)
            return
        }
        if (sv.width != lastW || sv.height != lastH) updateBounds(sv.width, sv.height)
        val hostToken: IBinder? = try {
            sv.hostToken
        } catch (t: Throwable) {
            diag("getHostToken failed: ${t.message}")
            null
        }
        if (hostToken == null) {
            diag("trySendBind($reason): hostToken null")
            scheduleBindRetry(reason, pkg)
            return
        }
        val data = Bundle().apply {
            putBinder("hostToken", hostToken)
            putBundle("extra", buildExtra(pkg))
        }
        val msg = Message.obtain(null, MSG_BIND_HOST)
        msg.replyTo = hostMessenger
        msg.setData(data)
        try {
            messenger.send(msg)
            bindSent = true
            diag("send msg 11 bind pkg=$pkg token=$hostToken size=${sv.width}x${sv.height} " +
                "info=${lastInfo.toShortString()} critical=${lastCritical.toShortString()} reason=$reason")
            cancelBindRetry()
            scheduleSurfaceReplyTimeout(pkg)
            sendState(STATE_SHOW)
        } catch (t: Throwable) {
            diag("send msg 11 failed: ${t.message}")
            if (pkg == PKG_BAIDU) {
                // 百度桥接 binder 已失效：清理旧 messenger 重新走广播桥接
                appMessenger = null
                bindSent = false
                boundPkg = null
                connecting = false
                boundByBridge = false
                lastFailPkg = null
                if (desiredPkg == PKG_BAIDU) {
                    main.postDelayed({ if (desiredPkg == PKG_BAIDU) ensureBound(PKG_BAIDU) }, 200L)
                }
            } else {
                scheduleBindRetry(reason, pkg)
            }
        }
    }

    private fun scheduleBindRetry(reason: String, pkg: String) {
        cancelBindRetry()
        var tries = 0
        val r = object : Runnable {
            override fun run() {
                if (boundPkg != pkg || appMessenger == null || bindSent || container == null) return
                tries++
                if (tries > 50) {
                    diag("bind retry exhausted reason=$reason pkg=$pkg")
                    return
                }
                val sv = surfaceView
                if (sv != null && sv.isAttachedToWindow && sv.width > 0 && sv.height > 0) {
                    trySendBind("retry$tries")
                } else {
                    main.postDelayed(this, 100L)
                }
            }
        }
        bindRetry = r
        main.postDelayed(r, 100L)
    }

    private fun cancelBindRetry() {
        bindRetry?.let { main.removeCallbacks(it) }
        bindRetry = null
    }

    private fun scheduleSurfaceReplyTimeout(pkg: String) {
        cancelSurfaceReplyTimeout()
        val r = Runnable {
            if (boundPkg == pkg && bindSent && surfacePackage == null) {
                diag("NO SurfacePackage within 4s pkg=$pkg -> " +
                    if (pkg == PKG_AMAP) "高德可能未执行 natives.immerse_navi.init（AMapImmerseManager initConfig/IAjxContext 为空）"
                    else "百度服务可能被 u() 支持检测拦下或导航未处于骑行/步行状态")
            }
        }
        surfaceReplyTimeout = r
        main.postDelayed(r, 4000L)
    }

    private fun cancelSurfaceReplyTimeout() {
        surfaceReplyTimeout?.let { main.removeCallbacks(it) }
        surfaceReplyTimeout = null
    }

    private fun cancelBindTimeout() {
        bindTimeout?.let { main.removeCallbacks(it) }
        bindTimeout = null
    }

    private fun extractSurfacePackage(msg: Message): SurfaceControlViewHost.SurfacePackage? {
        val data = msg.data ?: return null
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                data.getParcelable("SurfacePackage", SurfaceControlViewHost.SurfacePackage::class.java)
            } else {
                @Suppress("DEPRECATION")
                data.getParcelable("SurfacePackage")
            }
        } catch (t: Throwable) {
            diag("extract SurfacePackage failed: ${t.message}")
            try {
                @Suppress("DEPRECATION")
                data.getParcelable("SurfacePackage")
            } catch (_: Throwable) { null }
        }
    }

    private fun onSurfacePackage(sp: SurfaceControlViewHost.SurfacePackage) {
        val sv = surfaceView
        if (sv == null || sv.parent == null || !sv.isAttachedToWindow) {
            diag("SurfacePackage arrived but surfaceView detached -> release package")
            try { sp.release() } catch (_: Throwable) {}
            return
        }
        cancelSurfaceReplyTimeout()
        // 百度：收到 SurfacePackage 时地图往往还没画出第一帧；先暂存，等 23 state=1 再贴上去，
        // 避免把刚初始化、还在补瓦片的地图直接露出来造成“加载卡顿/抖动”
        if (boundPkg == PKG_BAIDU && !mapRendered) {
            val oldPending = pendingPackage
            pendingPackage = sp
            if (oldPending != null && oldPending !== sp) {
                try { oldPending.release() } catch (_: Throwable) {}
            }
            cancelPendingPackageTimeout()
            val fallback = Runnable {
                pendingPackageTimeout = null
                attachPendingPackage("fallback")
            }
            pendingPackageTimeout = fallback
            main.postDelayed(fallback, BAIDU_FIRST_FRAME_FALLBACK_MS)
            diag("hold baidu SurfacePackage until first frame card=$hostCardId size=${sv.width}x${sv.height}")
            return
        }
        attachPackage(sp, "direct")
    }

    private fun attachPendingPackage(reason: String) {
        val sp = pendingPackage ?: return
        pendingPackage = null
        cancelPendingPackageTimeout()
        val sv = surfaceView
        if (sv == null || sv.parent == null || !sv.isAttachedToWindow) {
            try { sp.release() } catch (_: Throwable) {}
            return
        }
        attachPackage(sp, reason)
    }

    private fun attachPackage(sp: SurfaceControlViewHost.SurfacePackage, reason: String) {
        val sv = surfaceView ?: run {
            try { sp.release() } catch (_: Throwable) {}
            return
        }
        val old = surfacePackage
        surfacePackage = sp
        try { sv.setChildSurfacePackage(sp) } catch (t: Throwable) {
            diag("setChildSurfacePackage failed: ${t.message}")
            surfacePackage = null
            try { sp.release() } catch (_: Throwable) {}
            return
        }
        if (old != null && old !== sp) {
            try { old.release() } catch (_: Throwable) {}
        }
        mapRendered = boundPkg != PKG_BAIDU
        // 若形变仍在进行（先于首帧到达），把刚贴上的地图子表面保持隐藏，避免整块地图露出来
        if (mapSurfaceHidden) applyMapSurfaceAlpha()
        diag("SurfacePackage attached pkg=$boundPkg card=$hostCardId size=${sv.width}x${sv.height} reason=$reason")
    }

    private fun cancelPendingPackageTimeout() {
        pendingPackageTimeout?.let { main.removeCallbacks(it) }
        pendingPackageTimeout = null
    }

    private fun cancelPendingPackage() {
        cancelPendingPackageTimeout()
        val sp = pendingPackage
        pendingPackage = null
        if (sp != null) {
            try { sp.release() } catch (_: Throwable) {}
        }
    }

    private fun buildExtra(pkg: String): Bundle {
        val display = Bundle().apply {
            putInt("width", lastW.coerceAtLeast(1))
            putInt("height", lastH.coerceAtLeast(1))
            putInt("orientation", if (lastOrientation > 0) lastOrientation else Configuration.ORIENTATION_PORTRAIT)
            putParcelable("infoBounds", Rect(lastInfo))
            putParcelable("criticalBounds", Rect(lastCritical))
        }
        val card = Bundle().apply {
            putString("cardKey", "honor_navi_${if (pkg == PKG_BAIDU) "baidu" else "amap"}")
        }
        return Bundle().apply {
            putBundle("livealert.immersive.display", display)
            putBundle("livealert.immersive.card", card)
        }
    }

    private fun sendLayoutChange() {
        val messenger = appMessenger ?: return
        if (!bindSent) return
        val pkg = boundPkg ?: return
        val data = Bundle().apply {
            putInt("event", 1)
            putBundle("extra", buildExtra(pkg))
        }
        val msg = Message.obtain(null, MSG_LAYOUT_CHANGE)
        msg.setData(data)
        try {
            messenger.send(msg)
            diag("send msg 12 layout pkg=$pkg size=${lastW}x${lastH} info=${lastInfo.toShortString()}")
        } catch (_: Throwable) {}
    }

    private fun sendState(state: Int) {
        val messenger = appMessenger ?: return
        if (!bindSent) return
        if (lastStateSent == state) return
        val pkg = boundPkg ?: return
        val data = Bundle().apply {
            putInt("state", state)
            putBundle("extra", buildExtra(pkg))
        }
        val msg = Message.obtain(null, MSG_STATE)
        msg.setData(data)
        try {
            messenger.send(msg)
            lastStateSent = state
            diag("send msg 13 state=$state pkg=$pkg")
        } catch (_: Throwable) {}
    }

    private fun sendUnbind() {
        val messenger = appMessenger
        val pkg = boundPkg
        if (messenger != null && bindSent && pkg != null) {
            val hostToken = try { surfaceView?.hostToken } catch (_: Throwable) { null }
            val data = Bundle().apply {
                if (hostToken != null) putBinder("hostToken", hostToken)
                putBundle("extra", buildExtra(pkg))
            }
            val msg = Message.obtain(null, MSG_UNBIND)
            msg.setData(data)
            try { messenger.send(msg) } catch (_: Throwable) {}
        }
    }

    private fun releaseService(reason: String) {
        cancelScheduledRelease()
        cancelPendingPackage()
        cancelBindRetry()
        cancelBindTimeout()
        cancelSurfaceReplyTimeout()
        val pkg = boundPkg
        val wasBridge = boundByBridge
        sendUnbind()
        if (pkg != null && serviceBound) {
            try { context.unbindService(connection) } catch (_: Throwable) {}
        }
        if (pkg == PKG_BAIDU && wasBridge) {
            try {
                context.sendBroadcast(Intent(ACTION_BAIDU_BRIDGE_STOP).setPackage(PKG_BAIDU))
            } catch (_: Throwable) {}
        }
        appMessenger = null
        boundPkg = null
        connecting = false
        bindSent = false
        mapRendered = false
        lastStateSent = -1
        serviceBound = false
        boundByBridge = false
        val old = surfacePackage
        surfacePackage = null
        try { surfaceView?.clearChildSurfacePackage() } catch (_: Throwable) {}
        if (old != null) {
            try { old.release() } catch (_: Throwable) {}
        }
        diag("service released pkg=$pkg reason=$reason")
    }

    private fun releaseInternal(reason: String) {
        // v1.6.12 幂等保护：tick 在解锁态每个周期都会调 onKeyguardState(false)，
        // 没有任何绑定/连接/可用 Surface 时直接返回，避免每 400ms 空转解绑和刷日志。
        if (boundPkg == null && !connecting && !bindSent && !serviceBound &&
            desiredPkg == null && surfacePackage == null &&
            !releasePending && releaseGrace == null) return
        releaseService(reason)
        desiredPkg = null
    }

    private fun diag(msg: String) {
        LockIslandHook.diag("immersive: $msg")
    }
}

/**
 * 地图 App 进程侧补丁：仅当用户在 LSPosed 里给模块勾选了对应地图 App 作用域时生效。
 * - 百度 MapShareService.onBind 先调用 u() 检查“是否支持 OPPO 沉浸态”，荣耀上为 false 会 stopSelf 返回 null，
 *   这里把无参 boolean u() 固定返回 true；
 * - 高德记录 onBind/initMapView 结果用于确认 JS 是否已经执行 natives.immerse_navi.init。
 */
internal object ImmersiveNaviAppHooks {
    fun hook(lpparam: XC_LoadPackage.LoadPackageParam): Boolean {
        return when (lpparam.packageName) {
            ImmersiveNaviHost.PKG_BAIDU -> {
                hookBaidu(lpparam)
                true
            }
            ImmersiveNaviHost.PKG_AMAP -> {
                hookAmap(lpparam)
                true
            }
            else -> false
        }
    }

    @Volatile private var baiduBridgeRegistered = false
    private val baiduBridgeServices = java.util.Collections.synchronizedList(mutableListOf<Service>())

    private fun hookBaidu(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val cls = XposedHelpers.findClass("com.baidu.baidumaps.oem.mapshare.MapShareService", lpparam.classLoader)
            var hookedU = false
            XposedBridge.hookAllMethods(cls, "u", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val m = param.method as? java.lang.reflect.Method ?: return
                    if (m.parameterTypes.isEmpty() &&
                        (m.returnType == Boolean::class.javaPrimitiveType || m.returnType == java.lang.Boolean::class.java)
                    ) {
                        param.result = true
                        if (!hookedU) LockIslandHook.diag("baidu: MapShareService.u() forced true (bypass OPPO support check)")
                        hookedU = true
                    }
                }
            })
            XposedBridge.hookAllMethods(cls, "onBind", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    LockIslandHook.diag("baidu: MapShareService.onBind called")
                }
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    LockIslandHook.diag("baidu: MapShareService.onBind result=${param.result != null}")
                }
            })
            val mainProcess = lpparam.processName == lpparam.packageName
            if (mainProcess) {
                XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (baiduBridgeRegistered) return
                        val app = param.thisObject as? Application ?: return
                        baiduBridgeRegistered = true
                        registerBaiduBridge(app, lpparam.classLoader)
                    }
                })
                installBaiduMapDiag(lpparam.classLoader)
            }
            LockIslandHook.diag("baidu: hooks installed class=${cls.name} uHooked=$hookedU mainProc=$mainProcess proc=${lpparam.processName}")
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: hook failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 百度锁屏地图依赖 LockScreenMapController：
     *   - 静态开关 b 只有调用 g() 开启「锁屏地图模式」后才为 true；
     *   - e() 在 b=false 时直接返回 null，LockScreenMapView 拿到 null 就永远没有地图、不会触发首帧回调 23；
     *   - g() 内部又用 h() 做 OPPO 设备校验（sd.a.a(ctx).f()），荣耀上必为 false。
     * 所以这里：1) 把 h() 强制 true；2) 在 LockScreenMapView 初始化地图前若 b=false 就主动调 g() 开启；
     * 3) 各关键节点打日志，便于确认 WNavigator 是否真的处于步行/骑行导航中。
     */
    private fun installBaiduMapDiag(cl: ClassLoader) {
        try {
            val ctrlCls = XposedHelpers.findClass("com.baidu.bikenavi.ui.smallmap.LockScreenMapController", cl)
            XposedBridge.hookAllMethods(ctrlCls, "h", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    param.result = true
                }
            })
            XposedBridge.hookAllMethods(ctrlCls, "g", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val b = try { XposedHelpers.getStaticBooleanField(ctrlCls, "b") } catch (_: Throwable) { false }
                    LockIslandHook.diag("baidu: LockScreenMapController.g() done b=$b")
                }
            })
            XposedBridge.hookAllMethods(ctrlCls, "e", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val b = try { XposedHelpers.getStaticBooleanField(ctrlCls, "b") } catch (_: Throwable) { false }
                    LockIslandHook.diag("baidu: LockScreenMapController.e() b=$b view=${param.result != null}")
                }
            })
            val lsmvCls = XposedHelpers.findClass("com.baidu.baidumaps.oem.mapshare.LockScreenMapView", cl)
            XposedBridge.hookAllMethods(lsmvCls, "d", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    try {
                        val b = XposedHelpers.getStaticBooleanField(ctrlCls, "b")
                        if (!b) {
                            val inst = XposedHelpers.getStaticObjectField(ctrlCls, "a")
                            LockIslandHook.diag("baidu: lock mode b=false before initMapView -> call g()")
                            XposedHelpers.callMethod(inst, "g")
                            val b2 = XposedHelpers.getStaticBooleanField(ctrlCls, "b")
                            val fac = XposedHelpers.callMethod(inst, "f")
                            val mv = XposedHelpers.callMethod(fac, "b")
                            LockIslandHook.diag("baidu: enableresult b=$b2 mapView=${mv != null}")
                        }
                    } catch (t: Throwable) {
                        LockIslandHook.diag("baidu: enable lock mode failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val z = try { XposedHelpers.getObjectField(param.thisObject, "z") } catch (_: Throwable) { null }
                    LockIslandHook.diag("baidu: LockScreenMapView.initMapView map=${z != null}")
                }
            })
            try {
                val ffCls = XposedHelpers.findClass("com.baidu.baidumaps.oem.mapshare.LockScreenMapView\$a", cl)
                XposedBridge.hookAllMethods(ffCls, "onDrawFirstFrame", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        LockIslandHook.diag("baidu: LockScreenMapView onDrawFirstFrame")
                    }
                })
            } catch (t: Throwable) {
                LockIslandHook.diag("baidu: hook firstFrame failed: ${t.message}")
            }
            try {
                val cbCls = XposedHelpers.findClass("com.baidu.baidumaps.oem.mapshare.MapShareService\$a", cl)
                XposedBridge.hookAllMethods(cbCls, "onMapLoaded", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        LockIslandHook.diag("baidu: MapShareService.onMapLoaded -> send 23")
                    }
                })
            } catch (t: Throwable) {
                LockIslandHook.diag("baidu: hook onMapLoaded failed: ${t.message}")
            }
            hookPackageBufferCorner(cl, "baidu")
            LockIslandHook.diag("baidu: map diag hooks installed")
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: install map diag failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * v1.6.3 圆角：Android 17 的 SurfaceControlViewHost 字段是 mViewRoot（旧版叫 mViewRootImpl），
     * 其 mSurfaceControl 才是真正承载地图 buffer 的 BLAST 图层；SurfacePackage 自带的容器层不能设圆角。
     * getSurfacePackage 调用时 ViewRoot 还没完成首次 relayout，这里延后几次在 UI 线程对 buffer 层设 24dp 圆角。
     */
    private fun hookPackageBufferCorner(cl: ClassLoader, tag: String) {
        try {
            val hostCls = XposedHelpers.findClass("android.view.SurfaceControlViewHost", cl)
            XposedBridge.hookAllMethods(hostCls, "getSurfacePackage", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    try {
                        val host = param.thisObject
                        val vri = fieldInHierarchy(host, "mViewRoot")
                            ?: fieldInHierarchy(host, "mViewRootImpl")
                        if (vri == null) {
                            LockIslandHook.diag("$tag: corner root field not found hostFields=${fieldNames(host)}")
                            return
                        }
                        val handler = fieldInHierarchy(vri, "mHandler") as? Handler
                        val density = try { android.content.res.Resources.getSystem().displayMetrics.density } catch (_: Throwable) { 3.5f }
                        val radiusPx = 24f * density
                        for (delay in longArrayOf(60L, 320L, 900L)) {
                            val task = Runnable { applyBufferCorner(vri, tag, radiusPx, delay) }
                            if (handler != null) handler.postDelayed(task, delay) else android.os.Handler(Looper.getMainLooper()).postDelayed(task, delay)
                        }
                    } catch (t: Throwable) {
                        LockIslandHook.diag("$tag: corner hook post failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            })
            LockIslandHook.diag("$tag: SurfaceControlViewHost corner hook installed")
        } catch (t: Throwable) {
            LockIslandHook.diag("$tag: SurfaceControlViewHost corner hook failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun applyBufferCorner(vri: Any, tag: String, radiusPx: Float, delay: Long) {
        try {
            val sc = fieldInHierarchy(vri, "mSurfaceControl")
                ?: fieldInHierarchy(fieldInHierarchy(vri, "mSurface") ?: return, "mSurfaceControl")
                ?: run {
                    LockIslandHook.diag("$tag: corner vri sc not found fields=${fieldNames(vri)}")
                    return
                }
            val valid = try { XposedHelpers.callMethod(sc, "isValid") as? Boolean ?: true } catch (_: Throwable) { true }
            if (!valid) {
                LockIslandHook.diag("$tag: corner buffer sc invalid delay=$delay")
                return
            }
            val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
            val tx = txCls.getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(tx, "setCornerRadius", sc, radiusPx)
            XposedHelpers.callMethod(tx, "apply")
            LockIslandHook.diag("$tag: buffer corner applied radius=$radiusPx px delay=$delay sc=${sc.javaClass.simpleName}")
        } catch (t: Throwable) {
            LockIslandHook.diag("$tag: buffer corner failed delay=$delay: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun fieldNames(obj: Any): String {
        val out = ArrayList<String>()
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) out.add(f.name + ":" + f.type.simpleName)
            c = c.superclass
        }
        return out.joinToString("|")
    }

    private fun fieldInHierarchy(obj: Any, name: String): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (_: Throwable) {}
            c = c.superclass
        }
        return null
    }

    private fun registerBaiduBridge(app: Application, cl: ClassLoader) {
        try {
            val filter = IntentFilter().apply {
                addAction(ImmersiveNaviHost.ACTION_BAIDU_BRIDGE)
                addAction(ImmersiveNaviHost.ACTION_BAIDU_BRIDGE_STOP)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    when (intent?.action) {
                        ImmersiveNaviHost.ACTION_BAIDU_BRIDGE -> handleBaiduBridgeBind(intent, app, cl)
                        ImmersiveNaviHost.ACTION_BAIDU_BRIDGE_STOP -> destroyBaiduBridgeServices()
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            LockIslandHook.diag("baidu: bridge receiver registered")
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: register bridge failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun handleBaiduBridgeBind(intent: Intent, app: Application, cl: ClassLoader) {
        try {
            val replyTo = intent.getParcelableExtra("replyTo") as? Messenger ?: return
            val cls = XposedHelpers.findClass("com.baidu.baidumaps.oem.mapshare.MapShareService", cl)
            val svc = cls.getDeclaredConstructor().newInstance() as Service
            try {
                val m = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                m.isAccessible = true
                m.invoke(svc, app)
            } catch (_: Throwable) {}
            try {
                val f = Service::class.java.getDeclaredField("mApplication")
                f.isAccessible = true
                f.set(svc, app)
            } catch (_: Throwable) {}
            XposedHelpers.callMethod(svc, "onCreate")
            val binder = XposedHelpers.callMethod(svc, "onBind", Intent(ImmersiveNaviHost.ACTION_BAIDU_BRIDGE)) as? IBinder
            LockIslandHook.diag("baidu: bridge onBind binder=${binder != null}")
            if (binder == null) {
                try { XposedHelpers.callMethod(svc, "onDestroy") } catch (_: Throwable) {}
                return
            }
            baiduBridgeServices.add(svc)
            val msg = Message.obtain()
            msg.what = 100
            val data = Bundle().apply { putBinder("binder", binder) }
            msg.data = data
            replyTo.send(msg)
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: bridge bind failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun destroyBaiduBridgeServices() {
        try {
            val snapshot = synchronized(baiduBridgeServices) { baiduBridgeServices.toList() }
            baiduBridgeServices.clear()
            for (svc in snapshot) {
                try { XposedHelpers.callMethod(svc, "onUnbind", Intent(ImmersiveNaviHost.ACTION_BAIDU_BRIDGE)) } catch (_: Throwable) {}
                try { XposedHelpers.callMethod(svc, "onDestroy") } catch (_: Throwable) {}
            }
            LockIslandHook.diag("baidu: bridge services destroyed n=${snapshot.size}")
        } catch (t: Throwable) {
            LockIslandHook.diag("baidu: bridge destroy failed: ${t.message}")
        }
    }

    private fun hookAmap(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            val cls = XposedHelpers.findClass("com.autonavi.minimap.immersenavi.AMapImmerseNaviService", lpparam.classLoader)
            XposedBridge.hookAllMethods(cls, "onBind", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    LockIslandHook.diag("amap: AMapImmerseNaviService.onBind called")
                }
            })
            XposedBridge.hookAllMethods(cls, "a", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    if (param.args.size >= 3) {
                        LockIslandHook.diag("amap: initMapView result=${param.result != null}" +
                            if (param.result == null) " -> 高德 JS 未初始化沉浸态（initConfig/IAjxContext 为空）" else "")
                    }
                }
            })
            hookPackageBufferCorner(lpparam.classLoader, "amap")
            LockIslandHook.diag("amap: hooks installed class=${cls.name}")
        } catch (t: Throwable) {
            LockIslandHook.diag("amap: hook failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}