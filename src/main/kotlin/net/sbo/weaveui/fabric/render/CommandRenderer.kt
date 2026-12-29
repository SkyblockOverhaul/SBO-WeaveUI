package net.sbo.weaveui.fabric.render

import com.mojang.authlib.GameProfile
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.PlayerFaceExtractor
import net.minecraft.client.gui.navigation.ScreenRectangle
//#if MC >= 26.4
//$$ import net.minecraft.client.renderer.entity.state.LivingEntityRenderState
//$$ import net.minecraft.world.entity.Pose
//$$ import org.joml.Quaternionf
//$$ import org.joml.Vector3f
//#else
import net.minecraft.client.gui.screens.inventory.InventoryScreen
//#endif
import net.minecraft.client.player.AbstractClientPlayer
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.renderer.PlayerSkinRenderCache
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState
import net.minecraft.client.renderer.state.gui.GuiElementRenderState
import net.minecraft.client.renderer.state.gui.GuiTextRenderState
import net.minecraft.util.FormattedCharSequence
import net.minecraft.util.Util
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.ResolvableProfile
import net.sbo.weaveui.core.Log
import net.sbo.weaveui.core.css.Colors
import net.sbo.weaveui.core.css.ImageRepeat
import net.sbo.weaveui.core.css.ObjectFit
import net.sbo.weaveui.core.dom.Rect
import net.sbo.weaveui.core.dom.Transform2D
import net.sbo.weaveui.core.layout.LetterSpacing
import net.sbo.weaveui.core.paint.ImageOp
import net.sbo.weaveui.core.paint.PaintCommand
import net.sbo.weaveui.fabric.font.FontManager
import net.sbo.weaveui.fabric.font.GlyphAtlas
import net.sbo.weaveui.fabric.font.TrueTypeFont
import net.sbo.weaveui.fabric.font.VanillaFont
import net.sbo.weaveui.fabric.image.DynamicImageTexture
import net.sbo.weaveui.fabric.image.Images
import org.joml.Matrix3x2f
import org.joml.Vector2f
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Draws [PaintCommand]s with Minecraft's GUI renderer. */
object CommandRenderer {

    /**
     * Keeps our paint order intact on top of Minecraft's GUI batching:
     * - our own elements go straight into the current layer ([add]); Minecraft's `addGuiElement` would compare each
     *   new element with every element of the layers above it (quadratic, the main cost of big screens);
     * - quads inside a layer are sorted (stably) by scissor/pipeline/texture, so a quad overlapping an earlier quad
     *   with a different batch key needs a new layer;
     * - content Minecraft places itself (its font, items, entities, images) can land in any layer, so before our next
     *   element we move to a new layer on top of everything ([onTop]).
     */
    private var onTop = false
    private val layerQuads = ArrayList<Quad>()

    /** Adds one of our elements to the current layer (after [beforeQuad] chose it). */
    private fun add(ctx: GuiGraphicsExtractor, state: GuiElementRenderState) {
        // Like vanilla's GuiRenderState.addGuiElement: no bounds = completely clipped away. Such an element must not
        // be drawn – inside nested clips that don't overlap the scissor is 0x0 and Minecraft would crash on it.
        if (state.bounds() == null) return
        // Gnetum queues the HUD element's additions to add them again later: ours must be queued with them.
        if (GnetumCompat.deferring) ctx.guiRenderState.addGuiElement(state)
        else ctx.guiRenderState.current.addGuiElement(state)
    }

    /** Minecraft placed something itself: our next element starts a new layer above everything. */
    private fun vanillaDrew() {
        onTop = false
    }

    private class Quad(val key: Any, val x0: Float, val y0: Float, val x1: Float, val y1: Float)

    private fun beforeQuad(ctx: GuiGraphicsExtractor, kind: Any, lx0: Float, ly0: Float, lx1: Float, ly1: Float) {
        // Overlap is tested in screen space, so quads drawn under different transforms compare correctly.
        val t = transform
        val sr = if (t == null) null else t.map(Rect(lx0, ly0, lx1 - lx0, ly1 - ly0))
        val x0 = sr?.x ?: lx0
        val y0 = sr?.y ?: ly0
        val x1 = sr?.right ?: lx1
        val y1 = sr?.bottom ?: ly1
        val key = kind to ctx.scissorStack.peek()
        val rs = ctx.guiRenderState
        if (!onTop) {
            // The top layer of the current stratum, then a fresh one above it.
            while (rs.current.up != null) rs.up()
            rs.up()
            onTop = true
            layerQuads.clear()
        } else if (layerQuads.any { it.key != key && it.x0 < x1 && x0 < it.x1 && it.y0 < y1 && y0 < it.y1 }) {
            rs.up()
            layerQuads.clear()
        }
        layerQuads += Quad(key, x0, y0, x1, y1)
    }

    /** Mouse position of the current frame, for `entity` elements that follow the cursor. */
    private var mouseX = 0
    private var mouseY = 0

    /** Transform set by the last [PaintCommand.SetTransform] (`null` = screen coordinates). */
    private var transform: Transform2D? = null

