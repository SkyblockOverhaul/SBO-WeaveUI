package net.sbo.weaveui.fabric.font

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyntheticFaceTest {
    private val data = javaClass.getResourceAsStream("/assets/weaveui/fonts/inter-regular.ttf")!!.readBytes()

    private fun ink(font: TrueTypeFont, char: Char, px: Int) = font.render(char.code, px)!!.pixels.sumOf { it.toInt() and 0xFF }

    @Test
    fun boldLettersAreThickerAndMeasureLikeTheyDraw() {
        TrueTypeFont("plain", data).use { plain ->
            TrueTypeFont("bold", data, bold = true).use { bold ->
                for (px in listOf(8, 16, 48)) {
                    assertTrue(ink(bold, 'M', px) > ink(plain, 'M', px))
                    assertTrue(bold.advance('M'.code, px) > plain.advance('M'.code, px))
                    assertEquals(bold.advance('M'.code, px), bold.render('M'.code, px)!!.advance)
                }
            }
        }
    }

    @Test
    fun obliqueLettersLeanAndKeepTheirWidth() {
        TrueTypeFont("plain", data).use { plain ->
            TrueTypeFont("oblique", data, oblique = true).use { oblique ->
                assertTrue(oblique.render('l'.code, 48)!!.width > plain.render('l'.code, 48)!!.width)
                assertEquals(plain.advance('l'.code, 48), oblique.advance('l'.code, 48))
            }
        }
    }
}
