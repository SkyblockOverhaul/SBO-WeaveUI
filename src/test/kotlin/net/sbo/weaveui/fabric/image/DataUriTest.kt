package net.sbo.weaveui.fabric.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DataUriTest {
    private fun text(src: String) = DataUri.parse(src)?.bytes?.toString(Charsets.UTF_8)

    @Test
    fun `reads plain and escaped text`() {
        val svg = "<svg viewBox=\"0 0 2 2\"><path fill=\"#fff\" d=\"M0,0H2\" opacity=\"50%\"/></svg>"
        assertEquals(svg, text("data:image/svg+xml,$svg"))
        assertEquals(svg, text("data:image/svg+xml;utf8,$svg"))
        assertEquals("<svg #ü>", text("data:image/svg+xml,%3Csvg %23ü%3e"))
        assertEquals("ends 5%", text("data:text/plain,ends 5%"))
    }

    @Test
    fun `reads base64 and the type`() {
        val data = DataUri.parse("data:Image/PNG;base64,iVBORw==")!!
        assertEquals("image/png", data.type)
        assertEquals(listOf<Byte>(-119, 80, 78, 71), data.bytes.toList())
    }

    @Test
    fun `refuses broken sources`() {
        assertNull(DataUri.parse("data:image/png;base64"))
        assertNull(DataUri.parse("data:image/png;base64,abcde"))
        assertNull(DataUri.parse("mod:a.png"))
    }
}
