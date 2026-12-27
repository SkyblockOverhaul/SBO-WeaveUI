package net.sbo.weaveui.fabric.image

import java.io.ByteArrayOutputStream
import java.util.Base64

/** `data:` image sources: `data:<type>[;base64],<content>`. Without `base64` the content is text with optional `%XX` escapes. */
internal object DataUri {
    const val PREFIX = "data:"

    class Data(val type: String, val bytes: ByteArray)

    /** The content of [src], or `null` when it is not a valid `data:` source. */
    fun parse(src: String): Data? {
        val comma = src.indexOf(',')
        if (!src.startsWith(PREFIX) || comma < 0) return null
        val head = src.substring(PREFIX.length, comma).split(';').map { it.trim().lowercase() }
        val content = src.substring(comma + 1)
        val bytes = if ("base64" in head) try {
            Base64.getMimeDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            return null
        } else unescape(content)
        return Data(head[0], bytes)
    }

    /** A `%` without two hex digits behind it stays as it is, so plain SVG source with `50%` works like in browsers. */
    private fun unescape(text: String): ByteArray {
        if ('%' !in text) return text.toByteArray()
        val out = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val code = if (text[i] == '%' && i + 2 < text.length) text.substring(i + 1, i + 3).takeIf { hex -> hex.all { it.digitToIntOrNull(16) != null } } else null
            if (code != null) {
                out.write(code.toInt(16))
                i += 3
            } else {
                val next = text.offsetByCodePoints(i, 1)
                out.writeBytes(text.substring(i, next).toByteArray())
                i = next
            }
        }
        return out.toByteArray()
    }
}
