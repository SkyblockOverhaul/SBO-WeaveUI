package net.sbo.weaveui.fabric.render

//#if MC >= 26.3
//$$ import com.mojang.renderpearl.api.textures.FilterMode
//#else
import com.mojang.blaze3d.textures.FilterMode
//#endif
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.gui.navigation.ScreenRectangle
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.renderer.state.gui.GuiElementRenderState
import net.sbo.weaveui.core.dom.Rect
import net.sbo.weaveui.fabric.image.DynamicImageTexture
import org.joml.Matrix3x2f
import kotlin.math.roundToInt

/**
 * One textured quad cut to the rounded box [box] with [GuiPipelines.ROUNDED_IMAGE]. The quad may be smaller or larger than
 * the box. Every pixel outside the box is dropped, with anti-aliased corners.
 * [u0] to [v1] are texture coordinates from 0 to 1.
 */
class RoundedImageState(
    private val pose: Matrix3x2f,
    private val texture: DynamicImageTexture,
    private val x: Float, private val y: Float, private val w: Float, private val h: Float,
    private val u0: Float, private val v0: Float, private val u1: Float, private val v1: Float,
    box: Rect,
    radii: FloatArray,
    private val color: Int,
    private val scissor: ScreenRectangle?,
    bounds: ScreenRectangle,
    private val linear: Boolean,
) : GuiElementRenderState {
    private val cx = box.x + box.width / 2f
    private val cy = box.y + box.height / 2f
    private val packedA: Int
    private val packedB: Int
    private val half: Float
    private val bounds: ScreenRectangle? = bounds.transformMaxBounds(pose).let { if (scissor != null) scissor.intersection(it) else it }

    init {
        fun enc(r: Float) = (r * 2f).roundToInt().coerceIn(0, 255)
        packedA = enc(radii[0]) or (enc(radii[1]) shl 8)
        packedB = enc(radii[2]) or (enc(radii[3]) shl 8)
        val hx = (box.width * 2f).roundToInt().coerceIn(0, 4095)
        val hy = (box.height * 2f).roundToInt().coerceIn(0, 4095)
        half = (hx + hy * 4096).toFloat()
    }

    override fun buildVertices(consumer: VertexConsumer) {
        vertex(consumer, x, y, u0, v0)
        vertex(consumer, x, y + h, u0, v1)
        vertex(consumer, x + w, y + h, u1, v1)
        vertex(consumer, x + w, y, u1, v0)
    }

    private fun vertex(c: VertexConsumer, px: Float, py: Float, u: Float, v: Float) {
        c.addVertexWith2DPose(pose, px, py)
            .setColor(color)
            .setUv(u, v)
            .setUv1(((px - cx) * 8f).roundToInt().coerceIn(-32767, 32767), ((py - cy) * 8f).roundToInt().coerceIn(-32767, 32767))
            .setUv2(packedA, packedB)
            .setLineWidth(half)
    }

    override fun pipeline(): GuiPipelineRef = GuiPipelines.ROUNDED_IMAGE
    override fun textureSetup(): TextureSetup =
        TextureSetup.singleTexture(
            texture.textureView,
            if (linear) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR) else texture.sampler,
        )
    override fun scissorArea(): ScreenRectangle? = scissor
    override fun bounds(): ScreenRectangle? = bounds
}
