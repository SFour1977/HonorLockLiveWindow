package com.doubao.honorlive

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

private const val COOLAPK_URL = "https://www.coolapk.com/u/1876003"
private const val ACCENT_BLUE = 0xFF3F7AF7

private data class UiPalette(
    val dark: Boolean,
    val bgTop: Color,
    val bgBottom: Color,
    val card: Color,
    val cardBorder: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val section: Color,
    val divider: Color,
    val switchOff: Color,
    val rowIconBg: Color,
    val rowIconTint: Color,
    val tileBg: Color,
    val tileBorder: Color,
    val pillBg: Color,
    val pillBorder: Color,
    val infoValue: Color,
    val codeBg: Color,
    val navIconBg: Color,
    val deliveryIconBg: Color,
)

private fun paletteFor(dark: Boolean): UiPalette = if (dark) UiPalette(
    dark = true,
    bgTop = Color(0xFF111216),
    bgBottom = Color(0xFF0F1013),
    card = Color(0xFF1B1C20),
    cardBorder = Color(0x1FFFFFFF),
    textPrimary = Color(0xFFF2F3F5),
    textSecondary = Color(0xFF9AA0AA),
    textTertiary = Color(0xFF7B818D),
    section = Color(0xFF9AA0AA),
    divider = Color(0xFF2A2C31),
    switchOff = Color(0xFF3A3D45),
    rowIconBg = Color(0xFF25272D),
    rowIconTint = Color(0xFFB7C0CE),
    tileBg = Color(0xFF23252B),
    tileBorder = Color(0x14FFFFFF),
    pillBg = Color(0x22FFFFFF),
    pillBorder = Color(0x22FFFFFF),
    infoValue = Color(0xFFC8CDD5),
    codeBg = Color(0xFF23252B),
    navIconBg = Color(0xFF1E2B42),
    deliveryIconBg = Color(0xFF3A2A1C),
) else UiPalette(
    dark = false,
    bgTop = Color(0xFFF5F7FA),
    bgBottom = Color(0xFFF2F3F6),
    card = Color(0xFFFFFFFF),
    cardBorder = Color(0x0D111827),
    textPrimary = Color(0xFF15171C),
    textSecondary = Color(0xFF7B818D),
    textTertiary = Color(0xFF9AA1AC),
    section = Color(0xFF737A87),
    divider = Color(0xFFEEF0F4),
    switchOff = Color(0xFFDCE1E8),
    rowIconBg = Color(0xFFF2F5FA),
    rowIconTint = Color(0xFF5D6A7D),
    tileBg = Color(0xFFF6F8FB),
    tileBorder = Color(0x0A111827),
    pillBg = Color(0xC7FFFFFF),
    pillBorder = Color(0x10111827),
    infoValue = Color(0xFF3D4450),
    codeBg = Color(0xFFF5F7FA),
    navIconBg = Color(0xFFE8F0FF),
    deliveryIconBg = Color(0xFFFFF0E2),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

private fun writeStamp(context: Context, cfg: Config.Cfg) {
    val payload = Config.format(cfg, System.currentTimeMillis()).toByteArray()
    try {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, Config.STAMP_NAME)
            put(MediaStore.Downloads.RELATIVE_PATH, Config.REL_DIR)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        var uri: Uri? = null
        resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
            arrayOf(Config.STAMP_NAME, Config.REL_DIR + "/"), null
        )?.use { c ->
            if (c.moveToFirst()) {
                uri = Uri.withAppendedPath(collection, c.getLong(0).toString())
            }
        }
        if (uri == null) uri = resolver.insert(collection, values)
        if (uri != null) {
            resolver.openOutputStream(uri, "wt")?.use { out -> out.write(payload) }
            return
        }
    } catch (_: Throwable) {}
    // 回落直写（兼容已授存储权限场景）
    try {
        Config.BASE_DIR.mkdirs()
        Config.STAMP_FILE.writeBytes(payload)
    } catch (_: Throwable) {}
}

private fun openCoolapk(context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(COOLAPK_URL)))
    } catch (_: ActivityNotFoundException) {
    } catch (_: Throwable) {
    }
}

