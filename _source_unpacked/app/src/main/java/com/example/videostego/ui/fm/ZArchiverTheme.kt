package com.example.videostego.ui.fm

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 文件管理主题引擎（扩展版）
 * 0 黑色 · 1 白色 · 2 黑白 · 3 Amoled · 4 自动 · 5 电子墨水
 * 6 午夜蓝 · 7 OLED 紫 · 8 森绿 · 9 暖砂 · 10 高对比浅色 · 11 石墨灰
 * 含工具栏/文件夹色、FAB、曲面屏水平安全边距与对比度保障。
 */
internal data class ZArchiverPalette(
    val id: Int,
    val name: String,
    val isDark: Boolean,
    val toolbar: Int,
    val toolbarAlt: Int,
    val canvas: Int,
    val surface: Int,
    val surfaceRaised: Int,
    val ink: Int,
    val muted: Int,
    val accent: Int,
    val accentSoft: Int,
    val onAccent: Int,
    val divider: Int,
    val danger: Int,
    val badgeArchive: Int,
    val badgeStego: Int,
    val tabActiveBg: Int,
    val tabInactiveBg: Int,
    val folderColor: Int,
    val toolbarOnColor: Int,
    val isGlass: Boolean = false
)

internal object ZArchiverTheme {
    private const val PREF_NAME = "file_manager"
    private const val KEY_THEME = "fm_theme_id"
    private const val KEY_TOOLBAR_COLOR = "fm_toolbar_color_idx"
    private const val KEY_FOLDER_COLOR = "fm_folder_color_idx"
    const val KEY_FAB_ENABLED = "fm_fab_enabled"
    const val KEY_FAB_TRANSLUCENT = "fm_fab_translucent"
    const val KEY_ICON_STYLE = "fm_icon_style"
    /** 0=自动(曲面略加宽) 1=标准 2=加宽(曲面/挖孔) 3=最宽 */
    const val KEY_EDGE_PADDING = "fm_edge_padding_mode"

    // Stable internal IDs preserve existing saved preferences; retired themes are hidden from pickers.
    val SELECTABLE_THEME_IDS = intArrayOf(0, 1, 4, 6, 8, 9, 12, 14, 15, 16)

    val THEME_NAMES = arrayOf(
        "黑色", "白色", "黑白", "Amoled", "自动 白天/夜晚", "电子墨水",
        "午夜蓝", "OLED 紫", "森绿", "暖砂", "高对比浅色", "石墨灰", "自适应毛玻璃",
        "石墨专业黑", "午夜海军蓝", "云雾暖白", "翡翠曜石"
    )

    val COLOR_OPTIONS: List<Pair<String, Int>> = listOf(
        "动态色彩" to 0xFF0F766E.toInt(),
        "Pink" to 0xFFE91E63.toInt(),
        "Purple" to 0xFF9C27B0.toInt(),
        "Deep Purple" to 0xFF673AB7.toInt(),
        "Indigo" to 0xFF3F51B5.toInt(),
        "Blue" to 0xFF2196F3.toInt(),
        "Light Blue" to 0xFF03A9F4.toInt(),
        "Cyan" to 0xFF00BCD4.toInt(),
        "Teal" to 0xFF009688.toInt(),
        "Green" to 0xFF4CAF50.toInt(),
        "Light Green" to 0xFF8BC34A.toInt(),
        "Lime" to 0xFFCDDC39.toInt(),
        "Yellow" to 0xFFFFC107.toInt(),
        "Orange" to 0xFFFF9800.toInt(),
        "Deep Orange" to 0xFFFF5722.toInt(),
        "Rose" to 0xFFE11D48.toInt()
    )

    val ICON_STYLES = arrayOf("经典", "Flat", "Flat 2")
    val EDGE_PADDING_NAMES = arrayOf("自动（推荐）", "标准", "加宽（曲面屏）", "最宽")

