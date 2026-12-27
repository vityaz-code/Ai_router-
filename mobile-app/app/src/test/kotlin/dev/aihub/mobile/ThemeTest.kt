package dev.aihub.mobile

import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import dev.aihub.mobile.ui.Accent
import dev.aihub.mobile.ui.DeviceTraits
import dev.aihub.mobile.ui.Effects
import dev.aihub.mobile.ui.GLASS_ALPHA
import dev.aihub.mobile.ui.HubType
import dev.aihub.mobile.ui.Mono
import dev.aihub.mobile.ui.contrast
import dev.aihub.mobile.ui.isSoftware
import dev.aihub.mobile.ui.scheme
import dev.aihub.mobile.ui.signals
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
    fun `text is readable with every accent in both themes`() {
        for (dark in listOf(false, true)) for (accent in Accent.entries) with(scheme(accent, dark)) {
            val name = "$accent dark=$dark"
            for (page in listOf(background, surfaceContainerLow, surfaceContainerHigh)) {
                check("$name text", onSurface, page, 7f)
                check("$name muted", onSurfaceVariant, page)
            }
            check("$name link", primary, background)
            check("$name lens", onPrimary, primary)
            check("$name soft", onPrimaryContainer, primaryContainer)
            check("$name error", error, background)
            check("$name slide", onError, error)
            check("$name notice", onErrorContainer, errorContainer)
            check("$name verified", signals(dark).good, background)
            check("$name unverified", signals(dark).warn, background)
            check("$name field border", outline, background, 3f)
            check("$name lens on track", primary, surfaceContainerHigh, 3f)
        }
    }

    @Test
    fun `glass stays readable over any content`() {
        for (dark in listOf(false, true)) with(scheme(Accent.CODING, dark)) {
            for (behind in listOf(Color.Black, Color.White) + Accent.entries.map { (if (dark) it.dark else it.light).main }) {
                check("dark=$dark behind=$behind", onSurfaceVariant, surfaceContainer.copy(alpha = GLASS_ALPHA).compositeOver(behind))
            }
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
        assertEquals(Effects(motion = true, blur = true, refraction = true), Effects.of(flagship))
        assertEquals(Effects(motion = true, blur = true), Effects.of(flagship.copy(sdk = 31)))
        val plain = Effects(motion = true)
        for (weak in listOf(
            flagship.copy(sdk = 30), flagship.copy(lowRam = true), flagship.copy(hardwareCanvas = false),
            flagship.copy(softwareGpu = true), flagship.copy(powerSave = true),
        )) assertEquals("$weak", plain, Effects.of(weak))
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
