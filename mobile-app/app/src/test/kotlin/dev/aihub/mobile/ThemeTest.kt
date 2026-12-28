package dev.aihub.mobile

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import dev.aihub.mobile.ui.DeviceTraits
import dev.aihub.mobile.ui.Effects
import dev.aihub.mobile.ui.GLASS_ALPHA
import dev.aihub.mobile.ui.HubColors
import dev.aihub.mobile.ui.HubType
import dev.aihub.mobile.ui.CARD_ALPHA
import dev.aihub.mobile.ui.LinkText
import dev.aihub.mobile.ui.Mono
import dev.aihub.mobile.ui.CAP_ALPHA
import dev.aihub.mobile.ui.Cavity
import dev.aihub.mobile.ui.PillBottom
import dev.aihub.mobile.ui.PillTop
import dev.aihub.mobile.ui.Slate
import dev.aihub.mobile.ui.SHEEN
import dev.aihub.mobile.ui.Signals
import dev.aihub.mobile.ui.WashSide
import dev.aihub.mobile.ui.WashTop
import dev.aihub.mobile.ui.contrast
import dev.aihub.mobile.ui.isSoftware
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    private fun check(what: String, text: Color, background: Color, least: Float = 4.5f) {
        val value = contrast(text, background)
        assertTrue("$what: $value < $least", value >= least)
    }

    @Test
    fun `text is readable`() = with(HubColors) {
        for (page in listOf(background, surfaceContainer, surfaceContainerHigh)) {
            check("text", onSurface, page, 7f)
            check("muted", onSurfaceVariant, page)
            check("scale and lens edge", primary, page, 3f)
        }
        // Самое светлое место: карточка со светом сверху над самой яркой точкой фона.
        for (wash in listOf(background, WashTop, WashSide)) {
            check("muted on wash $wash", onSurfaceVariant, wash)
            check("link on wash $wash", LinkText, wash)
            for (fill in listOf(surfaceContainer, surfaceContainerHigh)) {
                val card = SHEEN.compositeOver(fill.copy(alpha = CARD_ALPHA).compositeOver(wash))
                check("text on card", onSurface, card, 7f)
                if (fill == surfaceContainer) { // на вложенных плашках только основной текст
                    check("muted on card", onSurfaceVariant, card)
                    check("link on card", LinkText, card)
                }
            }
        }
        for (under in listOf(Cavity, Slate)) check("keycap", onSurface, SHEEN.copy(alpha = 0.2f).compositeOver(surfaceContainer.copy(alpha = CAP_ALPHA).compositeOver(under)))
        for (fill in listOf(primaryContainer, PillTop, PillBottom)) check("button and lens", onPrimaryContainer, fill)
        check("button on page", primaryContainer, background, 3f)
        check("switch", onPrimary, primary, 3f)
        check("error", error, background)
        check("slide", onError, error)
        check("notice", onErrorContainer, errorContainer)
        check("verified", Signals.good, background)
        check("unverified", Signals.warn, background)
        check("field border", outline, background, 3f)
    }

    @Test
    fun `glass stays readable over any content`() = with(HubColors) {
        for (behind in listOf(Color.Black, Color.White, primary, error)) {
            check("behind=$behind", onSurfaceVariant, surfaceContainer.copy(alpha = GLASS_ALPHA).compositeOver(behind))
        }
    }

    /** Незаданный цвет Material берёт из своей фиолетовой палитры. */
    @Test
    fun `no purple is left from material`() {
        val colors = ColorScheme::class.java.methods
            .filter { it.name.startsWith("get") && it.returnType == Long::class.java && it.parameterCount == 0 && "Fixed" !in it.name }
            .associate { it.name to Color((it.invoke(HubColors) as Long).toULong()) }
        assertTrue("${colors.size}", colors.size >= 30)
        for ((name, color) in colors) {
            assertFalse("$name $color", color.red > color.green + 0.05f && color.blue > color.green + 0.05f)
        }
    }

    @Test
    fun `only three sizes and two families`() {
        val styles = Typography::class.java.methods
            .filter { it.returnType == TextStyle::class.java && it.parameterCount == 0 }.map { it.invoke(HubType) as TextStyle }
        assertTrue(styles.size >= 15)
        assertEquals(3, styles.map { it.fontSize }.toSet().size)
        assertTrue(styles.none { it.fontFamily == null || it.fontFamily is androidx.compose.ui.text.font.GenericFontFamily })
        assertFalse(Mono == FontFamily.Monospace)
        for (style in listOf(HubType.bodyLarge, HubType.bodyMedium)) assertEquals("tnum", style.fontFeatureSettings)
    }

    private val flagship = DeviceTraits(
        sdk = 36, lowRam = false, hardwareCanvas = true, softwareGpu = false, powerSave = false, reducedMotion = false,
    )

    @Test
    fun `glass needs a capable device`() {
        assertEquals(Effects(motion = true, depth = true, merge = true, blur = true, refraction = true), Effects.of(flagship))
        assertEquals(Effects(motion = true, depth = true, merge = true, blur = true), Effects.of(flagship.copy(sdk = 31)))
        assertEquals(Effects(motion = true, depth = true), Effects.of(flagship.copy(sdk = 30))) // объём остаётся
        val plain = Effects(motion = true, depth = true, merge = true)
        for (weak in listOf(
            flagship.copy(hardwareCanvas = false),
            flagship.copy(softwareGpu = true), flagship.copy(powerSave = true),
        )) assertEquals("$weak", plain, Effects.of(weak))
        assertEquals(Effects(motion = true), Effects.of(flagship.copy(lowRam = true)))
        assertEquals(Effects(), Effects.of(flagship.copy(reducedMotion = true)))
    }

    @Test
    fun `software renderers are recognised`() {
        for (name in listOf(null, "", "Google SwiftShader", "Android Emulator OpenGL ES Translator (Google SwiftShader)", "llvmpipe (LLVM 17)")) {
            assertTrue("$name", isSoftware(name))
        }
        for (name in listOf("Adreno (TM) 740", "Mali-G78", "PowerVR Rogue GE8320", "Xclipse 940")) assertFalse(name, isSoftware(name))
    }
}