private fun Modifier.cardSurface(p: UiPalette, radius: Dp = 22.dp): Modifier {
    val shape = RoundedCornerShape(radius)
    return this.fillMaxWidth()
        .shadow(5.dp, shape)
        .clip(shape)
        .background(p.card)
        .border(1.dp, p.cardBorder, shape)
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val p = remember(dark) { paletteFor(dark) }
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", true)) }
    var hideOriginal by remember { mutableStateOf(prefs.getBoolean("hideOriginal", true)) }
    var musicPriority by remember { mutableStateOf(prefs.getBoolean("musicPriority", true)) }
    var disableFingerprintAvoidance by remember {
        mutableStateOf(prefs.getBoolean("disableFingerprintAvoidance", true))
    }
    var liveWindowEnabled by remember {
        mutableStateOf(prefs.getBoolean("liveWindowEnabled", true))
    }
    var bracketCorner by remember { mutableStateOf(prefs.getBoolean("bracketCorner", false)) }
    var immersiveNaviEnabled by remember {
        mutableStateOf(prefs.getBoolean("immersiveNaviEnabled", true))
    }

    fun save() {
        prefs.edit()
            .putBoolean("enabled", enabled)
            .putBoolean("hideOriginal", hideOriginal)
            .putBoolean("musicPriority", musicPriority)
            .putBoolean("disableFingerprintAvoidance", disableFingerprintAvoidance)
            .putBoolean("liveWindowEnabled", liveWindowEnabled)
            .putBoolean("bracketCorner", bracketCorner)
            .putBoolean("immersiveNaviEnabled", immersiveNaviEnabled)
            .apply()
        writeStamp(
            context,
            Config.Cfg(
                enabled = enabled,
                hideOriginal = hideOriginal,
                musicPriority = musicPriority,
                shortcuts = false,
                disableFingerprintAvoidance = disableFingerprintAvoidance,
                liveWindowEnabled = liveWindowEnabled,
                bracketStyle = if (bracketCorner) 1 else 0,
                immersiveNaviEnabled = immersiveNaviEnabled,
            )
        )
    }

    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(p.bgTop, p.bgBottom)))
            .systemBarsPadding()
    ) {
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp)
        ) {
            Spacer(Modifier.height(12.dp))
            PageHeader(p)

            Spacer(Modifier.height(14.dp))
            HeroCard(
                enabled = liveWindowEnabled,
                onToggle = { liveWindowEnabled = it; save() },
                p = p,
            )

            SectionLabel("锁屏岛", p)
            IslandCard(
                enabled = enabled,
                onEnabled = { enabled = it; save() },
                hideOriginal = hideOriginal,
                onHideOriginal = { hideOriginal = it; save() },
                musicPriority = musicPriority,
                onMusicPriority = { musicPriority = it; save() },
                disableFingerprintAvoidance = disableFingerprintAvoidance,
                onDisableFingerprintAvoidance = { disableFingerprintAvoidance = it; save() },
                immersiveNaviEnabled = immersiveNaviEnabled,
                onImmersiveNaviEnabled = { immersiveNaviEnabled = it; save() },
                p = p,
            )

            SectionLabel("维护", p, trailing = "作用域刷新")
            ScopeRefreshCard(p)

            SectionLabel("诊断", p, trailing = "排查问题")
            DiagnosticsCard(p)

            SectionLabel("关于", p)
            AboutCard(p)

            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun PageHeader(p: UiPalette) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "荣耀锁屏实况窗",
                fontSize = 25.sp,
                fontWeight = FontWeight.Bold,
                color = p.textPrimary,
            )
            Spacer(Modifier.height(4.dp))
            Text("锁屏沉浸实况 · 胶囊通知收纳", fontSize = 11.5.sp, color = p.textSecondary)
        }
        val pillShape = RoundedCornerShape(50)
        Text(
            "v${BuildConfig.VERSION_NAME}",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            color = p.textSecondary,
            modifier = Modifier
                .padding(top = 5.dp)
                .clip(pillShape)
                .background(p.pillBg)
                .border(1.dp, p.pillBorder, pillShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun SectionLabel(title: String, p: UiPalette, trailing: String? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 22.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = p.section,
            letterSpacing = 0.3.sp,
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            Text(trailing, fontSize = 10.5.sp, color = p.textTertiary)
        }
    }
}

@Composable
private fun AppSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, p: UiPalette) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = Color(ACCENT_BLUE),
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White,
            uncheckedTrackColor = p.switchOff,
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
private fun HeroCard(enabled: Boolean, onToggle: (Boolean) -> Unit, p: UiPalette) {
    Column(Modifier.cardSurface(p).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val iconShape = RoundedCornerShape(13.dp)
            Box(
                Modifier.size(46.dp)
                    .shadow(4.dp, iconShape)
                    .clip(iconShape)
                    .background(Brush.linearGradient(listOf(Color(0xFF1B1C20), Color(0xFF121316))))
            ) {
                Image(
                    painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                )
            }
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "锁屏沉浸实况窗",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textPrimary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (enabled) "已启用 · 实时刷新中" else "未启用",
                    fontSize = 11.sp,
                    color = p.textSecondary,
                )
            }
            AppSwitch(enabled, onToggle, p)
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "点按锁屏胶囊展开沉浸大卡，支持配送、音乐、荣耀动态实况与手电筒亮度调节；地图导航仅保留折叠态箭头与距离/路名指示。下滑收起，结束后自动还原胶囊。",
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = p.textSecondary,
        )
        Spacer(Modifier.height(12.dp))
        LivePreview()
    }
}

