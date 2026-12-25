package com.doubao.honorlive

/**
 * v1.7.0 Rust 核心特别版 JNI 入口。
 *
 * - libhonorlive_core.so 随 APK 的 lib/arm64-v8a 打包；
 * - 任何加载/调用失败都静默降级回 Kotlin 原实现，不影响功能与稳定性；
 * - 只在 SystemUI 进程内高频纯逻辑路径上调用，避免跨进程开销。
 */
internal object RustCore {
    private val loaded: Boolean = try {
        System.loadLibrary("honorlive_core")
        true
    } catch (t: Throwable) {
        false
    }

    val available: Boolean get() = loaded

    private var cachedVersion: String? = null

    val version: String
        get() {
            if (!loaded) return "none"
            cachedVersion?.let { return it }
            val v = try { nativeVersion() ?: "unknown" } catch (_: Throwable) { "unknown" }
            cachedVersion = v
            return v
        }

    @JvmStatic
    private external fun nativeVersion(): String?

    @JvmStatic
    private external fun nativeNavParse(
        title: String,
        appName: String,
        rawParts: String,
        fallbackSubtitle: String,
    ): String?

    @JvmStatic
    private external fun nativeLooksLikeNavTexts(rawParts: String): Boolean

    @JvmStatic
    private external fun nativeReadActiveFeed(dir: String, now: Long): String?

    /** 导出给 LockIslandHook 的安全包装，异常一律返回 null 交由 Kotlin 兜底。 */
    fun navParse(title: String, appName: String, rawParts: List<String>, fallbackSubtitle: String): NavCollapsedInfo? {
        if (!loaded) return null
        return try {
            val out = nativeNavParse(title, appName, rawParts.joinToString("\u001F"), fallbackSubtitle) ?: return null
            val idx = out.indexOf('\u001F')
            if (idx < 0) null else NavCollapsedInfo(out.substring(0, idx), out.substring(idx + 1))
        } catch (_: Throwable) {
            null
        }
    }

    fun looksLikeNavTexts(rawParts: List<String>): Boolean? {
        if (!loaded) return null
        return try {
            nativeLooksLikeNavTexts(rawParts.joinToString("\u001F"))
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 返回 null 表示 Rust 侧不可用/异常，调用方回退 Kotlin；
     * 返回 "" 表示当前没有有效实况；
     * 返回非空 JSON 表示命中的实况 feed。
     */
    fun readActiveFeed(dir: String, now: Long): String? {
        if (!loaded) return null
        return try {
            nativeReadActiveFeed(dir, now)
        } catch (_: Throwable) {
            null
        }
    }
}
