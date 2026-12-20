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
import net.sbo.weaveui.fabric.image.DynamicImageTexture
import org.joml.Matrix3x2f

/**
 * Textured quads of one WeaveUI texture in one batch, sampled linearly or nearest.
 * Draws images with `image-rendering: smooth` and the nine parts of a `border-image`.
 */
class ImageQuadState(
    private val pose: Matrix3x2f,
    private val texture: DynamicImageTexture,
    /** x0, y0, x1, y1, u0, v0, u1, v1 per quad: GUI px and texture coordinates from 0 to 1. Shared: never modified. */
    private val quads: FloatArray,
    /** Number of quads in [quads]. */
    private val count: Int,
    private val color: Int,
    private val scissor: ScreenRectangle?,
    bounds: ScreenRectangle,
    private val linear: Boolean,
) : GuiElementRenderState {
    private val bounds: ScreenRectangle? = bounds.transformMaxBounds(pose).let { if (scissor != null) scissor.intersection(it) else it }

    override fun buildVertices(consumer: VertexConsumer) {
        var i = 0
        val end = count * 8
        while (i < end) {
            val x0 = quads[i]; val y0 = quads[i + 1]; val x1 = quads[i + 2]; val y1 = quads[i + 3]
            val u0 = quads[i + 4]; val v0 = quads[i + 5]; val u1 = quads[i + 6]; val v1 = quads[i + 7]
            consumer.addVertexWith2DPose(pose, x0, y0).setUv(u0, v0).setColor(color)
            consumer.addVertexWith2DPose(pose, x0, y1).setUv(u0, v1).setColor(color)
            consumer.addVertexWith2DPose(pose, x1, y1).setUv(u1, v1).setColor(color)
            consumer.addVertexWith2DPose(pose, x1, y0).setUv(u1, v0).setColor(color)
            i += 8
        }
    }

    override fun pipeline(): GuiPipelineRef = GuiPipelines.GUI_TEXTURED
    override fun textureSetup(): TextureSetup =
        TextureSetup.singleTexture(
            texture.textureView,
            if (linear) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR) else texture.sampler,
        )
    override fun scissorArea(): ScreenRectangle? = scissor
    override fun bounds(): ScreenRectangle? = bounds
}
