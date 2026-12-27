package net.sbo.weaveui.fabric.font

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class TabularDigitsTest {
    @Test
    fun everyDigitIsAsWideAsTheWidest() {
        val data = javaClass.getResourceAsStream("/assets/weaveui/fonts/inter-regular.ttf")!!.readBytes()
        TrueTypeFont("inter", data).use { font ->
            for (px in listOf(8, 16, 24)) {
                val digits = '0'.code..'9'.code
                assertEquals(1, digits.map { font.advance(it, px, true) }.toSet().size)
                assertEquals(digits.maxOf { font.advance(it, px) }, font.advance('1'.code, px, true))
                assertEquals(font.advance('a'.code, px), font.advance('a'.code, px, true))
            }
            assertNotEquals(font.advance('1'.code, 24), font.advance('1'.code, 24, true))
        }
    }
}
