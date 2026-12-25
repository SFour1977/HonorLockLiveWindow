package com.doubao.honorlive

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.service.notification.ZenPolicy
import android.view.View

/** 情景模式 / 免打扰展开卡可切换的三项系统免打扰策略 */
internal enum class DndToggle {
    ALARMS, REMINDERS, MEDIA
}

internal data class DndPolicyState(
    val alarms: Boolean,
    val reminders: Boolean,
    val media: Boolean,
    val master: Boolean,
    val rawCategories: Int,
    val ruleId: String,
    val source: String,
) {
    fun describe(): String =
        "$source($ruleId) master=$master alarms=$alarms reminders=$reminders media=$media cats=0x${Integer.toHexString(rawCategories)}"
}

/** v1.4.0 情景模式/免打扰：按当前激活的情景规则读写系统允许打扰策略
 *  - 手动免打扰（MANUAL_RULE）：读写 NotificationManager.Policy，并同步「允许打扰」总开关(state)
 *  - 睡眠/个人/工作/自定义等情景规则：读写对应 AutomaticZenRule 的 zenPolicy + interruptionFilter
 *  语义与系统设置页一致：三项全关 → 设置页「允许打扰」关闭；任意一项开启 → 总开关打开并同步对应项 */
internal object DndSupport {
    const val MANUAL_RULE = "MANUAL_RULE"
    private const val TAG_PREFIX = "zenmode_notification_tag_"

    private val REMINDER_MASK: Int =
        NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS or
            NotificationManager.Policy.PRIORITY_CATEGORY_EVENTS
    private val THREE_MASK: Int =
        NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS or
            NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS or
            NotificationManager.Policy.PRIORITY_CATEGORY_EVENTS or
            NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA

    fun ruleIdOf(tag: String?): String {
        val t = tag ?: return MANUAL_RULE
        if (t.startsWith(TAG_PREFIX)) {
            val id = t.substring(TAG_PREFIX.length)
            if (id.isNotEmpty()) return id
        }
        return MANUAL_RULE
    }

