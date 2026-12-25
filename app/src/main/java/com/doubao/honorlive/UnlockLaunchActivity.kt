package com.doubao.honorlive

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.io.FileWriter

/**
 * 锁屏「打开导航」透明中转页。
 *
 * 荣耀 SystemUI 里直接调 StatusBarKeyguardViewManager.dismissWithAction(...) 会卡死锁屏/系统界面，
 * 所以由本 Activity 出现在锁屏之上（showWhenLocked + 透明主题），走系统标准的
 * KeyguardManager.requestDismissKeyguard()，并兼容旧版 FLAG_DISMISS_KEYGUARD（仅滑动锁屏生效）。
 *
 * v1.6.8:
 *  - 给窗口放一个透明 contentView，等窗口真正获得焦点/绘制后再请求解锁，避免应用处于“未可见”时
 *    requestDismissKeyguard / startActivity 被系统忽略或拦截；
 *  - 启动目标时只用包管理器解析出的已导出入口（百度 WelcomeScreen.Alias0 / 高德 SplashActivity），
 *    百度 MapsActivity 未导出，显式启动会 SecurityException；
 *  - 解锁超时/失败只结束中转页，锁屏大卡保持展开，不会闪回胶囊；
 *  - 关键节点写 app 外部目录 unlock.log 便于真机排查。
 */
class UnlockLaunchActivity : Activity() {
    companion object {
        private const val TAG = "LockIslandUnlock"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_LAUNCH = "launchIntent"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var targetPkg = ""
    private var requested = false
    private var launched = false
    private var polls = 0
    private var focused = false

    private val km: KeyguardManager? by lazy {
        try { getSystemService(KeyguardManager::class.java) } catch (_: Throwable) { null }
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            FileWriter(java.io.File(dir, "unlock.log"), true).use {
                it.write("${System.currentTimeMillis()} $msg\n")
            }
        } catch (_: Throwable) {}
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (launched || isFinishing || isDestroyed) return
            val locked = try { km?.isKeyguardLocked ?: false } catch (_: Throwable) { false }
            if (!locked) {
                log("poll unlocked after ${polls * 60}ms -> launch")
                launchTarget()
                return
            }
            if (++polls > 450) {
                log("poll timeout, still locked")
                finishQuiet()
                return
            }
            handler.postDelayed(this, 60L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            }
            // 兼容荣耀/旧框架：滑动锁屏（无密码）下显示即自动 dismiss keyguard。
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
            window.setDimAmount(0f)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        } catch (_: Throwable) {}
        targetPkg = intent?.getStringExtra(EXTRA_PKG).orEmpty()
        log("onCreate pkg=$targetPkg locked=${km?.isKeyguardLocked} secure=${km?.isKeyguardSecure}")
        if (targetPkg != ImmersiveNaviHost.PKG_BAIDU && targetPkg != ImmersiveNaviHost.PKG_AMAP) {
            log("unsupported pkg=$targetPkg")
            finishQuiet()
            return
        }
        // 放一个透明 View，让中转页成为真正绘制并获得焦点的前台 Activity（否则后台启动地图会被系统拦截）。
        val v = View(this)
        setContentView(v)
        v.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                focused = true
                log("window focus gained -> request dismiss")
                requestDismiss()
            }
        }
        handler.postDelayed({
            if (!requested && !launched && !isFinishing) {
                log("focus wait timeout -> request dismiss anyway")
                requestDismiss()
            }
        }, 220L)
    }

    override fun onResume() {
        super.onResume()
        // 用户在系统密码/指纹界面认证完成后中转页会重新回到前台：此时若锁屏已消失，立即启动地图
        val locked = try { km?.isKeyguardLocked } catch (_: Throwable) { null }
        log("onResume locked=$locked requested=$requested launched=$launched focused=$focused")
        if (locked == false && targetPkg.isNotEmpty()) {
            launchTarget()
            return
        }
        if (!focused && !requested) {
            // 部分场景不会回调 focus listener，退化为短延时后直接请求。
            handler.postDelayed({
                if (!requested && !launched && !isFinishing) requestDismiss()
            }, 80L)
        }
    }

    private fun requestDismiss() {
        if (requested || launched || isFinishing) return
        requested = true
        val keyguard = km
        if (keyguard == null) {
            log("no keyguard manager -> launch")
            launchTarget()
            return
        }
        try {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    log("dismiss succeeded locked=${try { km?.isKeyguardLocked } catch (_: Throwable) { null }}")
                    handler.removeCallbacks(pollRunnable)
                    handler.postDelayed(pollRunnable, 40L)
                }
                override fun onDismissCancelled() {
                    log("dismiss cancelled secure=${try { km?.isKeyguardSecure } catch (_: Throwable) { null }}")
                    if (try { km?.isKeyguardSecure } catch (_: Throwable) { false } == true) {
                        finishQuiet()
                    } else {
                        handler.removeCallbacks(pollRunnable)
                        handler.postDelayed(pollRunnable, 60L)
                    }
                }
                override fun onDismissError() {
                    log("dismiss error")
                    handler.removeCallbacks(pollRunnable)
                    handler.postDelayed(pollRunnable, 100L)
                }
            })
            log("requestDismissKeyguard posted locked=${keyguard.isKeyguardLocked} secure=${keyguard.isKeyguardSecure}")
        } catch (t: Throwable) {
            log("requestDismissKeyguard failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, 60L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        // 兜底：解锁过程中系统若把中转页销毁，只要锁屏已消失且还没拉起地图，就在这里补一次启动
        try {
            if (!launched && targetPkg.isNotEmpty() && km?.isKeyguardLocked == false) {
                log("destroy while unlocked -> launch target")
                launchTarget()
            }
        } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun readLaunchIntent(): Intent? = try {
        if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_LAUNCH, Intent::class.java)
        else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_LAUNCH) as? Intent
        }
    } catch (_: Throwable) { null }

    private fun launchTarget() {
        if (launched) return
        launched = true
        handler.removeCallbacks(pollRunnable)
        val pkg = targetPkg
        try {
            // 必须使用包管理器解析出的已导出入口（百度为 WelcomeScreen.Alias0，高德为 SplashActivity）。
            // 百度 MapsActivity 等主界面 Activity 未导出，外部显式启动会 SecurityException。
            val it = readLaunchIntent() ?: packageManager.getLaunchIntentForPackage(pkg)
            if (it != null) {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(it)
                log("launched pkg=$pkg via ${it.component?.flattenToShortString()}")
            } else {
                log("no launch intent pkg=$pkg")
            }
        } catch (t: Throwable) {
            log("launch failed pkg=$pkg: ${t.javaClass.simpleName}: ${t.message}")
        }
        finishQuiet()
    }

    private fun finishQuiet() {
        try { finish() } catch (_: Throwable) {}
        try { @Suppress("DEPRECATION") overridePendingTransition(0, 0) } catch (_: Throwable) {}
    }
}