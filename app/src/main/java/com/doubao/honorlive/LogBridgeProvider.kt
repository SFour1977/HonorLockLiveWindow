package com.doubao.honorlive

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * SystemUI 钩子进程 → 模块 App 的日志快照桥。
 * 仅接受系统 UID / SystemUI 包 UID 的调用，避免第三方应用读取诊断日志。
 */
class LogBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun isTrustedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return true
        val ctx = context ?: return false
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.contains("com.android.systemui") == true
        } catch (_: Throwable) {
            false
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "deliverLog") {
            if (!isTrustedCaller()) {
                return Bundle().apply {
                    putBoolean("ok", false)
                    putString("error", "permission denied")
                }
            }
            val text = extras?.getString("text") ?: ""
            val at = extras?.getLong("at") ?: System.currentTimeMillis()
            if (text.isNotBlank()) LogExportBus.deliver(text, at)
            return Bundle().apply { putBoolean("ok", text.isNotBlank()) }
        }
        return super.call(method, arg, extras)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}