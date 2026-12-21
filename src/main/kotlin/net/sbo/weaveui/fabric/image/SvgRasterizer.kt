package net.sbo.weaveui.fabric.image

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.view.ViewBox
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage

internal fun SVGDocument.rasterizeSvg(width: Int, height: Int): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    try {
        // JSVG 2.1+ inherits currentColor from Java2D, whose default on a BufferedImage is white.
        g.color = Color.BLACK
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        render(null, g, ViewBox(0f, 0f, width.toFloat(), height.toFloat()))
    } finally {
        g.dispose()
    }
    return image
}