    fun draw(ctx: GuiGraphicsExtractor, commands: List<PaintCommand>, mouseX: Int = 0, mouseY: Int = 0) {
        this.mouseX = mouseX
        this.mouseY = mouseY
        onTop = false
        layerQuads.clear()
        transform = null
        val pose = ctx.pose()
        val base = Matrix3x2f(pose)
        var clipDepth = 0
        for (cmd in commands) {
            // Minecraft-font text is collected until something else is drawn, so the paint order stays the same.
            if (cmd !is PaintCommand.Text) flushText(ctx)
            when (cmd) {
                is PaintCommand.Box -> drawBox(ctx, cmd)
                is PaintCommand.Image -> drawImage(ctx, cmd)
                is PaintCommand.BorderImage -> drawBorderImage(ctx, cmd)
                is PaintCommand.Gradient -> if (cmd.mesh.triangleCount > 0 && cmd.width > 0f && cmd.height > 0f) {
                    beforeQuad(ctx, "rounded", cmd.x, cmd.y, cmd.x + cmd.width, cmd.y + cmd.height)
                    add(
                        ctx,
                        GradientMeshState(Matrix3x2f(ctx.pose()), cmd.mesh, cmd.x, cmd.y, cmd.width, cmd.height, cmd.radii, ctx.scissorStack.peek()),
                    )
                }
                is PaintCommand.Shadow -> if (cmd.width > 0f && cmd.height > 0f) {
                    val a = cmd.bounds
                    beforeQuad(ctx, "shadow", a.x, a.y, a.right, a.bottom)
                    add(ctx, ShadowState(Matrix3x2f(ctx.pose()), cmd, ctx.scissorStack.peek()))
                }
                is PaintCommand.Text -> drawText(ctx, cmd)
                is PaintCommand.Replaced -> {
                    // Items and entities are drawn after the layer's quads; a player head is a plain textured quad.
                    drawReplaced(ctx, cmd)
                    vanillaDrew()
                }
                is PaintCommand.PushClip -> {
                    // Clip rects are in screen coordinates, whatever transform is active. They are taken to GUI pixels
                    // here, rounded outwards, and handed over unscaled: Minecraft's transformMaxBounds rounds the
                    // position and the size down one by one, so under a screen scale (base) the right and bottom
                    // edges lost up to a pixel and the clipping box's own background showed there as a strip.
                    val r = cmd.rect
                    val a = base.transformPosition(r.x, r.y, Vector2f())
                    val c = base.transformPosition(r.right, r.bottom, Vector2f())
                    pose.pushMatrix()
                    pose.identity()
                    ctx.enableScissor(
                        floor(minOf(a.x, c.x)).toInt(), floor(minOf(a.y, c.y)).toInt(),
                        ceil(maxOf(a.x, c.x)).toInt(), ceil(maxOf(a.y, c.y)).toInt(),
                    )
                    pose.popMatrix()
                    clipDepth++
                }
                is PaintCommand.SetTransform -> {
                    val t = cmd.transform
                    transform = t
                    pose.set(base)
                    if (t != null) pose.mul(Matrix3x2f(t.a, t.b, t.c, t.d, t.tx, t.ty))
                }
                PaintCommand.PopClip -> if (clipDepth > 0) {
                    ctx.disableScissor(); clipDepth--
                }
            }
        }
        flushText(ctx)
        repeat(clipDepth) { ctx.disableScissor() }
        pose.set(base)
        transform = null
        GlyphAtlas.flush()
    }

    private fun r(v: Float) = v.roundToInt()

    // ---- boxes -------------------------------------------------------------------------------------------------

    private fun drawBox(ctx: GuiGraphicsExtractor, b: PaintCommand.Box) {
        if (b.width <= 0f || b.height <= 0f) return
        // Plain and rounded boxes share the same whole-pixel edges, so they line up with each other
        val (x0, x1) = PixelSnap.span(b.x, b.width)
        val (y0, y1) = PixelSnap.span(b.y, b.height)
        if (b.hasRadius) {
            beforeQuad(ctx, "rounded", b.x, b.y, b.x + b.width, b.y + b.height)
            if (x1 > x0 && y1 > y0) drawRoundedBox(ctx, b, x0.toFloat(), y0.toFloat(), (x1 - x0).toFloat(), (y1 - y0).toFloat())
            return
        }
        beforeQuad(ctx, "fill", b.x, b.y, b.x + b.width, b.y + b.height)
        if (x1 <= x0 || y1 <= y0) return
        val bt = r(b.borders[0])
        val br = r(b.borders[1])
        val bb = r(b.borders[2])
        val bl = r(b.borders[3])
        val pose = Matrix3x2f(ctx.pose())
        val scissor = ctx.scissorStack.peek()
        // Exactly what `ctx.fill` builds (it swaps the corners the same way), added to the current layer.
        fun fill(fx0: Int, fy0: Int, fx1: Int, fy1: Int, color: Int) = add(
            ctx,
            ColoredRectangleRenderState(
                GuiPipelines.GUI, TextureSetup.noTexture(), pose,
                maxOf(fx0, fx1), maxOf(fy0, fy1), minOf(fx0, fx1), minOf(fy0, fy1), color, color, scissor,
            ),
        )
        if (Colors.alpha(b.background) != 0) fill(x0 + bl, y0 + bt, x1 - br, y1 - bb, b.background)
        if (bt > 0) fill(x0, y0, x1, y0 + bt, b.borderColors[0])
        if (bb > 0) fill(x0, y1 - bb, x1, y1, b.borderColors[2])
        if (bl > 0) fill(x0, y0 + bt, x0 + bl, y1 - bb, b.borderColors[3])
        if (br > 0) fill(x1 - br, y0 + bt, x1, y1 - bb, b.borderColors[1])
    }

    private fun drawRoundedBox(ctx: GuiGraphicsExtractor, b: PaintCommand.Box, x: Float, y: Float, w: Float, h: Float) {
        val pose = Matrix3x2f(ctx.pose())
        val scissor = ctx.scissorStack.peek()
        val bw = b.borders[0]
        val bc = b.borderColors[0]
        val uniform = (0 until 4).all { b.borders[it] == bw && (bw == 0f || b.borderColors[it] == bc) }

        if (uniform) {
            // One SDF pass for the background, one for the border ring. Under an opaque border the background reaches
            // the outer edge (border-box), else the two anti-aliased edges meeting at the inner edge leave a dark seam.
            if (Colors.alpha(b.background) != 0) {
                val inset = if (bw > 0f && Colors.alpha(bc) == 255) 0f else bw
                add(ctx, RoundedRectState(pose, x, y, w, h, b.background, b.radii, inset, scissor))
            }
            if (bw > 0f && Colors.alpha(bc) != 0) {
                add(ctx, RoundedRectState(pose, x, y, w, h, bc, b.radii, -bw, scissor))
            }
            return
        }

        // Different widths/colors per side: rounded background under the border (like background-clip: border-box),
        // then one SDF quad per side that bends around the corners like in browsers (see SideBorders).
        if (Colors.alpha(b.background) != 0) {
            add(ctx, RoundedRectState(pose, x, y, w, h, b.background, b.radii, 0f, scissor))
        }
        if (SideBorders.fits(b.borders)) {
            for (side in 0 until 4) {
                val c = b.borderColors[side]
                if (b.borders[side] <= 0f || Colors.alpha(c) == 0) continue
                add(ctx, RoundedRectState(pose, x, y, w, h, c, b.radii, SideBorders.pack(b.borders, side), scissor))
            }
            return
        }
        // Wider borders: one straight strip per side that stops where a rounded corner begins.
        val (tl, tr, br, bl) = b.radii.toList()
        val x0 = x
        val y0 = y
        val x1 = x + w
        val y1 = y + h
        fun strip(side: Int, sx0: Float, sy0: Float, sx1: Float, sy1: Float) {
            val c = b.borderColors[side]
            if (b.borders[side] <= 0f || Colors.alpha(c) == 0 || sx1 <= sx0 || sy1 <= sy0) return
            add(ctx, RoundedRectState(pose, sx0, sy0, sx1 - sx0, sy1 - sy0, c, NO_RADII, 0f, scissor))
        }
        strip(0, x0 + tl, y0, x1 - tr, y0 + b.borders[0])
        strip(2, x0 + bl, y1 - b.borders[2], x1 - br, y1)
        strip(3, x0, y0 + maxOf(tl, b.borders[0]), x0 + b.borders[3], y1 - maxOf(bl, b.borders[2]))
        strip(1, x1 - b.borders[1], y0 + maxOf(tr, b.borders[0]), x1, y1 - maxOf(br, b.borders[2]))
    }

