package net.sbo.weaveui.fabric.render

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.gui.render.pip.GuiEntityRenderer
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer
import net.minecraft.client.renderer.state.gui.BlitRenderState
import net.minecraft.client.renderer.state.gui.GuiRenderState
import net.minecraft.client.renderer.state.gui.pip.GuiEntityRenderState
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState
import net.sbo.weaveui.core.css.Colors
import kotlin.math.roundToInt
//#if MC >= 26.3
//$$ import com.mojang.renderpearl.api.textures.FilterMode
//#else
import com.mojang.blaze3d.textures.FilterMode
//#endif
//#if MC >= 26.2
//$$ import net.minecraft.client.renderer.SubmitNodeCollector
//$$ import net.minecraft.client.renderer.entity.EntityRenderDispatcher
//#else
import net.minecraft.client.renderer.MultiBufferSource
//#endif

/**
 * Opacity and glow for the `entity` tag. Minecraft draws an entity in the GUI into a texture of its own (a
 * picture-in-picture) and blits that texture fully opaque. [wrapLast] swaps the entity Minecraft just queued for a
 * [WeaveEntityRenderState], which [WeaveEntityRenderer] blits with the element's opacity and a glow ring around it.
 */
object EntityEffects {
    /** Registers [WeaveEntityRenderer] with Fabric, before Minecraft creates its GUI renderer. */
    fun init() {
        //#if MC >= 26.2
        //$$ PictureInPictureRendererRegistry.register { WeaveEntityRenderer() }
        //#else
        PictureInPictureRendererRegistry.register { context -> WeaveEntityRenderer(context.bufferSource()) }
        //#endif
    }

    /**
     * Gives the entity Minecraft queued last on [ctx] the opacity [alpha] and the [glow] color (ARGB, null for none).
     * Does nothing when the last queued picture-in-picture is not an entity.
     */
    fun wrapLast(ctx: GuiGraphicsExtractor, alpha: Float, glow: Int?) {
        val states = ctx.guiRenderState.current.picturesInPictureStates ?: return
        val last = states.lastOrNull() as? GuiEntityRenderState ?: return
        states[states.lastIndex] = WeaveEntityRenderState(last, alpha, glow ?: 0)
    }
}

/** A vanilla entity picture-in-picture with the opacity [alpha] and the glow color [glow] (ARGB, 0 for none). */
class WeaveEntityRenderState(val vanilla: GuiEntityRenderState, val alpha: Float, val glow: Int) :
    PictureInPictureRenderState by vanilla

/**
 * Renders a [WeaveEntityRenderState] into its texture exactly like vanilla's [GuiEntityRenderer], then blits the
 * texture with the state's opacity. With a glow, [GuiPipelines.ENTITY_GLOW] first draws the ring around the model.
 */
//#if MC >= 26.2
//$$ class WeaveEntityRenderer : PictureInPictureRenderer<WeaveEntityRenderState>() {
//$$     private val vanilla = VanillaEntityRenderer(Minecraft.getInstance().entityRenderDispatcher)
//#else
class WeaveEntityRenderer(buffers: MultiBufferSource.BufferSource) : PictureInPictureRenderer<WeaveEntityRenderState>(buffers) {
    private val vanilla = VanillaEntityRenderer(buffers)
//#endif

    override fun getRenderStateClass(): Class<WeaveEntityRenderState> = WeaveEntityRenderState::class.java

    //#if MC >= 26.2
    //$$ override fun renderToTexture(state: WeaveEntityRenderState, pose: PoseStack, collector: SubmitNodeCollector) {
    //$$     vanilla.render(state.vanilla, pose, collector)
    //$$ }
    //#else
    override fun renderToTexture(state: WeaveEntityRenderState, pose: PoseStack) {
        vanilla.render(state.vanilla, pose)
    }
    //#endif

    /** Like [GuiEntityRenderer]: the entity stands in the middle of its texture. */
    override fun getTranslateY(height: Int, guiScale: Int): Float = height / 2f

    override fun getTextureLabel(): String = "weaveui entity"

    override fun blitTexture(state: WeaveEntityRenderState, guiState: GuiRenderState) {
        val view = textureView ?: return
        val setup = TextureSetup.singleTexture(view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST))
        if (state.glow != 0) blit(guiState, state, GuiPipelines.ENTITY_GLOW, setup, Colors.withOpacity(state.glow, state.alpha))
        // The texture holds premultiplied colors, so every channel is scaled by the opacity.
        val a = (state.alpha * 255f).roundToInt().coerceIn(0, 255)
        blit(guiState, state, GuiPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA, setup, (a shl 24) or (a shl 16) or (a shl 8) or a)
    }

    private fun blit(guiState: GuiRenderState, state: WeaveEntityRenderState, pipeline: GuiPipelineRef, setup: TextureSetup, color: Int) {
        guiState.addBlitToCurrentLayer(
            BlitRenderState(
                pipeline, setup, state.pose(), state.x0(), state.y0(), state.x1(), state.y1(),
                0f, 1f, 1f, 0f, color, state.scissorArea(), null,
            ),
        )
    }

    override fun close() {
        super.close()
        vanilla.close()
    }
}

/** Vanilla's entity renderer, only to call its `renderToTexture` for [WeaveEntityRenderer]. It never blits. */
//#if MC >= 26.2
//$$ private class VanillaEntityRenderer(dispatcher: EntityRenderDispatcher) : GuiEntityRenderer(dispatcher) {
//$$     fun render(state: GuiEntityRenderState, pose: PoseStack, collector: SubmitNodeCollector) = renderToTexture(state, pose, collector)
//$$ }
//#else
private class VanillaEntityRenderer(buffers: MultiBufferSource.BufferSource) :
    GuiEntityRenderer(buffers, Minecraft.getInstance().entityRenderDispatcher) {
    fun render(state: GuiEntityRenderState, pose: PoseStack) = renderToTexture(state, pose)
}
//#endif
