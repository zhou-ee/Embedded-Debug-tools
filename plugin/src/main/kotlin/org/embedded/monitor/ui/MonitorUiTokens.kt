package org.embedded.monitor.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.core.ScopePalette
import org.embedded.monitor.core.ScopeVariable
import java.awt.Color
import java.awt.Font
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Embedded Debug Tools 统一视觉与交互令牌（Design Tokens）。
 * 集中管理 Light / Dark 双态语义色、WCAG 通道对比度适配、HiDPI 缩放、跨平台等宽字体与跨平台右键弹出。
 */
object MonitorUiTokens {

    /** 统一暗色检测口径（全插件禁止混用自定义 isDark() 与 JBColor.isBright()）。 */
    fun isDarkTheme(): Boolean = !JBColor.isBright()

    // --- 语义色（全插件 Light / Dark 双态，均满足 >= 4.5:1 可读对比度）---

    val secondaryText: Color
        get() = UIUtil.getContextHelpForeground()

    val errorForeground: Color
        get() = NamedColorUtil.getErrorForeground()

    val successForeground: JBColor = JBColor(Color(0x1E, 0x7E, 0x34), Color(0x6A, 0xC4, 0x6E))

    val warningForeground: JBColor = JBColor(Color(0xA6, 0x56, 0x00), Color(0xFF, 0xCB, 0x6B))

    val infoForeground: JBColor = JBColor(Color(0x0D, 0x5C, 0xB6), Color(0x64, 0xB5, 0xF6))

    val registerValueForeground: JBColor = JBColor(Color(0x00, 0x5A, 0x9E), Color(0x4E, 0xC9, 0xB0))

    val deltaIncreaseForeground: JBColor = JBColor(Color(0xB7, 0x1C, 0x1C), Color(0xEF, 0x53, 0x50))

    val deltaDecreaseForeground: JBColor = JBColor(Color(0x1B, 0x5E, 0x20), Color(0x66, 0xBB, 0x6A))

    // --- 示波器与频谱画布双态配色 ---

    val LIGHT_CANVAS_BG = Color(0xFA, 0xFB, 0xFD)
    val DARK_CANVAS_BG = Color(0x18, 0x1B, 0x22)
    val LIGHT_HUD_BG = Color(255, 255, 255, 246)
    val DARK_HUD_BG = Color(22, 26, 34, 240)

    fun canvasBg(dark: Boolean): Color = if (dark) DARK_CANVAS_BG else LIGHT_CANVAS_BG
    fun hudBackground(dark: Boolean): Color = if (dark) DARK_HUD_BG else LIGHT_HUD_BG
    fun hudBorder(dark: Boolean): Color = if (dark) Color(255, 255, 255, 48) else Color(0xB8, 0xC4, 0xD4)
    fun hudPrimaryText(dark: Boolean): Color = if (dark) Color(0xE6, 0xED, 0xF3) else Color(0x1F, 0x23, 0x28)
    fun hudCursorAText(dark: Boolean): Color = if (dark) Color(0x4D, 0xE8, 0xFF) else Color(0x00, 0x66, 0x80)
    fun hudCursorBText(dark: Boolean): Color = if (dark) Color(0xFF, 0xCB, 0x6B) else Color(0x9A, 0x4E, 0x00)
    fun hudDeltaText(dark: Boolean): Color = if (dark) Color(0xFF, 0xF1, 0x76) else Color(0x6D, 0x4C, 0x00)

    fun cursorLineColor(dark: Boolean): Color = if (dark) Color(0x00, 0xE5, 0xFF, 200) else Color(0x00, 0x66, 0x80, 220)
    fun crosshairColor(dark: Boolean): Color = if (dark) Color(255, 200, 60, 150) else Color(166, 86, 0, 175)
    fun cursorDotHalo(dark: Boolean): Color = if (dark) Color.WHITE else Color(0x1F, 0x23, 0x28, 215)