    private val NO_RADII = FloatArray(4)

    // ---- text --------------------------------------------------------------------------------------------------

    private fun drawText(ctx: GuiGraphicsExtractor, t: PaintCommand.Text) {
        if (Colors.alpha(t.color) == 0) return
        if (t.style.obfuscated) {
            drawObfuscated(ctx, t)
            return
        }
        if (t.style.letterSpacing != 0f) {
            // letter-spacing: each grapheme on its own, followed by the spacing (matches LetterSpacing's measuring).
            val plain = t.style.copy(letterSpacing = 0f)
            var x = t.x
            for (g in LetterSpacing.graphemes(t.text)) {
                drawText(ctx, PaintCommand.Text(x, t.y, g, plain, t.color, t.alpha))
                x += FontManager.width(g, plain) + t.style.letterSpacing
            }
            return
        }
        // The first shadow is on top, so drawn last
        val shadows = t.style.shadows.asReversed()
        var x = t.x
        for (seg in FontManager.segments(t.text, t.style)) {
            val font = seg.font
            if (font == null) {
                x += drawVanillaText(ctx, seg.text, t, x)
            } else {
                flushText(ctx)
                for (shadow in shadows) {
                    val sc = Colors.withOpacity(shadow.color as? Int ?: t.color, t.alpha)
                    drawTtf(ctx, seg.text, font, t, x + shadow.offsetX, t.y + shadow.offsetY, sc)
                }
                x += drawTtf(ctx, seg.text, font, t, x, t.y, t.color)
            }
        }
    }

    /**
     * `§k`: every character is replaced by a random one of about the same width, centered in the real character's
     * place, so the text keeps its measured size. The characters change every [OBFUSCATED_MS].
     */
    private fun drawObfuscated(ctx: GuiGraphicsExtractor, t: PaintCommand.Text) {
        val plain = t.style.copy(obfuscated = false, letterSpacing = 0f)
        val slot = System.currentTimeMillis() / OBFUSCATED_MS
        var x = t.x
        for ((i, g) in LetterSpacing.graphemes(t.text).withIndex()) {
            val w = FontManager.width(g, plain)
            if (!g.isBlank()) {
                var seed = slot * 0x9E3779B97F4A7C15uL.toLong() + i * 0x632BE59BD9B4E019L + t.x.toBits() * 31L + t.y.toBits()
                var best = OBFUSCATED_CHARS[0].toString()
                var bestDiff = Float.MAX_VALUE
                repeat(4) {
                    seed = seed * 6364136223846793005L + 1442695040888963407L
                    val c = OBFUSCATED_CHARS[((seed ushr 33) % OBFUSCATED_CHARS.length).toInt()].toString()
                    val diff = abs(FontManager.width(c, plain) - w)
                    if (diff < bestDiff) {
                        best = c
                        bestDiff = diff
                    }
                }
                val rx = x + (w - FontManager.width(best, plain)) / 2f
                drawText(ctx, PaintCommand.Text(rx, t.y, best, plain, t.color, t.alpha))
            }
            x += w + t.style.letterSpacing
        }
    }

    private const val OBFUSCATED_MS = 50L
    private const val OBFUSCATED_CHARS = "ABCDEFGHJKLMNOPQRSTUVWXYZabcdeghknopqrsuvwxyz0123456789#$%&?"

    /**
     * Draws with the Minecraft font; returns the advance in GUI px. A single shadow is Minecraft's own text shadow (as
     * before), several are drawn as copies of the text in their color and offset, e.g. for an outline.
     */
    private fun drawVanillaText(ctx: GuiGraphicsExtractor, text: String, t: PaintCommand.Text, x: Float): Float {
        val shadows = t.style.shadows
        if (shadows.size > 1) {
            for (shadow in shadows.asReversed()) {
                val sc = Colors.withOpacity(shadow.color as? Int ?: t.color, t.alpha)
                drawVanillaRun(ctx, text, t, x + shadow.offsetX, t.y + shadow.offsetY, sc, false)
            }
        }
        drawVanillaRun(ctx, text, t, x, t.y, t.color, shadows.size == 1)
        return VanillaFont.width(text, t.style)
    }

    /**
     * Minecraft-font runs waiting to be added as one text element ([flushText]): every text element costs Minecraft a
     * search through the GUI layers, so the runs of a HUD that follow each other (same pose, size and clip) share one.
     */
    private val textRuns = ArrayList<Font.PreparedText>()
    private val textSequences = ArrayList<FormattedCharSequence>()
    private val textPose = Matrix3x2f()

    /** [textPose] with [textScale], the way the text is drawn. */
    private val fontPose = Matrix3x2f()
    private var textScale = 1f
    private var textScissor: ScreenRectangle? = null

    private fun drawVanillaRun(ctx: GuiGraphicsExtractor, text: String, t: PaintCommand.Text, x: Float, y: Float, color: Int, shadow: Boolean) {
        if (Colors.alpha(color) == 0) return
        val scale = VanillaFont.scale(t.style)
        val pose = ctx.pose()
        val scissor = ctx.scissorStack.peek()
        if (textRuns.isNotEmpty() && (scale != textScale || scissor != textScissor || !samePose(pose, textPose))) flushText(ctx)
        if (textRuns.isEmpty()) {
            textPose.set(pose)
            textScale = scale
            fontPose.set(pose).scale(scale, scale)
            textScissor = scissor
        }
        // y is the top of the style's ascent; the Minecraft font's baseline is 7px below its top at scale 1.
        val ascent = FontManager.metrics(t.style).ascent
        val sequence = VanillaFont.sequence(text, t.style)
        textSequences += sequence
        // Glyphs prepared in an earlier frame, already at their place in the (scaled) font space.
        textRuns += VanillaFont.prepared(sequence, color, shadow, x / scale, (y + ascent) / scale - 7f, fontPose)
    }

