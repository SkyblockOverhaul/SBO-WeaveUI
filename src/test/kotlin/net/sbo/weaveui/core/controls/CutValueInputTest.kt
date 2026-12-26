package net.sbo.weaveui.core.controls

import net.sbo.weaveui.core.UiRoot
import net.sbo.weaveui.core.dom.VComponent
import net.sbo.weaveui.core.dom.component
import net.sbo.weaveui.core.dsl.input
import net.sbo.weaveui.core.dsl.textarea
import net.sbo.weaveui.core.layout.FakeMeasurer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A parent that keeps a shorter value than the typed one, with and without rendering again. */
class CutValueInputTest {
    private fun type(tag: String, render: Boolean): String {
        var kept = "ab"
        var root: UiRoot? = null
        val field = component<String>("T") { value ->
            if (tag == "input") input(value = value, onInput = { kept = it.value.take(3) })
            else textarea(value = value, onInput = { kept = it.value.take(3) })
        }
        fun show() = root!!.render(VComponent(field, kept, null))
        root = UiRoot(FakeMeasurer, emptyList(), clock = { 0L })
        show()
        root.frame(300f, 200f)
        root.document.body.querySelector(tag)!!.focus()
        for (char in "cdefgh") {
            root.input.charTyped(char.toString())
            if (render) show()
            root.frame(300f, 200f)
        }
        root.input.keyDown("Backspace", 0)
        return kept
    }

    @Test
    fun typingPastAnOwnLimitKeepsTheCaretInTheText() {
        for (tag in listOf("input", "textarea")) {
            assertEquals("ab", type(tag, true), tag)
            type(tag, false)
        }
    }
}