    fun pillBackground(dark: Boolean): Color = if (dark) Color(0, 0, 0, 165) else Color(255, 255, 255, 238)
    fun pillBorder(dark: Boolean): Color = if (dark) Color(255, 255, 255, 38) else Color(0xC0, 0xCA, 0xD8)
    fun pillWarningText(dark: Boolean): Color = if (dark) Color(0xFF, 0xCB, 0x6B) else Color(0x9A, 0x4E, 0x00)
    fun pillPausedText(dark: Boolean): Color = if (dark) Color(0xFF, 0x8A, 0x80) else Color(0xB7, 0x1C, 0x1C)

    fun emptyHintText(dark: Boolean): Color = if (dark) Color(165, 174, 188) else Color(90, 99, 112)

    fun selectionFill(dark: Boolean): Color = if (dark) Color(0x4D, 0xA3, 0xFF, 44) else Color(0x19, 0x76, 0xD2, 34)
    fun selectionBorder(dark: Boolean): Color = if (dark) Color(0x64, 0xB5, 0xF6, 185) else Color(0x15, 0x65, 0xC0, 190)

    fun liveButtonFill(dark: Boolean, hovered: Boolean): Color = when {
        hovered && dark -> Color(0x38, 0x8E, 0x3C)
        hovered -> Color(0x2E, 0x7D, 0x32)
        dark -> Color(0x2E, 0x7D, 0x32, 225)
        else -> Color(0xE8, 0xF5, 0xE9, 238)
    }

    fun liveButtonBorder(dark: Boolean): Color = if (dark) Color(0x81, 0xC7, 0x84) else Color(0x2E, 0x7D, 0x32)
    fun liveButtonText(dark: Boolean, hovered: Boolean): Color =
        if (hovered || dark) Color.WHITE else Color(0x1B, 0x5E, 0x20)

    // --- WCAG 对比度与示波器通道色适配 ---

    /** 按 WCAG 2.1 计算 sRGB 相对亮度（0.0–1.0）。 */
    fun relativeLuminance(color: Color): Double {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }

    /** 计算前景色与背景色之间的 WCAG 对比度（1.0–21.0）。 */
    fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    /**
     * 将示波器通道色适配到目标主题：
     * - Dark 主题保留原始高明度配色；
     * - Light 主题通过平滑压低 HSB 亮度并保持饱和度，确保白底上达到 >= 4.5:1 对比度。
     */
    fun adaptChannelColor(base: Color, dark: Boolean, minContrastOnLight: Double = 4.5): Color {
        if (dark) return base
        val referenceBg = Color.WHITE
        if (contrastRatio(base, referenceBg) >= minContrastOnLight) return base
        val hsb = Color.RGBtoHSB(base.red, base.green, base.blue, null)
        val hue = hsb[0]
        val sat = (hsb[1] * 1.12f).coerceIn(0.0f, 1.0f)
        var lo = 0.0f
        var hi = hsb[2]
        var best = Color(Color.HSBtoRGB(hue, sat, 0.25f))
        repeat(16) {
            val mid = (lo + hi) * 0.5f
            val candidate = Color(Color.HSBtoRGB(hue, sat, mid))
            if (contrastRatio(candidate, referenceBg) >= minContrastOnLight) {
                best = candidate
                lo = mid
            } else {
                hi = mid
            }
        }
        return Color(best.red, best.green, best.blue, base.alpha)
    }

    fun channelColor(variable: ScopeVariable, dark: Boolean = isDarkTheme()): Color =
        adaptChannelColor(ScopePalette.colorForVar(variable), dark)

    // --- 跨平台字体与缩放工具 ---