@Composable
private fun LivePreview() {
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.fillMaxWidth()
            .height(112.dp)
            .clip(shape)
            .background(Brush.linearGradient(listOf(Color(0xFF181A20), Color(0xFF222936))))
            .border(1.dp, Color(0x14FFFFFF), shape)
            .padding(horizontal = 9.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(0.85f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "胶囊态",
                fontSize = 8.5.sp,
                color = Color.White.copy(alpha = 0.55f),
                letterSpacing = 0.5.sp,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.height(28.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.13f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(5.dp).clip(CircleShape).background(Color(0xFFF2A35C))
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "美团外卖 · 配送中",
                    fontSize = 7.8.sp,
                    color = Color(0xFFEAF1FF),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Text(
            "›",
            fontSize = 14.sp,
            color = Color.White.copy(alpha = 0.24f),
            modifier = Modifier.padding(horizontal = 3.dp),
        )
        val cardShape = RoundedCornerShape(14.dp)
        Column(
            Modifier.weight(1.5f)
                .clip(cardShape)
                .background(
                    Brush.linearGradient(
                        listOf(Color.White.copy(alpha = 0.16f), Color.White.copy(alpha = 0.08f))
                    )
                )
                .border(1.dp, Color.White.copy(alpha = 0.16f), cardShape)
                .padding(9.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "美团外卖 · 沉浸实况",
                    fontSize = 8.sp,
                    color = Color(0xFFB8C8E4),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text("配送中", fontSize = 8.sp, color = Color(0xFFF3B178), maxLines = 1)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFE78A32)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painterResource(R.drawable.ic_delivery_demo),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        colorFilter = ColorFilter.tint(Color.White),
                    )
                }
                Spacer(Modifier.width(7.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "骑手正在配送中",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        "距您 1.2km · 约 8 分钟",
                        fontSize = 7.5.sp,
                        color = Color(0xFFAAB8D0),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(5.dp))
                    Box(
                        Modifier.fillMaxWidth().height(3.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                    ) {
                        Box(
                            Modifier.fillMaxWidth(0.66f).fillMaxHeight().clip(CircleShape)
                                .background(Color(0xFFF2A35C))
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScopeRefreshCard(p: UiPalette) {
    val context = LocalContext.current
    var restarting by remember { mutableStateOf(false) }
    fun requestRestart() {
        if (restarting) return
        restarting = true
        Toast.makeText(context, "正在重启系统界面，稍候自动恢复", Toast.LENGTH_SHORT).show()
        val appCtx = context.applicationContext
        Thread {
            val rootOk = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "kill -9 $(pidof com.android.systemui)"))
                try { p.inputStream.bufferedReader().use { it.readText() } } catch (_: Throwable) {}
                try { p.errorStream.bufferedReader().use { it.readText() } } catch (_: Throwable) {}
                if (!p.waitFor(2500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    try { p.destroy() } catch (_: Throwable) {}
                    false
                } else p.exitValue() == 0
            } catch (_: Throwable) { false }
            if (!rootOk) {
                try {
                    appCtx.sendBroadcast(Intent(Config.ACTION_RESTART_SYSTEMUI).setPackage("com.android.systemui"))
                } catch (_: Throwable) {}
            }
            Handler(Looper.getMainLooper()).post {
                if (!rootOk) {
                    try {
                        Toast.makeText(appCtx, "模块尚未载入时请授予 Root 权限以完成重启", Toast.LENGTH_LONG).show()
                    } catch (_: Throwable) {}
                }
                Handler(Looper.getMainLooper()).postDelayed({ restarting = false }, 1800L)
            }
        }.start()
    }
    Column(Modifier.cardSurface(p)) {
        IslandRow(
            iconRes = R.drawable.ic_restart_systemui,
            title = "重启系统界面",
            summary = "直接重启 SystemUI 刷新模块作用域，无需软重启",
            checked = restarting,
            onCheckedChange = { if (it) requestRestart() },
            p = p,
        )
    }
}

@Composable
private fun DiagnosticsCard(p: UiPalette) {
    val context = LocalContext.current
    val accent = Color(ACCENT_BLUE)
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    fun startExport() {
        if (busy) return
        busy = true
        status = null
        val appCtx = context.applicationContext
        Thread {
            val result = LogExporter.export(appCtx)
            Handler(Looper.getMainLooper()).post {
                busy = false
                status = result.message
                try {
                    Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {}
                if (result.ok) LogExporter.share(context, result)
            }
        }.apply {
            name = "HonorLiveLogExport"
            isDaemon = true
        }.start()
    }

    Column(Modifier.cardSurface(p)) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(enabled = !busy) { startExport() }
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(p.rowIconBg),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painterResource(R.drawable.ic_export_log),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    colorFilter = ColorFilter.tint(p.rowIconTint),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "导出日志",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textPrimary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (busy) "正在整理诊断日志…" else "保存日志快照到 Download/HonorLockLive 并分享",
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = p.textSecondary,
                )
            }
            Spacer(Modifier.width(8.dp))
            val pillShape = RoundedCornerShape(50)
            Text(
                if (busy) "导出中" else "导出",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = accent,
                modifier = Modifier
                    .clip(pillShape)
                    .background(accent.copy(alpha = 0.12f))
                    .border(1.dp, accent.copy(alpha = 0.22f), pillShape)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
        status?.let { text ->
            HorizontalDivider(color = p.divider)
            Text(
                text,
                fontSize = 10.sp,
                lineHeight = 15.sp,
                color = p.textSecondary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun IslandCard(
    enabled: Boolean,
    onEnabled: (Boolean) -> Unit,
    hideOriginal: Boolean,
    onHideOriginal: (Boolean) -> Unit,
    musicPriority: Boolean,
    onMusicPriority: (Boolean) -> Unit,
    disableFingerprintAvoidance: Boolean,
    onDisableFingerprintAvoidance: (Boolean) -> Unit,
    immersiveNaviEnabled: Boolean,
    onImmersiveNaviEnabled: (Boolean) -> Unit,
    p: UiPalette,
) {
    Column(Modifier.cardSurface(p)) {
        IslandRow(
            iconRes = R.drawable.ic_island,
            title = "启用锁屏岛",
            summary = "通知收纳到底部胶囊，左右滑动切换",
            checked = enabled,
            onCheckedChange = onEnabled,
            p = p,
        )
        HorizontalDivider(color = p.divider)
        IslandRow(
            iconRes = R.drawable.ic_hide_notif,
            title = "隐藏原锁屏通知列表",
            summary = "收起态仅显示锁屏岛，点按展开原通知",
            checked = hideOriginal,
            onCheckedChange = onHideOriginal,
            p = p,
        )
        HorizontalDivider(color = p.divider)
        IslandRow(
            iconRes = R.drawable.ic_music,
            title = "音乐优先占岛",
            summary = "音乐 > 实况 > 普通通知",
            checked = musicPriority,
            onCheckedChange = onMusicPriority,
            p = p,
        )
        HorizontalDivider(color = p.divider)
        IslandRow(
            iconRes = R.drawable.ic_fingerprint,
            title = "关闭锁屏指纹避让",
            summary = "解除通知与时钟的指纹避让，不影响解锁",
            checked = disableFingerprintAvoidance,
            onCheckedChange = onDisableFingerprintAvoidance,
            p = p,
        )
        HorizontalDivider(color = p.divider)
        IslandRow(
            iconRes = R.drawable.ic_delivery_demo,
            title = "锁屏沉浸导航",
            summary = "高德 / 百度导航时锁屏全屏地图（复用 OPPO 实况协议）",
            checked = immersiveNaviEnabled,
            onCheckedChange = onImmersiveNaviEnabled,
            p = p,
        )
    }
}

@Composable
private fun IslandRow(
    iconRes: Int,
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    p: UiPalette,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(p.rowIconBg),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(p.rowIconTint),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.textPrimary,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                summary,
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                color = p.textSecondary,
            )
        }
        Spacer(Modifier.width(8.dp))
        AppSwitch(checked, onCheckedChange, p)
    }
}

@Composable
private fun AboutCard(p: UiPalette) {
    val context = LocalContext.current
    Column(Modifier.cardSurface(p)) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { openCoolapk(context) }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painterResource(R.drawable.coolapk_avatar),
                contentDescription = "白水加糖注汽",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(50.dp)
                    .shadow(4.dp, CircleShape)
                    .clip(CircleShape)
                    .border(2.dp, p.card, CircleShape),
            )
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "白水加糖注汽",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textPrimary,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "酷安主页 · coolapk.com/u/1876003",
                    fontSize = 10.sp,
                    color = p.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Image(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(p.textTertiary),
            )
        }
        HorizontalDivider(color = p.divider)
        InfoRow("当前版本", "荣耀锁屏实况窗 v${BuildConfig.VERSION_NAME}", p)
        HorizontalDivider(color = p.divider)
        InfoRow("设计参考", "华为 Live View Kit", p)
        HorizontalDivider(color = p.divider)
        InfoRow("开源底座", "HonorLockIsland", p)
        Text(
            "诊断日志：Download/lockisland_probe.log · 导出文件保存到 Download/HonorLockLive",
            fontSize = 9.5.sp,
            lineHeight = 14.sp,
            color = p.textTertiary,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 14.dp),
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, p: UiPalette) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 11.5.sp, color = p.textSecondary)
        Spacer(Modifier.weight(1f))
        Text(
            value,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = p.infoValue,
            maxLines = 1,
        )
    }
}