    fun read(ctx: Context, ruleId: String? = null): DndPolicyState? {
        return try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
            val rid = ruleId?.takeIf { it.isNotEmpty() } ?: MANUAL_RULE
            if (rid != MANUAL_RULE) {
                val rule = try { nm.getAutomaticZenRule(rid) } catch (_: Throwable) { null }
                val zp = rule?.zenPolicy
                if (rule != null && zp != null) {
                    val filter = try { rule.getInterruptionFilter() } catch (_: Throwable) {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    }
                    val master = filter != NotificationManager.INTERRUPTION_FILTER_NONE
                    return fromZenPolicy(zp, rid, "rule", master)
                }
                val consolidated = try { nm.consolidatedNotificationPolicy } catch (_: Throwable) { null }
                if (consolidated != null) {
                    val filter = try { nm.currentInterruptionFilter } catch (_: Throwable) {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    }
                    return fromPolicy(consolidated, rid, "consolidated", filter != NotificationManager.INTERRUPTION_FILTER_NONE)
                }
            }
            val p = try { nm.notificationPolicy } catch (_: Throwable) { null } ?: return null
            // 手动免打扰的「允许打扰」总开关由系统当前中断过滤器(manualRule.zenMode)决定：NONE=关闭，PRIORITY=开启
            val filter = try { nm.currentInterruptionFilter } catch (_: Throwable) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            }
            fromPolicy(p, rid, if (rid == MANUAL_RULE) "manual" else "global", filter != NotificationManager.INTERRUPTION_FILTER_NONE)
        } catch (_: Throwable) {
            null
        }
    }

    fun toggle(ctx: Context, ruleId: String?, which: DndToggle): DndPolicyState? {
        return try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return null
            val rid = ruleId?.takeIf { it.isNotEmpty() } ?: MANUAL_RULE
            if (rid != MANUAL_RULE) {
                val rule = try { nm.getAutomaticZenRule(rid) } catch (_: Throwable) { null }
                val zp = rule?.zenPolicy
                if (rule != null && zp != null) {
                    val filter = try { rule.getInterruptionFilter() } catch (_: Throwable) {
                        NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    }
                    val cur = fromZenPolicy(zp, rid, "rule", filter != NotificationManager.INTERRUPTION_FILTER_NONE)
                    var a = cur.alarms
                    var r = cur.reminders
                    var m = cur.media
                    when (which) {
                        DndToggle.ALARMS -> a = !a
                        DndToggle.REMINDERS -> r = !r
                        DndToggle.MEDIA -> m = !m
                    }
                    val anyOn = a || r || m
                    val b = copyBuilder(zp)
                    b.allowAlarms(a)
                    b.allowReminders(r)
                    b.allowEvents(r)
                    b.allowMedia(m)
                    rule.zenPolicy = b.build()
                    try {
                        rule.setInterruptionFilter(
                            if (anyOn) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            else NotificationManager.INTERRUPTION_FILTER_NONE
                        )
                    } catch (_: Throwable) {}
                    try { nm.updateAutomaticZenRule(rid, rule) } catch (_: Throwable) {}
                    return read(ctx, rid)
                }
            }
            val p = nm.notificationPolicy ?: return null
            val filter = try { nm.currentInterruptionFilter } catch (_: Throwable) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            }
            val cur = fromPolicy(p, rid, "manual", filter != NotificationManager.INTERRUPTION_FILTER_NONE)
            var a = cur.alarms
            var r = cur.reminders
            var m = cur.media
            when (which) {
                DndToggle.ALARMS -> a = !a
                DndToggle.REMINDERS -> r = !r
                DndToggle.MEDIA -> m = !m
            }
            val anyOn = a || r || m
            var cats = p.priorityCategories and THREE_MASK.inv()
            if (a) cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS
            if (r) cats = cats or REMINDER_MASK
            if (m) cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA
            val next = buildPolicy(p, cats)
            nm.setNotificationPolicy(next)
            // 三项全关 → 系统「允许打扰」总开关真实关闭；任一开启 → 打开并同步三类策略
            try {
                nm.setInterruptionFilter(
                    if (anyOn) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_NONE
                )
            } catch (t: Throwable) {
                LockIslandHook.diag("dnd: setInterruptionFilter failed ${t.javaClass.simpleName}: ${t.message}")
            }
            read(ctx, rid)
        } catch (_: Throwable) {
            null
        }
    }

    /** Android 17 设备 Policy 增加 state/allowSound/allowVibration 字段，用 8 参构造完整保留：
     *  (priorityCategories, priorityCallSenders, priorityMessageSenders, suppressedVisualEffects, state, priorityConversationSenders, allowSoundMask, allowVibrationMask)
     *  state=1 表示 hasPriorityChannels=true/allowPriorityChannels=true；是否允许由中断过滤器控制 */
    private fun buildPolicy(
        p: NotificationManager.Policy,
        newCats: Int,
    ): NotificationManager.Policy {
        return try {
            val ctor = NotificationManager.Policy::class.java.getConstructor(
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
            )
            ctor.newInstance(
                newCats,
                p.priorityCallSenders,
                p.priorityMessageSenders,
                p.suppressedVisualEffects,
                1,
                p.priorityConversationSenders,
                -1,
                -1,
            ) as NotificationManager.Policy
        } catch (t: Throwable) {
            LockIslandHook.diag("dnd: policy8 ctor failed ${t.javaClass.simpleName}: ${t.message}")
            NotificationManager.Policy(
                newCats,
                p.priorityCallSenders,
                p.priorityMessageSenders,
                p.priorityConversationSenders,
                p.suppressedVisualEffects,
            )
        }
    }

    private fun fromPolicy(
        p: NotificationManager.Policy,
        ruleId: String,
        source: String,
        master: Boolean,
    ): DndPolicyState {
        val cats = p.priorityCategories
        return DndPolicyState(
            alarms = master && (cats and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) != 0,
            reminders = master && (cats and REMINDER_MASK) != 0,
            media = master && (cats and NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA) != 0,
            master = master,
            rawCategories = cats,
            ruleId = ruleId,
            source = source,
        )
    }

    private fun fromZenPolicy(
        zp: ZenPolicy,
        ruleId: String,
        source: String,
        master: Boolean,
    ): DndPolicyState {
        val a = zp.priorityCategoryAlarms == ZenPolicy.STATE_ALLOW
        val r = zp.priorityCategoryReminders == ZenPolicy.STATE_ALLOW ||
            zp.priorityCategoryEvents == ZenPolicy.STATE_ALLOW
        val m = zp.priorityCategoryMedia == ZenPolicy.STATE_ALLOW
        var cats = 0
        if (zp.priorityCategoryReminders == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS
        }
        if (zp.priorityCategoryEvents == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_EVENTS
        }
        if (zp.priorityCategoryMessages == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_MESSAGES
        }
        if (zp.priorityCategoryCalls == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_CALLS
        }
        if (zp.priorityCategoryRepeatCallers == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_REPEAT_CALLERS
        }
        if (a) cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS
        if (m) cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA
        if (zp.priorityCategorySystem == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_SYSTEM
        }
        if (zp.priorityCategoryConversations == ZenPolicy.STATE_ALLOW) {
            cats = cats or NotificationManager.Policy.PRIORITY_CATEGORY_CONVERSATIONS
        }
        return DndPolicyState(
            alarms = master && a,
            reminders = master && r,
            media = master && m,
            master = master,
            rawCategories = cats,
            ruleId = ruleId,
            source = source,
        )
    }

    /** 复制原 ZenPolicy 全部字段再改三项，保留来电/短信/会话/视觉等其它规则项 */
    private fun copyBuilder(base: ZenPolicy): ZenPolicy.Builder {
        return try {
            val ctor = ZenPolicy.Builder::class.java.getConstructor(ZenPolicy::class.java)
            ctor.newInstance(base) as ZenPolicy.Builder
        } catch (_: Throwable) {
            val b = ZenPolicy.Builder()
            b.allowReminders(base.priorityCategoryReminders == ZenPolicy.STATE_ALLOW)
            b.allowEvents(base.priorityCategoryEvents == ZenPolicy.STATE_ALLOW)
            b.allowAlarms(base.priorityCategoryAlarms == ZenPolicy.STATE_ALLOW)
            b.allowMedia(base.priorityCategoryMedia == ZenPolicy.STATE_ALLOW)
            b.allowRepeatCallers(base.priorityCategoryRepeatCallers == ZenPolicy.STATE_ALLOW)
            b.allowSystem(base.priorityCategorySystem == ZenPolicy.STATE_ALLOW)
            b.allowPriorityChannels(base.priorityChannelsAllowed == ZenPolicy.STATE_ALLOW)
            b.allowCalls(base.priorityCallSenders)
            b.allowMessages(base.priorityMessageSenders)
            b.allowConversations(base.priorityConversationSenders)
            b.showFullScreenIntent(base.visualEffectFullScreenIntent == ZenPolicy.STATE_ALLOW)
            b.showLights(base.visualEffectLights == ZenPolicy.STATE_ALLOW)
            b.showPeeking(base.visualEffectPeek == ZenPolicy.STATE_ALLOW)
            b.showStatusBarIcons(base.visualEffectStatusBar == ZenPolicy.STATE_ALLOW)
            b.showBadges(base.visualEffectBadge == ZenPolicy.STATE_ALLOW)
            b.showInAmbientDisplay(base.visualEffectAmbient == ZenPolicy.STATE_ALLOW)
            b.showInNotificationList(base.visualEffectNotificationList == ZenPolicy.STATE_ALLOW)
            b
        }
    }

    /** 各情景徽章/胶囊强调色，对应系统情景模式列表配色 */
    fun badgeColors(scenario: String): Pair<Int, Int> {
        val t = scenario.trim()
        return when {
            t == "睡眠" -> Pair(Color.rgb(92, 202, 204), Color.rgb(62, 177, 187))
            t == "工作" -> Pair(Color.rgb(110, 150, 246), Color.rgb(82, 122, 230))
            t == "阅读" -> Pair(Color.rgb(131, 117, 227), Color.rgb(101, 87, 205))
            t == "个人" || t.startsWith("自定义") ->
                Pair(Color.rgb(159, 162, 188), Color.rgb(128, 131, 163))
            t == "驾车" -> Pair(Color.rgb(104, 148, 230), Color.rgb(78, 121, 210))
            t == "免打扰" -> Pair(Color.rgb(172, 173, 200), Color.rgb(140, 142, 176))
            else -> Pair(Color.rgb(158, 160, 194), Color.rgb(128, 130, 166))
        }
    }

    fun accentColor(scenario: String): Int = badgeColors(scenario).first

    /** 直接读取情景模式通知自带的小图标（月牙/床/公文包/人像/笑脸/书本等），白色上色后用于胶囊与展开卡徽章 */
    fun loadScenarioIcon(ctx: Context, notification: Notification?): Drawable? {
        val n = notification ?: return null
        return try {
            val d = n.smallIcon?.loadDrawable(ctx) ?: n.getLargeIcon()?.loadDrawable(ctx)
            d?.mutate()?.apply { setTint(Color.WHITE) }
        } catch (_: Throwable) {
            null
        }
    }

    /** 「关闭免打扰」兜底：把系统中断过滤器直接恢复为全部通知（原生「关闭」动作缺失时使用） */
    fun disableDnd(ctx: Context): Boolean {
        return try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/** 免打扰官方同款淡紫灰月牙图标（用于展开卡徽章与折叠胶囊图标） */
internal class DndMoonGlyphDrawable(private var tint: Int = Color.WHITE) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.FILL
    }

    fun setTintColor(color: Int) {
        tint = color
        paint.color = color
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val path = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addCircle(cx - s * 0.025f, cy + s * 0.015f, s * 0.305f, Path.Direction.CW)
        }
        val cut = Path().apply {
            addCircle(cx + s * 0.115f, cy - s * 0.085f, s * 0.265f, Path.Direction.CW)
        }
        try {
            path.op(cut, Path.Op.DIFFERENCE)
        } catch (_: Throwable) {
            // 极老平台兜底：即使 Path.op 不可用也保留基础圆形反馈
        }
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 展开卡内的紧凑蓝色系统开关（纯绘制，点击由整行 View 接管，避免锁屏内独立触摸目标冲突） */
internal class DndSwitchView(ctx: Context) : View(ctx) {
    private var checked = false
    private var dark = false
    private val density = resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(34, 0, 0, 0)
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setState(on: Boolean, darkTheme: Boolean) {
        if (checked == on && dark == darkTheme) return
        checked = on
        dark = darkTheme
        invalidate()
    }

    fun setDarkTheme(darkTheme: Boolean) {
        if (dark == darkTheme) return
        dark = darkTheme
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h * 0.5f
        val stroke = 0.9f * density
        if (checked) {
            trackPaint.color = Color.rgb(61, 119, 247)
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        } else {
            trackPaint.color = if (dark) Color.argb(38, 0, 0, 0) else Color.argb(48, 255, 255, 255)
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            strokePaint.color = if (dark) Color.argb(56, 0, 0, 0) else Color.argb(78, 255, 255, 255)
            strokePaint.strokeWidth = stroke
            canvas.drawRoundRect(stroke * 0.5f, stroke * 0.5f, w - stroke * 0.5f, h - stroke * 0.5f, r, r, strokePaint)
        }
        val thumbR = r - 2.1f * density
        val cx = if (checked) w - r else r
        val cy = r
        canvas.drawCircle(cx, cy + 0.6f * density, thumbR, thumbShadowPaint)
        canvas.drawCircle(cx, cy, thumbR, thumbPaint)
    }
}