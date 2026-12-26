package network.lapis.cloud.server.theme

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe

class ThemeContrastTest :
    FunSpec({
        fun hex(s: String) = HexColor.parse(s)!!

        fun colors(
            base: Map<String, String>,
            vararg override: Pair<String, String>,
        ): Map<String, HexColor> = (base + override).mapValues { hex(it.value) }

        test("black on white is 21:1") {
            ThemeContrast.ratio(a = hex("#000000"), b = hex("#FFFFFF")) shouldBe (21.0 plusOrMinus 0.001)
        }
        test("#777777 on white is below 4.5") {
            (ThemeContrast.ratio(a = hex("#777777"), b = hex("#FFFFFF")) < 4.5) shouldBe true
            (ThemeContrast.ratio(a = hex("#777777"), b = hex("#FFFFFF")) > 4.4) shouldBe true
        }
        test("alpha is mixed onto the background") {
            val mixed = ThemeContrast.composite(fg = hex("#000000"), bg = hex("#FFFFFF"))
            mixed.css shouldBe "#000000"
            // a half transparent text colour reaches a lower ratio than the opaque one
            val opaque = colors(ThemeDefaults.LIGHT)
            val translucent = colors(ThemeDefaults.LIGHT, "text" to "#14181E40")
            ThemeContrast.check(mode = "light", colors = opaque).none { it.code == ThemeErrorCode.THEME_CONTRAST } shouldBe true
            ThemeContrast.check(mode = "light", colors = translucent).any { it.code == ThemeErrorCode.THEME_CONTRAST } shouldBe true
        }
        test("the default colours pass every blocking pair and only warn about border-strong") {
            listOf("light" to ThemeDefaults.LIGHT, "dark" to ThemeDefaults.DARK).forEach { (mode, map) ->
                val findings = ThemeContrast.check(mode = mode, colors = colors(map))
                findings.none { it.severity == Severity.ERROR } shouldBe true
                findings.single().code shouldBe ThemeErrorCode.THEME_CONTRAST_ADVISORY
                findings.single().action shouldBe ThemeAction.NONE
            }
        }
        test("a failing blocking pair names the path and rejects") {
            val findings = ThemeContrast.check(mode = "dark", colors = colors(ThemeDefaults.DARK, "accent" to "#1B2028"))
            val f = findings.first { it.code == ThemeErrorCode.THEME_CONTRAST }
            f.path shouldBe "$.colors.dark.accent"
            f.action shouldBe ThemeAction.DEFAULT
        }
        test("a dark accent-soft behind body text is rejected") {
            val findings = ThemeContrast.check(mode = "light", colors = colors(ThemeDefaults.LIGHT, "accent-soft" to "#14181E"))
            findings.first { it.code == ThemeErrorCode.THEME_CONTRAST }.path shouldBe "$.colors.light.text"
        }
        test("nav-hover-bg alpha is mixed over nav, not over surface") {
            val light = ThemeDefaults.LIGHT
            val findings =
                ThemeContrast.check(
                    mode = "light",
                    colors =
                        colors(
                            light,
                            "surface" to "#FFFFFF",
                            "nav" to "#000000",
                            "nav-hover-bg" to "#FFFFFF20",
                            "nav-text" to "#FFFFFF",
                        ),
                )
            findings.none { it.code == ThemeErrorCode.THEME_CONTRAST && it.path.endsWith("nav-text") } shouldBe true
        }

        test("a dark page ground in a light theme raises the advisory for the fixed focus ring, never an error for it") {
            val findings = ThemeContrast.check(mode = "light", colors = colors(ThemeDefaults.LIGHT, "bg" to "#333333"))
            val ring = findings.filter { it.path == "$.colors.light.fleck-ink" }
            ring.isNotEmpty() shouldBe true
            ring.all { it.severity == Severity.WARNING && it.code == ThemeErrorCode.THEME_CONTRAST_ADVISORY } shouldBe true
        }

        test("the fill and link pairs of V1.9.398 are advisory only") {
            val findings = ThemeContrast.check(mode = "light", colors = colors(ThemeDefaults.LIGHT, "muted" to "#C0C0C0"))
            val advisory = findings.single { it.path == "$.colors.light.surface" }
            advisory.severity shouldBe Severity.WARNING
        }

        test("navIsDark follows the WCAG equal-contrast point") {
            listOf("#000000", "#757575", "#14181E", "#0B0E12").forEach { ThemeContrast.navIsDark(hex(it)) shouldBe true }
            listOf("#FFFFFF", "#767676", "#EDEAE3").forEach { ThemeContrast.navIsDark(hex(it)) shouldBe false }
        }
        test("navIsDark composites a translucent nav over surface and bg") {
            val translucent = "#00000040"
            ThemeContrast.navIsDark(
                mode = "light",
                colors = colors(ThemeDefaults.LIGHT, "bg" to "#FFFFFF", "surface" to "#FFFFFF", "nav" to translucent),
            ) shouldBe false
            ThemeContrast.navIsDark(
                mode = "dark",
                colors = colors(ThemeDefaults.DARK, "bg" to "#000000", "surface" to "#000000", "nav" to "#FFFFFF40"),
            ) shouldBe true
        }
        test("navIsDark treats a missing nav as dark") {
            ThemeContrast.navIsDark(mode = "light", colors = emptyMap()) shouldBe true
            ThemeContrast.navIsDark(mode = "dark", colors = colors(ThemeDefaults.DARK).minus("nav")) shouldBe true
        }
        test("the default nav is dark in both modes") {
            ThemeContrast.navIsDark(mode = "light", colors = colors(ThemeDefaults.LIGHT)) shouldBe true
            ThemeContrast.navIsDark(mode = "dark", colors = colors(ThemeDefaults.DARK)) shouldBe true
        }
    })