    fun currentId(context: Context): Int {
        val stored = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_THEME, 4).coerceIn(0, THEME_NAMES.lastIndex)
        if (stored in SELECTABLE_THEME_IDS) return stored
        return when (stored) { 2, 3, 5, 7, 11, 13 -> 0; 10 -> 1; else -> 4 }
    }

    fun saveTheme(context: Context, id: Int) {
        val safeId = id.takeIf { it in SELECTABLE_THEME_IDS } ?: 4
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_THEME, safeId).apply()
    }

    fun toolbarColorIdx(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_TOOLBAR_COLOR, 0)
            .coerceIn(0, COLOR_OPTIONS.lastIndex)

    fun saveToolbarColorIdx(context: Context, idx: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_TOOLBAR_COLOR, idx.coerceIn(0, COLOR_OPTIONS.lastIndex)).apply()
    }

    fun folderColorIdx(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_FOLDER_COLOR, 0)
            .coerceIn(0, COLOR_OPTIONS.lastIndex)

    fun saveFolderColorIdx(context: Context, idx: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_FOLDER_COLOR, idx.coerceIn(0, COLOR_OPTIONS.lastIndex)).apply()
    }

    fun isFabEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FAB_ENABLED, true)

    fun isFabTranslucent(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FAB_TRANSLUCENT, false)

    fun iconStyleIdx(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_ICON_STYLE, 2).coerceIn(0, ICON_STYLES.lastIndex)

    fun edgePaddingMode(context: Context): Int =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getInt(KEY_EDGE_PADDING, 0).coerceIn(0, EDGE_PADDING_NAMES.lastIndex)

    fun saveEdgePaddingMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_EDGE_PADDING, mode.coerceIn(0, EDGE_PADDING_NAMES.lastIndex)).apply()
    }

    /**
     * 水平安全边距（dp）：缓解曲面屏/挖孔侧缘裁切与误触。
     * 自动模式根据宽高比粗判：超长屏/折叠外屏略加宽。
     */
    fun horizontalEdgePaddingDp(context: Context): Int {
        val mode = edgePaddingMode(context)
        val metrics = context.resources.displayMetrics
        val widthDp = metrics.widthPixels / metrics.density
        val heightDp = metrics.heightPixels / metrics.density
        val aspect = max(widthDp, heightDp) / min(widthDp, heightDp).coerceAtLeast(1f)
        val looksCurvedOrTall = aspect >= 2.05f || widthDp >= 400f
        return when (mode) {
            1 -> 0
            2 -> 14
            3 -> 22
            else -> if (looksCurvedOrTall) 12 else 6
        }
    }

    fun applyHorizontalEdgePadding(view: View, context: Context) {
        val extra = (horizontalEdgePaddingDp(context) * context.resources.displayMetrics.density + 0.5f).toInt()
        if (extra <= 0) return
        view.setPadding(
            view.paddingLeft + extra,
            view.paddingTop,
            view.paddingRight + extra,
            view.paddingBottom
        )
    }

    fun current(context: Context): ZArchiverPalette {
        val id = currentId(context)
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val effectiveDark = when (id) {
            0, 2, 3, 6, 7, 8, 11, 13, 14, 16 -> true
            1, 5, 9, 10, 15 -> false
            else -> systemDark // 4 自动
        }
        val tbChoice = COLOR_OPTIONS[toolbarColorIdx(context)].second
        val fChoice = COLOR_OPTIONS[folderColorIdx(context)].second
        val accent = if (toolbarColorIdx(context) == 0) {
            when (id) {
                6 -> 0xFF60A5FA.toInt()
                7 -> 0xFFC084FC.toInt()
                8 -> 0xFF34D399.toInt()
                9 -> 0xFFD97706.toInt()
                10 -> 0xFF1D4ED8.toInt()
                11 -> 0xFF94A3B8.toInt()
                13 -> 0xFF8EA3B8.toInt()
                14 -> 0xFF7DD3FC.toInt()
                15 -> 0xFFB7794A.toInt()
                16 -> 0xFF34D399.toInt()
                else -> if (effectiveDark) 0xFF9EAFE8.toInt() else 0xFF667DB8.toInt()
            }
        } else tbChoice

        val toolbarBg = when (id) {
            2, 3 -> 0xFF000000.toInt()
            5 -> Color.WHITE
            6 -> 0xFF0B1220.toInt()
            7 -> 0xFF0F0A1A.toInt()
            8 -> 0xFF0B1A14.toInt()
            9 -> 0xFFF5E6D3.toInt()
            10 -> 0xFFFFFFFF.toInt()
            11, 13 -> 0xFF171B20.toInt()
            14 -> 0xFF0B1628.toInt()
            15 -> 0xFFF4EEE5.toInt()
            16 -> 0xFF071A14.toInt()
            else -> if (toolbarColorIdx(context) == 0) {
                if (effectiveDark) 0xFF252A40.toInt() else 0xFFE1E2F8.toInt()
            } else tbChoice
        }
        val toolbarOn = ensureReadableOn(if (id == 5 || id == 9 || id == 10 || isLightColor(toolbarBg)) 0xFF111827.toInt() else Color.WHITE, toolbarBg)
        val accentSoft = (accent and 0x00FFFFFF) or 0x2E000000
        val toolbarAlt = if (effectiveDark) blend(toolbarBg, Color.WHITE, 0.14f) else blend(toolbarBg, Color.BLACK, 0.12f)

        val base = when {
            id == 5 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = Color.WHITE, toolbarAlt = 0xFFEEEEEE.toInt(),
                canvas = Color.WHITE, surface = Color.WHITE, surfaceRaised = 0xFFF2F2F2.toInt(),
                ink = Color.BLACK, muted = 0xFF444444.toInt(),
                accent = Color.BLACK, accentSoft = 0x22000000, onAccent = Color.WHITE,
                divider = 0xFFCCCCCC.toInt(), danger = 0xFF333333.toInt(),
                badgeArchive = 0xFF333333.toInt(), badgeStego = 0xFF111111.toInt(),
                tabActiveBg = 0xFFE5E5E5.toInt(), tabInactiveBg = 0xFFF8F8F8.toInt(),
                folderColor = Color.BLACK, toolbarOnColor = Color.BLACK
            )
            id == 1 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = Color.WHITE, toolbarAlt = 0xFFF1F2F4.toInt(),
                canvas = Color.WHITE, surface = Color.WHITE, surfaceRaised = 0xFFF5F6F7.toInt(),
                ink = 0xFF111827.toInt(), muted = 0xFF4B5563.toInt(),
                accent = accent, accentSoft = 0x22111827, onAccent = Color.WHITE,
                divider = 0xFFD1D5DB.toInt(), danger = 0xFFB91C1C.toInt(),
                badgeArchive = 0xFF92400E.toInt(), badgeStego = 0xFF5B21B6.toInt(),
                tabActiveBg = 0xFFE5E7EB.toInt(), tabInactiveBg = 0xFFF9FAFB.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = 0xFF111827.toInt()
            )
            id == 3 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = toolbarAlt,
                canvas = Color.BLACK, surface = 0xFF0A0A0C.toInt(), surfaceRaised = 0xFF18181B.toInt(),
                ink = 0xFFF4F4F5.toInt(), muted = 0xFFA1A1AA.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = Color.WHITE,
                divider = 0xFF27272A.toInt(), danger = 0xFFF87171.toInt(),
                badgeArchive = 0xFFFBBF24.toInt(), badgeStego = 0xFFA78BFA.toInt(),
                tabActiveBg = toolbarAlt, tabInactiveBg = 0xFF0D0D0F.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 6 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF152238.toInt(),
                canvas = 0xFF0A101C.toInt(), surface = 0xFF111827.toInt(), surfaceRaised = 0xFF1E293B.toInt(),
                ink = 0xFFE2E8F0.toInt(), muted = 0xFF94A3B8.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = 0xFF0B1220.toInt(),
                divider = 0xFF1E293B.toInt(), danger = 0xFFF87171.toInt(),
                badgeArchive = 0xFFFBBF24.toInt(), badgeStego = 0xFF818CF8.toInt(),
                tabActiveBg = 0xFF1E3A5F.toInt(), tabInactiveBg = 0xFF0F172A.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 7 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF1A1028.toInt(),
                canvas = 0xFF09060F.toInt(), surface = 0xFF120B1C.toInt(), surfaceRaised = 0xFF1F1430.toInt(),
                ink = 0xFFF3E8FF.toInt(), muted = 0xFFC4B5FD.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = 0xFF1A0B2E.toInt(),
                divider = 0xFF2E1A47.toInt(), danger = 0xFFFB7185.toInt(),
                badgeArchive = 0xFFFBBF24.toInt(), badgeStego = 0xFFE879F9.toInt(),
                tabActiveBg = 0xFF2E1065.toInt(), tabInactiveBg = 0xFF0F0A1A.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 8 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF123028.toInt(),
                canvas = 0xFF07140F.toInt(), surface = 0xFF0D1F18.toInt(), surfaceRaised = 0xFF16352A.toInt(),
                ink = 0xFFECFDF5.toInt(), muted = 0xFF6EE7B7.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = 0xFF052E1C.toInt(),
                divider = 0xFF14532D.toInt(), danger = 0xFFF87171.toInt(),
                badgeArchive = 0xFFFBBF24.toInt(), badgeStego = 0xFF34D399.toInt(),
                tabActiveBg = 0xFF14532D.toInt(), tabInactiveBg = 0xFF0A1F16.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 9 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = toolbarBg, toolbarAlt = 0xFFEAD9C4.toInt(),
                canvas = 0xFFFAF6F1.toInt(), surface = 0xFFFFFBF7.toInt(), surfaceRaised = 0xFFF0E6DA.toInt(),
                ink = 0xFF3B2F2F.toInt(), muted = 0xFF7C6A58.toInt(),
                accent = accent, accentSoft = 0x33D97706, onAccent = Color.WHITE,
                divider = 0xFFE7D5C0.toInt(), danger = 0xFFB91C1C.toInt(),
                badgeArchive = 0xFFB45309.toInt(), badgeStego = 0xFF7C3AED.toInt(),
                tabActiveBg = 0xFFE7D5C0.toInt(), tabInactiveBg = 0xFFF5EDE3.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 10 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = Color.WHITE, toolbarAlt = 0xFFF3F4F6.toInt(),
                canvas = 0xFFFFFFFF.toInt(), surface = 0xFFFFFFFF.toInt(), surfaceRaised = 0xFFF3F4F6.toInt(),
                ink = 0xFF000000.toInt(), muted = 0xFF374151.toInt(),
                accent = accent, accentSoft = 0x331D4ED8, onAccent = Color.WHITE,
                divider = 0xFF111827.toInt(), danger = 0xFFB91C1C.toInt(),
                badgeArchive = 0xFF92400E.toInt(), badgeStego = 0xFF5B21B6.toInt(),
                tabActiveBg = 0xFFE5E7EB.toInt(), tabInactiveBg = 0xFFF9FAFB.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = 0xFF000000.toInt()
            )
            id == 11 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF2A2F36.toInt(),
                canvas = 0xFF12151A.toInt(), surface = 0xFF1A1F26.toInt(), surfaceRaised = 0xFF262C35.toInt(),
                ink = 0xFFE5E7EB.toInt(), muted = 0xFF9CA3AF.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = 0xFF0F1216.toInt(),
                divider = 0xFF374151.toInt(), danger = 0xFFF87171.toInt(),
                badgeArchive = 0xFFFBBF24.toInt(), badgeStego = 0xFFA78BFA.toInt(),
                tabActiveBg = 0xFF2A2F36.toInt(), tabInactiveBg = 0xFF161A20.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            id == 13 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF242B34.toInt(),
                canvas = 0xFF101419.toInt(), surface = 0xFF181F26.toInt(), surfaceRaised = 0xFF252E38.toInt(),
                ink = 0xFFF1F5F9.toInt(), muted = 0xFFB0BEC9.toInt(), accent = accent,
                accentSoft = 0x338EA3B8, onAccent = 0xFF101820.toInt(), divider = 0xFF35414D.toInt(),
                danger = 0xFFFF7373.toInt(), badgeArchive = 0xFFF4C46A.toInt(), badgeStego = 0xFF9B8AFB.toInt(),
                tabActiveBg = 0xFF303B47.toInt(), tabInactiveBg = 0xFF1B222A.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice, toolbarOnColor = toolbarOn
            )
            id == 14 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF172B46.toInt(),
                canvas = 0xFF081321.toInt(), surface = 0xFF102038.toInt(), surfaceRaised = 0xFF1B3150.toInt(),
                ink = 0xFFF0F7FF.toInt(), muted = 0xFFB5C9E2.toInt(), accent = accent,
                accentSoft = 0x337DD3FC, onAccent = 0xFF061525.toInt(), divider = 0xFF294362.toInt(),
                danger = 0xFFFF7777.toInt(), badgeArchive = 0xFFF4C46A.toInt(), badgeStego = 0xFF9B8AFB.toInt(),
                tabActiveBg = 0xFF24466C.toInt(), tabInactiveBg = 0xFF102038.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice, toolbarOnColor = toolbarOn
            )
            id == 15 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = toolbarBg, toolbarAlt = 0xFFE8DED1.toInt(),
                canvas = 0xFFFAF7F1.toInt(), surface = 0xFFFFFCF7.toInt(), surfaceRaised = 0xFFF0E8DC.toInt(),
                ink = 0xFF29251F.toInt(), muted = 0xFF62594F.toInt(), accent = accent,
                accentSoft = 0x33B7794A, onAccent = Color.WHITE, divider = 0xFFE0D5C7.toInt(),
                danger = 0xFFB42318.toInt(), badgeArchive = 0xFF9A5B19.toInt(), badgeStego = 0xFF6D4BC3.toInt(),
                tabActiveBg = 0xFFE9DFD2.toInt(), tabInactiveBg = 0xFFF6F0E7.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice, toolbarOnColor = 0xFF29251F.toInt()
            )
            id == 16 -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = 0xFF12372B.toInt(),
                canvas = 0xFF06140F.toInt(), surface = 0xFF0C2118.toInt(), surfaceRaised = 0xFF153629.toInt(),
                ink = 0xFFE9FFF4.toInt(), muted = 0xFFA7D9BF.toInt(), accent = accent,
                accentSoft = 0x3334D399, onAccent = 0xFF052016.toInt(), divider = 0xFF20513C.toInt(),
                danger = 0xFFFF7777.toInt(), badgeArchive = 0xFFE8C46A.toInt(), badgeStego = 0xFFB39AFB.toInt(),
                tabActiveBg = 0xFF1A4A36.toInt(), tabInactiveBg = 0xFF0C2118.toInt(),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice, toolbarOnColor = toolbarOn
            )
            effectiveDark -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = true,
                toolbar = toolbarBg, toolbarAlt = toolbarAlt,
                canvas = if (id == 2) Color.BLACK else 0xFF121618.toInt(),
                surface = if (id == 2) 0xFF111111.toInt() else 0xFF1B2124.toInt(),
                surfaceRaised = if (id == 2) 0xFF222222.toInt() else 0xFF263036.toInt(),
                ink = 0xFFEDF2F4.toInt(), muted = 0xFF9FB0B8.toInt(),
                accent = if (id == 2) Color.WHITE else accent,
                accentSoft = if (id == 2) 0x33FFFFFF else accentSoft,
                onAccent = if (id == 2) Color.BLACK else Color.WHITE,
                divider = if (id == 2) 0xFF333333.toInt() else 0xFF2C363C.toInt(),
                danger = 0xFFEF4444.toInt(), badgeArchive = 0xFFF59E0B.toInt(), badgeStego = 0xFF8B5CF6.toInt(),
                tabActiveBg = toolbarAlt, tabInactiveBg = 0xFF162024.toInt(),
                folderColor = if (id == 2) Color.WHITE else if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
            else -> ZArchiverPalette(
                id = id, name = THEME_NAMES[id], isDark = false,
                toolbar = toolbarBg, toolbarAlt = toolbarAlt,
                canvas = 0xFFF4F3F8.toInt(), surface = Color.WHITE, surfaceRaised = 0xFFECEBF3.toInt(),
                ink = 0xFF111218.toInt(), muted = 0xFF555761.toInt(),
                accent = accent, accentSoft = accentSoft, onAccent = Color.WHITE,
                divider = 0xFFE5E4EB.toInt(), danger = 0xFFDC2626.toInt(),
                badgeArchive = 0xFFD97706.toInt(), badgeStego = 0xFF6D28D9.toInt(),
                tabActiveBg = toolbarAlt, tabInactiveBg = blend(toolbarBg, Color.WHITE, 0.15f),
                folderColor = if (folderColorIdx(context) == 0) accent else fChoice,
                toolbarOnColor = toolbarOn
            )
        }
        return enforceContrast(if (id == 12) base.copy(isGlass = true) else base)
    }

    /** 保证正文/次要文字在画布上的对比度，避免主题导致“看不见字”。 */
    private fun enforceContrast(p: ZArchiverPalette): ZArchiverPalette {
        val ink = ensureReadableOn(p.ink, p.canvas)
        val muted = ensureReadableOn(p.muted, p.canvas, preferMuted = true)
        val onAccent = ensureReadableOn(p.onAccent, p.accent)
        val toolbarOn = ensureReadableOn(p.toolbarOnColor, p.toolbar)
        // White/very-light palettes must never inherit white body text from a previous theme.
        return p.copy(ink = ink, muted = muted, onAccent = onAccent, toolbarOnColor = toolbarOn,
            surface = p.surface, surfaceRaised = p.surfaceRaised,
            tabActiveBg = p.tabActiveBg, tabInactiveBg = p.tabInactiveBg)
    }

    fun relativeLuminance(color: Int): Double {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val r = channel(Color.red(color))
        val g = channel(Color.green(color))
        val b = channel(Color.blue(color))
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrastRatio(a: Int, b: Int): Double {
        val l1 = relativeLuminance(a)
        val l2 = relativeLuminance(b)
        val light = max(l1, l2)
        val dark = min(l1, l2)
        return (light + 0.05) / (dark + 0.05)
    }

    fun isLightColor(color: Int): Boolean = relativeLuminance(color) > 0.55

    /** 若对比不足，自动改用黑/白以保证可读。 */
    fun ensureReadableOn(foreground: Int, background: Int, preferMuted: Boolean = false): Int {
        val ratio = contrastRatio(foreground, background)
        val minRatio = if (preferMuted) 3.2 else 4.5
        if (ratio >= minRatio) return foreground
        return if (isLightColor(background)) {
            if (preferMuted) 0xFF4B5563.toInt() else 0xFF111827.toInt()
        } else {
            if (preferMuted) 0xFFCBD5E1.toInt() else 0xFFF8FAFC.toInt()
        }
    }

    fun blend(base: Int, overlay: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        val r = (Color.red(base) * (1 - t) + Color.red(overlay) * t).roundToInt()
        val g = (Color.green(base) * (1 - t) + Color.green(overlay) * t).roundToInt()
        val b = (Color.blue(base) * (1 - t) + Color.blue(overlay) * t).roundToInt()
        return Color.rgb(r, g, b)
    }

    fun glassTint(color: Int, alpha: Int = 246): Int = Color.argb(
        alpha.coerceIn(232, 255), Color.red(color), Color.green(color), Color.blue(color)
    )

    fun applySystemBars(activity: Activity, palette: ZArchiverPalette) {
        val window = activity.window
        window.statusBarColor = palette.toolbar
        window.navigationBarColor = palette.canvas
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            var flags = window.decorView.systemUiVisibility
            flags = if (isLightColor(palette.toolbar)) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            } else {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = if (isLightColor(palette.canvas)) {
                    flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                } else {
                    flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                }
            }
            window.decorView.systemUiVisibility = flags
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    fun panel(fill: Int, radiusDp: Float, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp
            setColor(fill)
            if (strokeWidth > 0) setStroke(strokeWidth, stroke)
        }

    /**
     * 圆角矩形（设置页/标签/面包屑等沿用的 API）。
     * 命名参数兼容历史调用：strokeColor / strokeWidthPx。
     */
    fun rounded(
        fill: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokeWidthPx: Int = 0
    ): GradientDrawable = panel(fill, radiusPx, strokeColor, strokeWidthPx)

    fun circle(fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
        }
}