    private fun samePose(a: Matrix3x2f, b: Matrix3x2f) =
        a.m00 == b.m00 && a.m01 == b.m01 && a.m10 == b.m10 && a.m11 == b.m11 && a.m20 == b.m20 && a.m21 == b.m21

    /** Adds the collected Minecraft-font runs as one text element (like `ctx.text`, through `GuiRenderState.addText`, so
     * mods hooking it, e.g. Gnetum, see the text as usual). */
    private fun flushText(ctx: GuiGraphicsExtractor) {
        if (textRuns.isEmpty()) return
        val runs = if (textRuns.size == 1) textRuns[0] else TextRuns(textRuns.toTypedArray())
        val sequence = if (textSequences.size == 1) textSequences[0] else FormattedCharSequence.composite(ArrayList(textSequences))
        textRuns.clear()
        textSequences.clear()
        val pose = Matrix3x2f(textPose)
        if (textScale != 1f) pose.scale(textScale, textScale)
        val scissor = textScissor
        val state = GuiTextRenderState(Minecraft.getInstance().font, sequence, pose, 0, 0, -1, 0, false, false, scissor)
        state.preparedText = runs
        // ensurePrepared only sets the bounds when it prepares the text itself; without bounds the text is dropped.
        state.bounds = runs.bounds()?.transformMaxBounds(pose)?.let { if (scissor != null) scissor.intersection(it) else it }
        ctx.guiRenderState.addText(state)
        vanillaDrew()
    }

    /** Several prepared runs drawn as one text, in order. */
    private class TextRuns(private val runs: Array<Font.PreparedText>) : Font.PreparedText {
        private val bounds: ScreenRectangle? = run {
            var x0 = Int.MAX_VALUE
            var y0 = Int.MAX_VALUE
            var x1 = Int.MIN_VALUE
            var y1 = Int.MIN_VALUE
            for (r in runs) {
                val b = r.bounds() ?: continue
                x0 = minOf(x0, b.left()); y0 = minOf(y0, b.top()); x1 = maxOf(x1, b.right()); y1 = maxOf(y1, b.bottom())
            }
            if (x0 > x1) null else ScreenRectangle(x0, y0, x1 - x0, y1 - y0)
        }

        override fun visit(visitor: Font.GlyphVisitor) {
            for (r in runs) r.visit(visitor)
        }

        override fun bounds(): ScreenRectangle? = bounds
    }

    /** Draws TTF glyphs snapped to physical pixels; returns the advance in GUI px. */
    private fun drawTtf(ctx: GuiGraphicsExtractor, text: String, font: TrueTypeFont, t: PaintCommand.Text, x: Float, y: Float, color: Int): Float {
        val gui = FontManager.guiScale()
        val basePx = FontManager.pixelSize(t.style)
        if (Colors.alpha(color) == 0) return FontManager.ttfWidth(text, font, basePx, t.style.tabularNums) / gui
        // Rotated/skewed text (drawn through a matrix) is rasterized larger and sampled linearly, so its edges stay
        // smooth instead of stair-stepping; axis-aligned text stays pixel-exact.
        val xf = transform
        val oversample = if (xf == null) 1f else (2f * maxOf(1f, xf.scaleX, xf.scaleY)).coerceAtMost(4f)
        val px = (basePx * oversample).roundToInt().coerceAtLeast(1)
        val scale = gui * px / basePx
        val metrics = font.metrics(px)
        // Glyph positions are whole physical pixels from the (rounded) pen start, so the run can be reused anywhere.
        val penX = (x * scale).roundToInt().toFloat()
        val baseline = (y * scale + metrics.ascent).roundToInt().toFloat()
        val linear = xf != null
        val run = glyphRun(text, font, px, scale, t.style.tabularNums)
        val advance = run.advancePx / scale
        if (run.pages.isEmpty()) return advance
        val x1 = x + advance
        val y1 = y + metrics.lineHeight / scale
        val pose = Matrix3x2f(ctx.pose())
        val scissor = ctx.scissorStack.peek()
        val bounds = ScreenRectangle(
            floor(x).toInt(), floor(y).toInt(),
            (ceil(x1) - floor(x)).toInt().coerceAtLeast(1), (ceil(y1) - floor(y)).toInt().coerceAtLeast(1),
        )
        for (p in run.pages.indices) {
            beforeQuad(ctx, run.pages[p].id, x, y, x1, y1)
            add(ctx, TextRunState(pose, run.pages[p], run.quads[p], color, scissor, bounds, linear, penX / scale, baseline / scale))
        }
        return advance
    }

    /** Glyph quads of [text] per atlas page, relative to the pen start and baseline (GUI px), and the advance (physical px). */
    private class GlyphRun(val pages: Array<GlyphAtlas.Page>, val quads: Array<FloatArray>, val advancePx: Float)

    private data class RunKey(val text: String, val font: TrueTypeFont, val px: Int, val scale: Float, val tabular: Boolean)

