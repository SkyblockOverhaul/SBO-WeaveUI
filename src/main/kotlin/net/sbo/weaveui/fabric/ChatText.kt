package net.sbo.weaveui.fabric

import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Style
import net.sbo.weaveui.core.dsl.NodeBuilder
import net.sbo.weaveui.core.dsl.classNames
import net.sbo.weaveui.core.dsl.span
import net.sbo.weaveui.core.event.UIEvent
import java.util.Optional

/**
 * Renders a Minecraft text [component] (chat messages, item names, `Component.translatable(…)`) as inline text:
 * colors (also RGB), bold, italic, underlined and strikethrough become CSS, `show_text` hover events become `title`
 * tooltips, `show_item` / `show_entity` hover events show Minecraft's item / entity tooltip, and click events (open URL, run/suggest command, copy to clipboard …) work like in chat.
 * The text sits in a `span.weaveui-text`; clickable parts get `.weaveui-text-link`.
 */
fun NodeBuilder.text(component: Component, className: String? = null, key: Any? = null) {
    span(className = classNames("weaveui-text", className), key = key) { segments(component) }
}

/** Lets the core's `text(value)` render components too (`text(Component.translatable("…"))`). */
internal fun installRichText() {
    NodeBuilder.richText = { builder, value ->
        if (value is Component) {
            builder.text(value, null, null)
            true
        } else false
    }
}

private fun NodeBuilder.segments(component: Component) {
    //#if MC >= 26.4
    //$$ component.visitUnbounded(
    //#else
    component.visit(
    //#endif
        FormattedText.StyledContentConsumer<Unit> { style, s ->
            if (s.isNotEmpty()) segment(style, s)
            Optional.empty()
        },
        Style.EMPTY,
    )
}

private fun NodeBuilder.segment(style: Style, s: String) {
    val css = buildString {
        style.color?.let { append(String.format("color: #%06x; ", it.value and 0xFFFFFF)) }
        if (style.isBold) append("font-weight: bold; ")
        if (style.isItalic) append("font-style: italic; ")
        val decorations = listOfNotNull("underline".takeIf { style.isUnderlined }, "line-through".takeIf { style.isStrikethrough })
        if (decorations.isNotEmpty()) append("text-decoration: ${decorations.joinToString(" ")}; ")
    }.trim()
    val text = if (style.isObfuscated) "§k$s" else s
    val hover = style.hoverEvent
    val title = (hover as? HoverEvent.ShowText)?.value?.string
    val click = style.clickEvent
    if (css.isEmpty() && hover == null && click == null) {
        +text
        return
    }
    val attrs = HashMap<String, Any?>()
    if (title != null) attrs["title"] = title
    // Item and entity tooltips are drawn by Minecraft (WeaveUIScreen), like in chat.
    if (hover is HoverEvent.ShowItem || hover is HoverEvent.ShowEntity) attrs[MC_HOVER_ATTR] = hover
    val handlers = HashMap<String, (UIEvent) -> Unit>()
    if (click != null) handlers["click"] = { WeaveUI.handleClickEvent(click) }
    element(
        "span", null, null, if (click != null) "weaveui-text-link" else null, css.ifEmpty { null }, null, attrs, handlers,
    ) { +text }
}

/** Attribute holding a `show_item` / `show_entity` [HoverEvent] whose tooltip Minecraft draws while hovered. */
internal const val MC_HOVER_ATTR = "mc-hover"
