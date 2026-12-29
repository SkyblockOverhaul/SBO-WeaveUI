package net.sbo.weaveui.fabric.font

import net.sbo.weaveui.core.layout.TextStyle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FontFileTest {
    private fun file(dir: Path, name: String): Path =
        dir.resolve("$name.ttf").also { path -> javaClass.getResourceAsStream("/assets/weaveui/fonts/$name.ttf")!!.use { Files.copy(it, path) } }

    private fun face(family: String, weight: Int, italic: Boolean = false) = FontManager.fontFor(TextStyle(listOf(family), 8f, weight, italic, -1))!!

    @Test
    fun aBoldFileKeepsTheOtherWeightsAlsoWhenAnotherFamilyLoadedIt(@TempDir dir: Path) {
        val regular = file(dir, "inter-regular")
        val bold = file(dir, "inter-bold")
        FontManager.registerFile("only-bold", bold)
        assertTrue(face("only-bold", 400).name.endsWith("inter-bold.ttf"))
        repeat(2) {
            FontManager.registerFile("both", regular, maxWeight = 599)
            FontManager.registerFile("both", bold, minWeight = 600)
            assertTrue(face("both", 400).name.endsWith("inter-regular.ttf"))
            assertTrue(face("both", 700).name.endsWith("inter-bold.ttf"))
        }
    }

    @Test
    fun aFontWithoutABoldFileGetsThickerLetters(@TempDir dir: Path) {
        FontManager.registerFile("one", file(dir, "inter-regular"))
        assertNotEquals(face("one", 400), face("one", 700))
        assertTrue(face("one", 700).advance('M'.code, 24) > face("one", 400).advance('M'.code, 24))
        assertNotEquals(face("one", 400), face("one", 400, italic = true))
        assertEquals(face("one", 400), face("one", 500))
    }
}