    private fun resolveEditorMonoFamily(): String? {
        val app = runCatching { ApplicationManager.getApplication() }.getOrNull() ?: return null
        return runCatching { EditorColorsManager.getInstance().globalScheme.editorFontName }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * 返回自动适配平台字体、HiDPI 与 CJK 回退的等宽字体。
     * 注意：原生 Swing 组件（JBList/JBTextArea/Graphics2D）不会走 IntelliJ Editor 的字体回退链，
     * 直接构造物理字体（如 JetBrains Mono）会导致中文渲染为方框（□），因此必须经过复合字体回退并校验 CJK 字形。
     */
    fun monoFont(style: Int = Font.PLAIN, sizePt: Float = 12f): Font {
        val px = JBUIScale.scale(sizePt).toInt().coerceAtLeast(8)
        val editorFamily = resolveEditorMonoFamily()
        if (editorFamily != null) {
            val withFallback = runCatching {
                UIUtil.getFontWithFallback(Font(editorFamily, style, px))
            }.getOrNull()
            if (withFallback != null && supportsMixedCjkAndAscii(withFallback)) {
                return withFallback
            }
        }
        val logicalMono = Font(Font.MONOSPACED, style, px)
        if (supportsMixedCjkAndAscii(logicalMono)) {
            return logicalMono
        }
        return JBFont.label().deriveFont(style, px.toFloat())
    }

    private fun supportsMixedCjkAndAscii(font: Font): Boolean =
        font.canDisplay('0') && font.canDisplay('A') && font.canDisplay('中') && font.canDisplay('测')

    /** 返回自动适配 HiDPI 的标签字体。 */
    fun labelFont(style: Int = Font.PLAIN, sizePt: Float = 11f): Font =
        JBFont.label().deriveFont(style, JBUIScale.scale(sizePt))

    fun scaleFloat(value: Float): Float = JBUIScale.scale(value)

    fun scaleInt(value: Int): Int = JBUI.scale(value)

    // --- 树渲染器选中态文本属性适配 ---

    /**
     * 当树节点处于选中且聚焦状态时，将自定义颜色属性转为选中前景色，避免蓝底蓝字或低反差灰字。
     */
    fun selectionAwareAttributes(
        selected: Boolean,
        hasFocus: Boolean,
        normal: SimpleTextAttributes,
    ): SimpleTextAttributes {
        if (!selected || !hasFocus) return normal
        val selFg = UIUtil.getTreeSelectionForeground(true)
        return SimpleTextAttributes(normal.style, selFg)
    }

    // --- 跨平台快捷键掩码（兼容 headless 单测环境）---

    fun menuShortcutKeyMask(): Int = runCatching {
        Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
    }.getOrElse { InputEvent.CTRL_DOWN_MASK }

    // --- 跨平台右键菜单触发（杜绝 Windows 双弹与 macOS Ctrl+Click 失效）---

    fun installPopupMenu(component: JComponent, showPopup: (MouseEvent) -> Unit) {
        component.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) showPopup(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) showPopup(e)
            }
        })
    }

    // --- 通用寄存器/无符号整数解析（默认十进制，0x 十六进制，0b 二进制，支持下划线分隔符）---

    fun parseUnsignedRegisterInput(raw: String, maxBits: Int = 64): ULong? {
        val cleaned = raw.trim().replace("_", "")
        if (cleaned.isEmpty() || cleaned.startsWith("-")) return null
        val parsed = when {
            cleaned.startsWith("0x", ignoreCase = true) -> cleaned.substring(2).toULongOrNull(16)
            cleaned.startsWith("0b", ignoreCase = true) -> cleaned.substring(2).toULongOrNull(2)
            else -> cleaned.toULongOrNull(10)
        } ?: return null
        val maxVal = if (maxBits >= 64) ULong.MAX_VALUE else (1UL shl maxBits.coerceIn(1, 63)) - 1UL
        return parsed.takeIf { it <= maxVal }
    }

    fun formatByteSize(bytes: Long): String {
        val absVal = kotlin.math.abs(bytes)
        val sign = if (bytes < 0) "-" else ""
        return when {
            absVal >= 1024L * 1024L -> String.format(java.util.Locale.ROOT, "%s%.2f MB", sign, absVal / (1024.0 * 1024.0))
            absVal >= 1024L -> String.format(java.util.Locale.ROOT, "%s%.2f KB (%d B)", sign, absVal / 1024.0, absVal)
            else -> "$bytes B"
        }
    }

    fun formatSignedDeltaBytes(delta: Long): String {
        if (delta == 0L) return "0 B"
        val sign = if (delta > 0) "+" else "-"
        val absVal = kotlin.math.abs(delta)
        return when {
            absVal >= 1024L -> String.format(java.util.Locale.ROOT, "%s%.2f KB (%s%d B)", sign, absVal / 1024.0, sign, absVal)
            else -> "$sign$absVal B"
        }
    }
}