    /** Runs drawn recently: unchanged text is not laid out glyph by glyph again every frame. */
    private val glyphRuns = object : LinkedHashMap<RunKey, GlyphRun>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RunKey, GlyphRun>?) = size > 2048
    }
    private var glyphRunsGeneration = -1

    private fun glyphRun(text: String, font: TrueTypeFont, px: Int, scale: Float, tabular: Boolean): GlyphRun {
        if (glyphRunsGeneration != GlyphAtlas.generation) {
            glyphRuns.clear()
            glyphRunsGeneration = GlyphAtlas.generation
        }
        return glyphRuns.getOrPut(RunKey(text, font, px, scale, tabular)) {
            val byPage = LinkedHashMap<GlyphAtlas.Page, FloatArrayBuilder>()
            var pen = 0f
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                val g = GlyphAtlas.glyph(font, px, cp)
                val advance = font.advance(cp, px, tabular)
                if (g.page != null) {
                    // A narrow tabular digit sits in the middle of its room, on whole pixels.
                    val gx = pen + g.left + ((advance - font.advance(cp, px)) / 2f).roundToInt()
                    val gy = -g.top.toFloat()
                    byPage.getOrPut(g.page) { FloatArrayBuilder() }.add(
                        gx / scale, gy / scale, (gx + g.width) / scale, (gy + g.height) / scale, g.u0, g.v0, g.u1, g.v1,
                    )
                }
                pen += advance
            }
            GlyphRun(byPage.keys.toTypedArray(), byPage.values.map { it.toArray() }.toTypedArray(), pen)
        }
    }

    private class FloatArrayBuilder {
        private var data = FloatArray(64)
        private var size = 0
        fun add(vararg v: Float) {
            if (size + v.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + v.size))
            v.copyInto(data, size)
            size += v.size
        }

        fun toArray() = data.copyOf(size)
    }

    // ---- images ------------------------------------------------------------------------------------------------

    private fun drawImage(ctx: GuiGraphicsExtractor, img: PaintCommand.Image) {
        val entry = Images.entry(img.src) ?: return
        if (img.width <= 0f || img.height <= 0f || entry.width <= 0f || entry.height <= 0f) return
        val nw = entry.width
        val nh = entry.height

        // object-fit: destination rect on screen and the visible part of the source image (in natural px).
        var dx = img.x
        var dy = img.y
        var dw = img.width
        var dh = img.height
        var sx = 0f
        var sy = 0f
        var sw = nw
        var sh = nh
        when (img.fit) {
            ObjectFit.FILL -> {}
            ObjectFit.CONTAIN, ObjectFit.SCALE_DOWN -> {
                var s = minOf(img.width / nw, img.height / nh)
                if (img.fit == ObjectFit.SCALE_DOWN) s = minOf(s, 1f)
                dw = nw * s; dh = nh * s
                dx += (img.width - dw) / 2f; dy += (img.height - dh) / 2f
            }
            ObjectFit.COVER -> {
                val s = maxOf(img.width / nw, img.height / nh)
                sw = img.width / s; sh = img.height / s
                sx = (nw - sw) / 2f; sy = (nh - sh) / 2f
            }
            ObjectFit.NONE -> {
                dw = minOf(nw, img.width); dh = minOf(nh, img.height)
                sw = dw; sh = dh
                sx = (nw - sw) / 2f; sy = (nh - sh) / 2f
                dx += (img.width - dw) / 2f; dy += (img.height - dh) / 2f
            }
        }

        // SVGs are rasterized so that the whole image maps 1:1 to physical pixels at this size.
        val fullW = Images.physical(dw * nw / sw)
        val fullH = Images.physical(dh * nh / sh)
        val round = img.radii[0] > 0f || img.radii[1] > 0f || img.radii[2] > 0f || img.radii[3] > 0f
        val tex = if (img.filters.isEmpty()) {
            if (img.smooth || round) Images.ownTexture(entry, fullW, fullH, img.color) else Images.texture(entry, fullW, fullH, img.color)
        } else {
            // A drop-shadow silhouette of an image that can't be filtered must not draw the image itself.
            Images.filtered(entry, fullW, fullH, img.color, img.filters)
                ?: if (img.filters.any { it is ImageOp.Silhouette }) null else Images.texture(entry, fullW, fullH, img.color)
        } ?: return
        val pad = tex.pad
        // Own corners of a blurred image blur with it, only a rounded box around it still cuts it.
        val rounded = round && (pad == 0 || img.round != null)
        val tx = (tex.width - 2 * pad) / nw
        val ty = (tex.height - 2 * pad) / nh
        val u = sx * tx
        val v = sy * ty
        var regionW = maxOf(1, (sw * tx).roundToInt())
        var regionH = maxOf(1, (sh * ty).roundToInt())
        if (pad > 0) {
            // A blurred image paints beyond its box: the region grows by the padding on every side.
            val gx = dw / regionW
            val gy = dh / regionH
            dx -= pad * gx; dy -= pad * gy
            dw += 2 * pad * gx; dh += 2 * pad * gy
            regionW += 2 * pad; regionH += 2 * pad
        }

        val color = Colors.withOpacity(Colors.WHITE, img.alpha)
        // A blurred image can be smaller than its place, see Images.filtered.
        val smooth = img.smooth || pad > 0
        val own = if (smooth || rounded) DynamicImageTexture.get(tex.id) else null
        if (own != null && rounded) {
            beforeQuad(ctx, RoundKey(tex.id, smooth), dx, dy, dx + dw, dy + dh)
            val box = img.round ?: Rect(img.x, img.y, img.width, img.height)
            add(ctx, RoundedImageState(
                Matrix3x2f(ctx.pose()), own, dx, dy, dw, dh,
                u / tex.width, v / tex.height, (u + regionW) / tex.width, (v + regionH) / tex.height,
                box, img.radii, color, ctx.scissorStack.peek(), screenBounds(dx, dy, dw, dh), smooth,
            ))
            return
        }
        if (own != null) {
            beforeQuad(ctx, SmoothKey(tex.id), dx, dy, dx + dw, dy + dh)
            val quad = floatArrayOf(
                dx, dy, dx + dw, dy + dh,
                u / tex.width, v / tex.height, (u + regionW) / tex.width, (v + regionH) / tex.height,
            )
            add(ctx, ImageQuadState(Matrix3x2f(ctx.pose()), own, quad, 1, color, ctx.scissorStack.peek(), screenBounds(dx, dy, dw, dh), true))
            return
        }
        beforeQuad(ctx, tex.id, dx, dy, dx + dw, dy + dh)
        val pose = ctx.pose()
        pose.pushMatrix()
        pose.translate(dx, dy)
        pose.scale(dw / regionW, dh / regionH)
        ctx.blit(GuiPipelines.GUI_TEXTURED, tex.id, 0, 0, u, v, regionW, regionH, regionW, regionH, tex.width, tex.height, color)
        pose.popMatrix()
        vanillaDrew()
    }

    /** Batch key of a linearly sampled texture: it must not share a batch with the same texture sampled nearest. */
    private data class SmoothKey(val id: Any)

    /** Batch key of a rounded image: its own pipeline, so it never shares a batch with plain quads of the texture. */
    private data class RoundKey(val id: Any, val smooth: Boolean)

    private fun screenBounds(x: Float, y: Float, w: Float, h: Float) = ScreenRectangle(
        floor(x).toInt(), floor(y).toInt(),
        (ceil(x + w) - floor(x)).toInt().coerceAtLeast(1), (ceil(y + h) - floor(y)).toInt().coerceAtLeast(1),
    )

    // ---- border images -----------------------------------------------------------------------------------------

    /** The cut parts of one border image: [count] quads in [quads], see [ImageQuadState]. */
    private class BorderQuads(val quads: FloatArray, val count: Int)

    /**
     * `border-image`: nine parts of one texture in one batch. The parts are cut once per command and cached on it, so a
     * display list that is drawn again costs one state per frame. SVGs are rasterized at the biggest corner scale.
     */
    private fun drawBorderImage(ctx: GuiGraphicsExtractor, b: PaintCommand.BorderImage) {
        val entry = Images.entry(b.src) ?: return
        val nw = entry.width
        val nh = entry.height
        if (nw <= 0f || nh <= 0f || b.width <= 0f || b.height <= 0f) return
        var k = 1f
        for (i in 0..3) if (b.slices[i] > 0f) k = maxOf(k, b.widths[i] / b.slices[i])
        val tex = Images.ownTexture(entry, Images.physical(nw * k), Images.physical(nh * k), b.color) ?: return
        val own = DynamicImageTexture.get(tex.id) ?: return
        val parts = b.drawCache as? BorderQuads ?: BorderSlicer.cut(b, nw, nh).also { b.drawCache = it }
        if (parts.count == 0) return
        val key: Any = if (b.smooth) SmoothKey(tex.id) else tex.id
        beforeQuad(ctx, key, b.x, b.y, b.x + b.width, b.y + b.height)
        val color = Colors.withOpacity(Colors.WHITE, b.alpha)
        add(ctx, ImageQuadState(Matrix3x2f(ctx.pose()), own, parts.quads, parts.count, color, ctx.scissorStack.peek(),
            screenBounds(b.x, b.y, b.width, b.height), b.smooth))
    }

    /**
     * Cuts a border image into quads like CSS. Corners scale to their border widths. The top and bottom edges keep the height
     * of their border and repeat along x, the side edges repeat along y. The middle takes the scale of the top (or bottom) edge
     * across and of the left (or right) edge down. Tiles cut by the area edge get the matching part of the image.
     */
    private object BorderSlicer {
        private const val MAX_TILES = 256
        private val xs = FloatArray(MAX_TILES * 2)
        private val ys = FloatArray(MAX_TILES * 2)
        private var out = FloatArray(9 * 8)
        private var count = 0

        fun cut(b: PaintCommand.BorderImage, nw: Float, nh: Float): BorderQuads {
            val s = b.slices
            val w = b.widths
            val sx = floatArrayOf(0f, s[3], nw - s[1], nw)
            val sy = floatArrayOf(0f, s[0], nh - s[2], nh)
            val dx = floatArrayOf(b.x, b.x + w[3], b.x + b.width - w[1], b.x + b.width)
            val dy = floatArrayOf(b.y, b.y + w[0], b.y + b.height - w[2], b.y + b.height)
            val acrossScale = scale(dy[1] - dy[0], s[0]) ?: scale(dy[3] - dy[2], s[2])
            val downScale = scale(dx[1] - dx[0], s[3]) ?: scale(dx[3] - dx[2], s[1])
            count = 0
            for (row in 0..2) for (col in 0..2) {
                if (row == 1 && col == 1 && !b.fill) continue
                val srcW = sx[col + 1] - sx[col]
                val srcH = sy[row + 1] - sy[row]
                val dstW = dx[col + 1] - dx[col]
                val dstH = dy[row + 1] - dy[row]
                if (srcW <= 0f || srcH <= 0f || dstW <= 0f || dstH <= 0f) continue
                val modeX = if (col == 1) b.repeatX else ImageRepeat.STRETCH
                val modeY = if (row == 1) b.repeatY else ImageRepeat.STRETCH
                val tileW = if (col != 1) dstW else srcW * ((if (row == 1) acrossScale else scale(dstH, srcH)) ?: (dstW / srcW))
                val tileH = if (row != 1) dstH else srcH * ((if (col == 1) downScale else scale(dstW, srcW)) ?: (dstH / srcH))
                val nx = spans(modeX, dx[col], dstW, tileW, xs)
                val ny = spans(modeY, dy[row], dstH, tileH, ys)
                for (j in 0 until ny) for (i in 0 until nx) {
                    tile(xs[i * 2], xs[i * 2 + 1], dx[col], dx[col] + dstW, sx[col], srcW, nw,
                        ys[j * 2], ys[j * 2 + 1], dy[row], dy[row] + dstH, sy[row], srcH, nh)
                }
            }
            return BorderQuads(out.copyOf(count * 8), count)
        }

        private fun scale(dst: Float, src: Float) = if (src > 0f && dst > 0f) dst / src else null

        /** Tile starts and sizes along one axis into [into], returns how many. */
        private fun spans(mode: ImageRepeat, start: Float, length: Float, tile: Float, into: FloatArray): Int {
            if (mode == ImageRepeat.STRETCH || tile <= 0f) {
                into[0] = start; into[1] = length
                return 1
            }
            var size = tile
            var first: Float
            var gap = 0f
            var n: Int
            when (mode) {
                ImageRepeat.ROUND -> {
                    n = maxOf(1, Math.round(length / tile))
                    size = length / n
                    first = start
                }
                ImageRepeat.SPACE -> {
                    n = (length / tile).toInt()
                    if (n == 0) return 0
                    gap = (length - n * tile) / (n + 1)
                    first = start + gap
                }
                else -> {
                    var p = start + (length - tile) / 2f
                    if (p > start) p -= kotlin.math.ceil((p - start) / tile) * tile
                    first = p
                    n = kotlin.math.ceil((start + length - p) / tile).toInt()
                }
            }
            n = n.coerceAtMost(MAX_TILES)
            for (i in 0 until n) {
                into[i * 2] = first + i * (size + gap)
                into[i * 2 + 1] = size
            }
            return n
        }

        /** One tile clipped to its cell, with the matching part of the source slice. */
        private fun tile(
            x: Float, w: Float, cellX0: Float, cellX1: Float, srcX: Float, srcW: Float, nw: Float,
            y: Float, h: Float, cellY0: Float, cellY1: Float, srcY: Float, srcH: Float, nh: Float,
        ) {
            val x0 = maxOf(x, cellX0)
            val x1 = minOf(x + w, cellX1)
            val y0 = maxOf(y, cellY0)
            val y1 = minOf(y + h, cellY1)
            if (x1 <= x0 || y1 <= y0) return
            if (out.size < (count + 1) * 8) out = out.copyOf(out.size * 2)
            val o = count * 8
            out[o] = x0; out[o + 1] = y0; out[o + 2] = x1; out[o + 3] = y1
            out[o + 4] = (srcX + srcW * (x0 - x) / w) / nw
            out[o + 5] = (srcY + srcH * (y0 - y) / h) / nh
            out[o + 6] = (srcX + srcW * (x1 - x) / w) / nw
            out[o + 7] = (srcY + srcH * (y1 - y) / h) / nh
            count++
        }
    }

    // ---- replaced content --------------------------------------------------------------------------------------

    private fun drawReplaced(ctx: GuiGraphicsExtractor, cmd: PaintCommand.Replaced) {
        val el = cmd.element
        if (el.tagName == "item") {
            val stack = el.getAttribute("stack") as? ItemStack ?: return
            val pose = ctx.pose()
            pose.pushMatrix()
            pose.translate(cmd.x, cmd.y)
            pose.scale(cmd.width / 16f, cmd.height / 16f)
            snapToPixels(pose)
            ctx.item(stack, 0, 0)
            if (el.getAttribute("decorations") == true) ctx.itemDecorations(Minecraft.getInstance().font, stack, 0, 0)
            pose.popMatrix()
        } else if (el.tagName == "entity") {
            drawEntity(ctx, cmd)
        } else if (el.tagName == "player-head") {
            drawPlayerHead(ctx, cmd)
        }
    }

    /**
     * Minecraft blits GUI items from one shared atlas with nearest sampling. Drawn at a fractional position or size, the
     * edge pixels of the quad pick up the neighbouring slot (a thin line under or beside the item), so an unrotated
     * item is moved and sized onto whole screen pixels.
     */
    private fun snapToPixels(pose: Matrix3x2f) {
        if (pose.m01 != 0f || pose.m10 != 0f || pose.m00 <= 0f || pose.m11 <= 0f) return
        val px = Minecraft.getInstance().window.guiScale.toFloat().coerceAtLeast(1f)
        pose.m00 = (pose.m00 * px * 16f).roundToInt().coerceAtLeast(1) / (px * 16f)
        pose.m11 = (pose.m11 * px * 16f).roundToInt().coerceAtLeast(1) / (px * 16f)
        pose.m20 = (pose.m20 * px).roundToInt() / px
        pose.m21 = (pose.m21 * px).roundToInt() / px
    }

    /** Profiles of `player-head` elements by their `player` value, so the skin cache sees the same profile every frame. */
    private val headProfiles = object : LinkedHashMap<Any, ResolvableProfile>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, ResolvableProfile>) = size > 256
    }

    private const val HEAD_RETRY_MS = 5_000L
    private const val HEAD_RETRY_MAX_MS = 120_000L

    /** Least time between two lookups of any heads, so a list of heads asks Mojang at most once a second. */
    private const val HEAD_LOOKUP_GAP_MS = 1_000L

    /** When the next lookup of a head may run and how long the one after waits, by uuid. */
    private class HeadRetry(var at: Long, var wait: Long)

    // The heads drawn last, the ones that scrolled out of view or closed with their screen fall out
    private val headRetries = object : LinkedHashMap<UUID, HeadRetry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, HeadRetry>) = size > 256
    }

    /** True while a lookup runs; only one at a time, for every head together. */
    private var headLookupRunning = false

    /** When the next lookup of any head may run: after [HEAD_LOOKUP_GAP_MS], or later while Mojang refuses them. */
    private var nextHeadLookupAt = 0L

    /** How long every head waits after a refused lookup, doubles with each one in a row. */
    private var headPauseMs = HEAD_RETRY_MS

    // Mojang always sends a textures property, even for players with the default skin, so without one the lookup failed
    private fun lookupFailed(lookup: CompletableFuture<Optional<PlayerSkinRenderCache.RenderInfo>>): Boolean {
        if (!lookup.isDone) return false
        val info = runCatching { lookup.getNow(null) }.getOrNull()?.orElse(null) ?: return true
        return info.gameProfile().properties().get("textures").isEmpty()
    }

    /**
     * Mojang only answers so many skin lookups a minute and Minecraft keeps a failed one while it is drawn, so the head
     * would keep the default skin. It asks Mojang again itself, waiting longer after each failure, but only while the
     * head is drawn and with one lookup at a time for all heads. A refused lookup pauses every head, so the retries
     * themselves don't keep Mojang's limit reached.
     */
    private fun retryHead(uuid: UUID) {
        val now = System.currentTimeMillis()
        val retry = headRetries.getOrPut(uuid) { HeadRetry(now, HEAD_RETRY_MS) }
        if (headLookupRunning || now < nextHeadLookupAt || now < retry.at) return
        headLookupRunning = true
        val mc = Minecraft.getInstance()
        val fetch = { runCatching { mc.services().sessionService().fetchProfile(uuid, false)?.profile() }.getOrNull() }
        CompletableFuture.supplyAsync(fetch, Util.nonCriticalIoPool())
            .thenAcceptAsync({ profile ->
                headLookupRunning = false
                val done = System.currentTimeMillis()
                if (profile != null && !profile.properties().get("textures").isEmpty()) {
                    headProfiles[uuid] = ResolvableProfile.createResolved(profile)
                    headRetries.remove(uuid)
                    headPauseMs = HEAD_RETRY_MS
                    nextHeadLookupAt = done + HEAD_LOOKUP_GAP_MS
                } else {
                    retry.at = done + retry.wait
                    retry.wait = (retry.wait * 2).coerceAtMost(HEAD_RETRY_MAX_MS)
                    nextHeadLookupAt = done + headPauseMs
                    headPauseMs = (headPauseMs * 2).coerceAtMost(HEAD_RETRY_MAX_MS)
                }
            }, mc)
    }

    /** Draws the face (and hat layer) of a skin, scaled to the element's box like the player list does. */
    private fun drawPlayerHead(ctx: GuiGraphicsExtractor, cmd: PaintCommand.Replaced) {
        val el = cmd.element
        if (cmd.width <= 0f || cmd.height <= 0f) return
        val skin = when (val player = el.getAttribute("player")) {
            is AbstractClientPlayer -> player.skin
            null -> return
            else -> {
                val profile = headProfiles.getOrPut(player) {
                    when (player) {
                        is ResolvableProfile -> player
                        is GameProfile -> ResolvableProfile.createResolved(player)
                        is UUID -> ResolvableProfile.createUnresolved(player)
                        else -> ResolvableProfile.createUnresolved(player.toString())
                    }
                }
                val cache = Minecraft.getInstance().playerSkinRenderCache()
                if (player is UUID && lookupFailed(cache.lookup(profile))) retryHead(player)
                cache.getOrDefault(profile).playerSkin()
            }
        }
        beforeQuad(ctx, skin.body().texturePath(), cmd.x, cmd.y, cmd.x + cmd.width, cmd.y + cmd.height)
        val pose = ctx.pose()
        pose.pushMatrix()
        pose.translate(cmd.x, cmd.y)
        pose.scale(cmd.width / 8f, cmd.height / 8f)
        val color = Colors.withOpacity(Colors.WHITE, cmd.alpha)
        PlayerFaceExtractor.extractRenderState(ctx, skin.body().texturePath(), 0, 0, 8, el.getAttribute("hat") == true, false, color)
        pose.popMatrix()
    }

    /**
     * Draws an entity like the player model in the inventory, centered in and scaled to fit the element's box. The
     * element's opacity and its `glow` color are applied by [EntityEffects].
     * Inspired by SkyHanni's `FakePlayerRenderable` (https://github.com/hannibal002/SkyHanni).
     */
    private fun drawEntity(ctx: GuiGraphicsExtractor, cmd: PaintCommand.Replaced) {
        val el = cmd.element
        val entity = el.getAttribute("entity") as? LivingEntity ?: return
        if (cmd.width <= 0f || cmd.height <= 0f || cmd.alpha <= 0f) return
        // Minecraft renders entities as a picture-in-picture at absolute GUI coordinates and ignores the pose, so the
        // box is mapped through it here (own screen scale, scale()/rotate() transforms). Rotated boxes use their
        // bounding box; the entity itself stays upright.
        val pose = ctx.pose()
        val corners = listOf(cmd.x to cmd.y, cmd.x + cmd.width to cmd.y, cmd.x to cmd.y + cmd.height, cmd.x + cmd.width to cmd.y + cmd.height)
            .map { (x, y) -> pose.transformPosition(x, y, Vector2f()) }
        val x1 = r(corners.minOf { it.x })
        val y1 = r(corners.minOf { it.y })
        val x2 = r(corners.maxOf { it.x })
        val y2 = r(corners.maxOf { it.y })
        if (x2 <= x1 || y2 <= y1) return
        val k = sqrt(abs(pose.determinant()))
        // The renderer centers the bounding box; leave room for limbs and the head turning (vanilla: 30 in a 49×70 box).
        val fit = k * minOf(cmd.height * 0.85f / entity.bbHeight, cmd.width * 0.85f / (entity.bbWidth + 0.5f))
        val size = (fit * ((el.getAttribute("scale") as? Float) ?: 1f)).roundToInt()
        if (size <= 0) return
        // Vanilla turns the entity towards (lookAtX, lookAtY) relative to the box center.
        val lookAt = if (el.getAttribute("followmouse") == true) {
            Vector2f(mouseX.toFloat(), mouseY.toFloat())
        } else {
            Vector2f(cmd.x + cmd.width / 2f + ((el.getAttribute("lookx") as? Float) ?: 0f), cmd.y + cmd.height / 2f + ((el.getAttribute("looky") as? Float) ?: 0f))
        }
        pose.transformPosition(lookAt)
        pose.pushMatrix()
        pose.identity()
        //#if MC >= 26.4
        //$$ extractEntityLookingAt(ctx, x1, y1, x2, y2, size.toFloat(), 0.0625f, lookAt.x, lookAt.y, entity)
        //#else
        InventoryScreen.extractEntityInInventoryFollowsMouse(ctx, x1, y1, x2, y2, size, 0.0625f, lookAt.x, lookAt.y, entity)
        //#endif
        pose.popMatrix()
        // Vanilla blits the entity fully opaque and without a glow, so it is swapped for one that has both.
        val glow = el.getAttribute("glow") as? Int
        if (cmd.alpha < 1f || glow != null) EntityEffects.wrapLast(ctx, cmd.alpha, glow)
    }

    //#if MC >= 26.4
    //$$ /**
    //$$  * 26.4's `EntityPortraitWidget.extractEntityInInventoryFollowsMouse` always looks at the real mouse; this is the same
    //$$  * code with the point to look at passed in.
    //$$  */
    //$$ private fun extractEntityLookingAt(
    //$$     ctx: GuiGraphicsExtractor, x1: Int, y1: Int, x2: Int, y2: Int, scale: Float, yOffset: Float,
    //$$     lookX: Float, lookY: Float, entity: LivingEntity,
    //$$ ) {
    //$$     val state = Minecraft.getInstance().entityRenderDispatcher.getRenderer(entity).createRenderState(entity, 1f)
    //$$     state.shadowPieces.clear()
    //$$     state.outlineColor = 0
    //$$     if (state is LivingEntityRenderState) {
    //$$         state.boundingBoxWidth /= state.scale
    //$$         state.boundingBoxHeight /= state.scale
    //$$         state.eyeHeight /= state.scale
    //$$         state.scale = 1f
    //$$     }
    //$$     val pivotY = state.boundingBoxHeight / 2f + yOffset
    //$$     val eyeX = (x1 + x2) / 2f
    //$$     val eyeY = (y1 + y2) / 2f + (pivotY - state.eyeHeight) * scale
    //$$     val yaw = kotlin.math.atan((eyeX - lookX) * 0.025f)
    //$$     val pitch = kotlin.math.atan((eyeY - lookY) * 0.025f)
    //$$     val rotation = Quaternionf().rotateZ(Math.PI.toFloat())
    //$$     val cameraOrientation = Quaternionf().rotateX(pitch * 20f * (Math.PI.toFloat() / 180f))
    //$$     rotation.mul(cameraOrientation)
    //$$     if (state is LivingEntityRenderState) {
    //$$         state.bodyRot = 180f + yaw * 20f
    //$$         state.yRot = yaw * 20f
    //$$         state.xRot = if (state.pose != Pose.FALL_FLYING) -pitch * 20f else 0f
    //$$     }
    //$$     ctx.entity(state, scale, Vector3f(0f, pivotY, 0f), rotation, cameraOrientation, x1, y1, x2, y2)
    //$$ }
    //#endif
}
