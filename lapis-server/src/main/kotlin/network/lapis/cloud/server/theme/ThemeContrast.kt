package network.lapis.cloud.server.theme

import java.util.Locale
import kotlin.math.pow

/** WCAG 2.x contrast maths and the per-mode pair check of [ThemeTokens.CONTRAST_PAIRS]. */
object ThemeContrast {
    private fun channel(c: Int): Double {
        val v = c / 255.0
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    fun relativeLuminance(c: HexColor): Double = 0.2126 * channel(c.r) + 0.7152 * channel(c.g) + 0.0722 * channel(c.b)

    /** Alpha-composites [fg] over the (treated as opaque) [bg]. */
    fun composite(
        fg: HexColor,
        bg: HexColor,
    ): HexColor {
        val a = fg.alpha
        if (a >= 1.0) return fg

        fun mix(
            f: Int,
            b: Int,
        ) = Math.round(f * a + b * (1 - a)).toInt()
        return HexColor.rgb(r = mix(fg.r, bg.r), g = mix(fg.g, bg.g), b = mix(fg.b, bg.b))
    }

    fun ratio(
        a: HexColor,
        b: HexColor,
    ): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** Tokens a theme cannot set but a theme's grounds must still contrast with: the focus ring colour, per mode (see theme.css). */
    private val FIXED_COLORS: Map<String, Map<String, HexColor>> =
        mapOf(
            "light" to mapOf("fleck-ink" to HexColor.rgb(r = 0x8A, g = 0x6B, b = 0x10)),
            "dark" to mapOf("fleck-ink" to HexColor.rgb(r = 0xD8, g = 0xB8, b = 0x4A)),
        )

    private val WHITE = HexColor.rgb(r = 255, g = 255, b = 255)
    private val BLACK = HexColor.rgb(r = 0, g = 0, b = 0)

    /** Resolves a token to its opaque colour: alpha over `surface`, over `bg`, over the white/black base of [mode]. */
    private fun opaqueResolver(
        mode: String,
        colors: Map<String, HexColor>,
    ): (String) -> HexColor? {
        val base = if (mode == "dark") BLACK else WHITE
        val opaque = HashMap<String, HexColor>()

        fun resolved(key: String): HexColor? {
            opaque[key]?.let { return it }
            val raw = colors[key] ?: return null
            val under =
                when (key) {
                    "bg" -> base
                    "surface" -> resolved("bg") ?: base
                    "nav-hover-bg" -> resolved("nav") ?: resolved("surface") ?: base
                    else -> resolved("surface") ?: base
                }
            return composite(fg = raw, bg = under).also { opaque[key] = it }
        }
        return ::resolved
    }

    /**
     * True when white text on [nav] has at least the contrast of black text (WCAG equal-contrast point, relative luminance
     * about 0.1791). Ties count as dark.
     */
    fun navIsDark(nav: HexColor): Boolean = ratio(a = nav, b = WHITE) >= ratio(a = nav, b = BLACK)

    /** [navIsDark] for the opaque `nav` of one mode (alpha composited like the contrast check). A missing `nav` is dark. */
    fun navIsDark(
        mode: String,
        colors: Map<String, HexColor>,
    ): Boolean {
        val nav = opaqueResolver(mode = mode, colors = colors)("nav") ?: return true
        return navIsDark(nav)
    }

    /** Checks all pairs of one mode ("light" or "dark"); the colours must contain every token. */
    fun check(
        mode: String,
        colors: Map<String, HexColor>,
    ): List<ThemeFinding> {
        val resolved = opaqueResolver(mode = mode, colors = colors)

        val findings = mutableListOf<ThemeFinding>()
        for (pair in ThemeTokens.CONTRAST_PAIRS) {
            val bg = resolved(pair.bg) ?: continue
            val fgRaw = colors[pair.fg] ?: FIXED_COLORS[mode]?.get(pair.fg) ?: continue
            val fg = composite(fg = fgRaw, bg = bg)
            val ratio = ratio(a = fg, b = bg)
            if (ratio + 1e-9 < pair.min) {
                val text = String.format(Locale.ROOT, "%.2f", ratio)
                val min = String.format(Locale.ROOT, "%.1f", pair.min)
                findings +=
                    if (pair.blocking) {
                        ThemeFinding(
                            code = ThemeErrorCode.THEME_CONTRAST,
                            path = "$.colors.$mode.${pair.fg}",
                            message = "${pair.fg} on ${pair.bg} has contrast $text:1, needs at least $min:1",
                            severity = Severity.ERROR,
                            action = ThemeAction.DEFAULT,
                        )
                    } else {
                        ThemeFinding(
                            code = ThemeErrorCode.THEME_CONTRAST_ADVISORY,
                            path = "$.colors.$mode.${pair.fg}",
                            message = "${pair.fg} on ${pair.bg} has contrast $text:1, recommended $min:1",
                            severity = Severity.WARNING,
                            action = ThemeAction.NONE,
                        )
                    }
            }
        }
        return findings
    }
}
