package net.sbo.weaveui.fabric.font

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.network.chat.Style
import net.minecraft.util.FormattedCharSequence
import net.sbo.weaveui.core.layout.FontMetrics
import net.sbo.weaveui.core.layout.TextStyle
import org.joml.Matrix3x2f
import org.joml.Matrix3x2fc

/**
 * Minecraft's built-in font (`font-family: minecraft`). Its glyphs are 8px tall at scale 1 (7 above the baseline),
 * so `font-size: 8px` renders at native size; other sizes scale the pose.
 */
object VanillaFont {
    const val NATIVE_SIZE = 8f

    private val font get() = Minecraft.getInstance().font

    fun scale(style: TextStyle) = style.fontSize / NATIVE_SIZE

    /** The four vanilla styles by [variant]: plain, italic, bold, bold italic. */
    private val styles = Array(4) { Style.EMPTY.withBold(it and 2 != 0).withItalic(it and 1 != 0) }

    private fun variant(style: TextStyle) = (if (style.bold) 2 else 0) or (if (style.italic) 1 else 0)

    private class Lru<V>(private val max: Int) : LinkedHashMap<String, V>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > max
    }

    /** Sequences and native widths (scale 1) of recently drawn texts, one map per [variant]: drawn every frame. */
    private val sequences = Array(4) { Lru<FormattedCharSequence>(2048) }
    private val widths = Array(4) { Lru<Float>(4096) }

    /**
     * [text] as drawn characters. Unlike `Component.literal`, this never interprets `§`: formatting codes are already
     * resolved by the layout, so any `§` left is meant to be visible (e.g. typed into an input).
     */
    fun sequence(text: String, style: TextStyle): FormattedCharSequence {
        val v = variant(style)
        return sequences[v].getOrPut(text) { FormattedCharSequence.forward(text, styles[v]) }
    }

    /** Not rounded like in `Font.width`: with a replaced font every colored part of a line would get a gap behind it. */
    fun width(text: String, style: TextStyle): Float {
        val v = variant(style)
        return widths[v].getOrPut(text) { font.splitter.stringWidth(sequence(text, style)) } * scale(style)
    }

    /** Learns where each text lands on the screen. Without one the prepared text is the same for every pose. */
    var aim: TextAim? = null
        set(value) {
            field = value
            prepared.clear()
        }

    /** [pose] only counts for an [aim]. */
    private data class PreparedKey(val text: FormattedCharSequence, val color: Int, val shadow: Boolean, val x: Float, val y: Float, val pose: Matrix3x2fc?)

    /**
     * Glyphs of recently drawn texts at [x], [y] (in the font's unscaled space). Minecraft prepares every text again
     * each frame; the sequences from [sequence] are reused, so the same text at the same place finds its glyphs here.
     */
    private val prepared = object : LinkedHashMap<PreparedKey, Font.PreparedText>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PreparedKey, Font.PreparedText>?) = size > 2048
    }

    fun prepared(text: FormattedCharSequence, color: Int, shadow: Boolean, x: Float, y: Float, pose: Matrix3x2fc): Font.PreparedText {
        val aim = aim ?: return prepared.getOrPut(PreparedKey(text, color, shadow, x, y, null)) { font.prepareText(text, x, y, color, shadow, false, 0) }
        prepared[PreparedKey(text, color, shadow, x, y, pose)]?.let { return it }
        var keep = false
        aim.begin(pose)
        val result = try {
            font.prepareText(text, x, y, color, shadow, false, 0)
        } finally {
            keep = aim.end()
        }
        if (keep) prepared[PreparedKey(text, color, shadow, x, y, Matrix3x2f(pose))] = result
        return result
    }

    fun clearCaches() {
        sequences.forEach { it.clear() }
        widths.forEach { it.clear() }
        prepared.clear()
    }

    fun metrics(style: TextStyle): FontMetrics {
        val s = scale(style)
        return FontMetrics(ascent = 7f * s, descent = 1f * s, normalLineHeight = 9f * s)
    }
}
