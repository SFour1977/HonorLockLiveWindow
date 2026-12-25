package com.doubao.honorlive

import java.io.File

/** 跨进程配置：设置 App 经 MediaStore 写 Download/HonorLockLive/stamp.txt，
 *  SystemUI 侧文件 IO 读（HonorShadeClock 同款已实证通道）。
 *  格式逐行（向后兼容旧 6 行格式）：
 *  0: enabled / 1: hideOriginal / 2: musicPriority / 3: shortcuts / 4: stamp / 5: disableFingerprintAvoidance
 *  6: liveWindowEnabled（锁屏沉浸实况窗：点按胶囊展开沉浸大卡）
 *  7: bracketStyle（0=胶囊左右两侧小括号，1=胶囊左下/右下圆弧角括号）
 *  8: immersiveNaviEnabled（锁屏沉浸导航：复用百度/高德 OPPO 实况导航客户端协议，锁屏全屏地图） */
object Config {
    val BASE_DIR = File("/sdcard/Download/HonorLockLive")
    val STAMP_FILE = File(BASE_DIR, "stamp.txt")
    const val REL_DIR = "Download/HonorLockLive"
    const val STAMP_NAME = "stamp.txt"
    const val ACTION_EXPORT_LOG_REQUEST = "com.doubao.honorlive.action.EXPORT_LOG_REQUEST"
    const val ACTION_RESTART_SYSTEMUI = "com.doubao.honorlive.action.RESTART_SYSTEMUI"
    const val LOG_BRIDGE_AUTHORITY = "com.doubao.honorlive.logbridge"

    data class Cfg(
        val enabled: Boolean = true,
        val hideOriginal: Boolean = true,
        val musicPriority: Boolean = true,
        val shortcuts: Boolean = true,
        val disableFingerprintAvoidance: Boolean = true,
        val liveWindowEnabled: Boolean = true,
        val bracketStyle: Int = 0,
        val immersiveNaviEnabled: Boolean = true,
    )

    fun format(c: Cfg, stamp: Long): String =
        "${if (c.enabled) 1 else 0}\n${if (c.hideOriginal) 1 else 0}\n" +
            "${if (c.musicPriority) 1 else 0}\n${if (c.shortcuts) 1 else 0}\n" +
            "$stamp\n${if (c.disableFingerprintAvoidance) 1 else 0}\n" +
            "${if (c.liveWindowEnabled) 1 else 0}\n" +
            "${c.bracketStyle.coerceIn(0, 1)}\n" +
            "${if (c.immersiveNaviEnabled) 1 else 0}\n"

    fun read(): Cfg {
        return try {
            val files = BASE_DIR.listFiles()?.filter {
                it.isFile && Regex("""stamp( \(\d+\))?\.txt""").matches(it.name)
            } ?: return Cfg()
            var best: Cfg? = null; var bestStamp = -1L
            for (f in files) {
                val lines = f.readText().split('\n').map { it.trim() }
                if (lines.size < 4) continue
                val s = lines.getOrNull(4)?.toLongOrNull() ?: 0L
                if (s >= bestStamp) {
                    bestStamp = s
                    best = Cfg(
                        enabled = lines[0] != "0",
                        hideOriginal = lines[1] != "0",
                        musicPriority = lines[2] != "0",
                        shortcuts = lines[3] != "0",
                        disableFingerprintAvoidance = lines.getOrNull(5) != "0",
                        liveWindowEnabled = lines.getOrNull(6) != "0",
                        bracketStyle = (lines.getOrNull(7)?.toIntOrNull() ?: 0).coerceIn(0, 1),
                        immersiveNaviEnabled = lines.getOrNull(8) != "0",
                    )
                }
            }
            best ?: Cfg()
        } catch (t: Throwable) { Cfg() }
    }
}