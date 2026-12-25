package com.doubao.honorlive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * 外部实况入口（对应华为 Live View Kit 主进程侧 liveViewManager 的 create/update/stop）：
 *   adb shell am broadcast -a com.doubao.honorlive.action.PUSH --es json '{"type":"nav",...}'
 *   adb shell am broadcast -a com.doubao.honorlive.action.PUSH --es type nav --es instruction "800米后右转" ...
 *   adb shell am broadcast -a com.doubao.honorlive.action.STOP
 * 收到后写入 Download/HonorLockLive/feed.json；SystemUI 侧每 400ms 轮询读取，ttlMs 过期即自动收起。
 */
class LiveFeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext
        var payload: String? = null
        when (action) {
            LiveFeed.ACTION_STOP -> payload = LiveFeed.expiredJson()
            LiveFeed.ACTION_PUSH -> payload = intent.getStringExtra("json")?.takeIf { it.isNotBlank() } ?: buildFromExtras(intent)
        }
        val json = payload ?: return
        val pending = goAsync()
        Thread {
            try {
                // 合法 JSON 直接写入；无法解析的字符串视为停止指令
                val valid = try { JSONObject(json); true } catch (_: Throwable) { false }
                LiveFeed.writeFromApp(app, if (valid) json else LiveFeed.expiredJson())
            } catch (t: Throwable) {
                liveLog("live: receiver failed: ${t.message}")
            } finally {
                try { pending.finish() } catch (_: Throwable) {}
            }
        }.start()
    }

    private fun buildFromExtras(intent: Intent): String {
        val o = JSONObject()
        fun putStr(key: String, jsonKey: String = key) {
            val v = intent.getStringExtra(key)
            if (!v.isNullOrBlank()) o.put(jsonKey, v)
        }
        putStr("id")
        putStr("type")
        putStr("pkg")
        putStr("appName")
        putStr("title")
        putStr("subtitle")
        putStr("badge")
        putStr("instruction")
        putStr("road")
        putStr("arrow")
        putStr("remainDistance")
        putStr("remainTime")
        putStr("eta")
        putStr("speed")
        putStr("accent")
        intent.getStringArrayListExtra("lines")?.let { o.put("lines", JSONArray(it)) }
        intent.getStringArrayListExtra("lanes")?.let { o.put("lanes", JSONArray(it)) }
        intent.getStringArrayListExtra("steps")?.let { o.put("steps", JSONArray(it)) }
        if (intent.hasExtra("stepIndex")) o.put("stepIndex", intent.getIntExtra("stepIndex", -1))
        if (intent.hasExtra("progress")) o.put("progress", intent.getIntExtra("progress", -1))
        if (intent.hasExtra("activeLane")) o.put("activeLane", intent.getIntExtra("activeLane", -1))
        if (intent.hasExtra("carProgress")) o.put("carProgress", intent.getFloatExtra("carProgress", -1f).toDouble())
        if (!o.has("timestamp")) o.put("timestamp", System.currentTimeMillis())
        o.put("ttlMs", if (intent.hasExtra("ttlMs")) intent.getLongExtra("ttlMs", 30000L) else 30000L)
        return o.toString()
    }
}