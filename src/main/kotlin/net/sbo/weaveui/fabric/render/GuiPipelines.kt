package net.sbo.weaveui.fabric.render

import net.minecraft.resources.Identifier
//#if MC >= 26.4
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline
//$$ import com.mojang.blaze3d.vertex.DefaultVertexFormat
//$$ import com.mojang.blaze3d.vertex.VertexFormat
//$$ import com.mojang.renderpearl.api.GpuFormat
//$$ import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
//$$ import net.minecraft.client.gui.GuiPipeline
//$$ import net.minecraft.client.renderer.BindGroupLayouts
//$$ import net.minecraft.client.renderer.pipeline.RenderPipelines
//$$ import net.minecraft.client.renderer.pipeline.variant.GuiRenderPipelineVariant
//#elseif MC >= 26.3
//$$ import com.mojang.renderpearl.api.GpuFormat
//$$ import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
//$$ import com.mojang.renderpearl.api.pipeline.RenderPipeline
//$$ import com.mojang.renderpearl.api.vertex.VertexFormat
//#elseif MC >= 26.2
//$$ import com.mojang.blaze3d.GpuFormat
//$$ import com.mojang.blaze3d.PrimitiveTopology
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline
//$$ import com.mojang.blaze3d.vertex.VertexFormat
//#else
import com.mojang.blaze3d.pipeline.RenderPipeline
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.blaze3d.vertex.VertexFormatElement
//#endif
//#if MC < 26.4
import net.minecraft.client.renderer.RenderPipelines
//#endif

/**
 * What a GUI render state returns from `pipeline()`: the render pipeline itself up to 26.3, a `GuiPipeline` wrapping it
 * from 26.4 on.
 */
//#if MC >= 26.4
//$$ typealias GuiPipelineRef = GuiPipeline
//#else
typealias GuiPipelineRef = RenderPipeline
//#endif

/**
 * WeaveUI's render pipelines. They extend the vanilla GUI snippets, so they batch, sort and clip like vanilla GUI
 * elements and work on every graphics backend.
 */
object GuiPipelines {
    private fun id(path: String) = Identifier.fromNamespaceAndPath("weaveui", path)

    /**
     * Rounded rectangle: Position, Color, UV0 = position relative to the rect center, UV1 = half size × 8,
     * UV2 = four corner radii × 2 packed as bytes, LineWidth = border width (≥ 0: fill inside the border, < 0: border ring,
     * ≥ [SideBorders.OFFSET]: one side of a border with different sides).
     */
    val ROUNDED_FORMAT: VertexFormat =
        //#if MC >= 26.2
        //$$ VertexFormat.builder(0)
        //$$     .addAttribute("Position", GpuFormat.RGB32_FLOAT)
        //$$     .addAttribute("Color", GpuFormat.RGBA8_UNORM)
        //$$     .addAttribute("UV0", GpuFormat.RG32_FLOAT)
        //$$     .addAttribute("UV1", GpuFormat.RG16_SINT)
        //$$     .addAttribute("UV2", GpuFormat.RG16_SINT)
        //$$     .addAttribute("LineWidth", GpuFormat.R32_FLOAT)
        //$$     .build()
        //#else
        VertexFormat.builder()
            .add("Position", VertexFormatElement.POSITION)
            .add("Color", VertexFormatElement.COLOR)
            .add("UV0", VertexFormatElement.UV0)
            .add("UV1", VertexFormatElement.UV1)
            .add("UV2", VertexFormatElement.UV2)
            .add("LineWidth", VertexFormatElement.LINE_WIDTH)
            .build()
        //#endif

    val ROUNDED_RECT: GuiPipelineRef = pipeline("rounded_rect")

    /** `box-shadow`: the rounded-rect format with the shadow parameters packed in (see [ShadowState]). */
    val BOX_SHADOW: GuiPipelineRef = pipeline("box_shadow")

    /** Vanilla's untextured GUI pipeline (`fill`). */
    val GUI: GuiPipelineRef =
        //#if MC >= 26.4
        //$$ GuiPipeline.DEFAULT
        //#else
        RenderPipelines.GUI
        //#endif

    /** Vanilla's textured GUI pipeline (`blit`). */
    val GUI_TEXTURED: GuiPipelineRef =
        //#if MC >= 26.4
        //$$ GuiPipeline.TEXTURED
        //#else
        RenderPipelines.GUI_TEXTURED
        //#endif

    /** Vanilla's textured GUI pipeline for premultiplied colors, which Minecraft blits its picture-in-picture textures with. */
    val GUI_TEXTURED_PREMULTIPLIED_ALPHA: GuiPipelineRef =
        //#if MC >= 26.4
        //$$ GuiPipeline.TEXTURED_PREMULTIPLIED_ALPHA
        //#else
        RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA
        //#endif

    /**
     * The glow of `entity(glow = …)`: blits the entity's picture-in-picture texture as a ring in the vertex color
     * around the model (`weaveui:core/entity_glow`, with vanilla's `position_tex_color` vertex shader).
     */
    val ENTITY_GLOW: GuiPipelineRef = texturedPipeline("entity_glow")

    /**
     * An image cut to a rounded box: [ROUNDED_FORMAT] quads with a texture (see [RoundedImageState]).
     * Images with `border-radius` and rounded copies of a background use it.
     */
    val ROUNDED_IMAGE: GuiPipelineRef = roundedTexturedPipeline("rounded_image")

    /** Textured like `GUI_TEXTURED` with [ROUNDED_FORMAT] quads and both shaders from `weaveui:core/<name>`. */
    private fun roundedTexturedPipeline(name: String): GuiPipelineRef {
        //#if MC >= 26.4
        //$$ val pipeline = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
        //$$     .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        //$$     .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        //$$     .withColorTargetState(GuiRenderPipelineVariant.TEXTURED.colorTargetState())
        //$$     .withPrimitiveTopology(PrimitiveTopology.QUADS)
        //$$     .withLocation(id("pipeline/$name"))
        //$$     .withVertexShader(id("core/$name"))
        //$$     .withFragmentShader(id("core/$name"))
        //$$     .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
        //$$     .withVertexBinding(0, ROUNDED_FORMAT)
        //$$     .build()
        //$$ return GuiPipeline.of { pipeline }
        //#else
        return RenderPipelines.register(
            RenderPipeline.builder(RenderPipelines.GUI_TEXTURED_SNIPPET)
                .withLocation(id("pipeline/$name"))
                .withVertexShader(id("core/$name"))
                .withFragmentShader(id("core/$name"))
                .quads(ROUNDED_FORMAT)
                .build(),
        )
        //#endif
    }

    /** A pipeline that uses `weaveui:core/<name>` shaders with [ROUNDED_FORMAT] quads. */
    private fun pipeline(name: String): GuiPipelineRef {
        //#if MC >= 26.4
        //$$ // 26.4 has no GUI snippet and no pipeline registry any more: this is what vanilla's GUI pipelines are built from,
        //$$ // and pipelines that were not precompiled are compiled when they are first used.
        //$$ val pipeline = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
        //$$     .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        //$$     .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        //$$     .withColorTargetState(GuiRenderPipelineVariant.DEFAULT.colorTargetState())
        //$$     .withLocation(id("pipeline/$name"))
        //$$     .withVertexShader(id("core/$name"))
        //$$     .withFragmentShader(id("core/$name"))
        //$$     .quads(ROUNDED_FORMAT)
        //$$     .build()
        //$$ return GuiPipeline.of { pipeline }
        //#else
        return RenderPipelines.register(
            RenderPipeline.builder(RenderPipelines.GUI_SNIPPET)
                .withLocation(id("pipeline/$name"))
                .withVertexShader(id("core/$name"))
                .withFragmentShader(id("core/$name"))
                .quads(ROUNDED_FORMAT)
                .build(),
        )
        //#endif
    }

    /** A textured pipeline like vanilla's `GUI_TEXTURED` with the fragment shader `weaveui:core/<name>`. */
    private fun texturedPipeline(name: String): GuiPipelineRef {
        //#if MC >= 26.4
        //$$ // Built like vanilla's textured GUI pipelines in RenderPipelines.gui.
        //$$ val pipeline = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
        //$$     .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        //$$     .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        //$$     .withColorTargetState(GuiRenderPipelineVariant.TEXTURED.colorTargetState())
        //$$     .withPrimitiveTopology(PrimitiveTopology.QUADS)
        //$$     .withLocation(id("pipeline/$name"))
        //$$     .withVertexShader(Identifier.withDefaultNamespace("core/position_tex_color"))
        //$$     .withFragmentShader(id("core/$name"))
        //$$     .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
        //$$     .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
        //$$     .build()
        //$$ return GuiPipeline.of { pipeline }
        //#else
        return RenderPipelines.register(
            RenderPipeline.builder(RenderPipelines.GUI_TEXTURED_SNIPPET)
                .withLocation(id("pipeline/$name"))
                .withFragmentShader(id("core/$name"))
                .build(),
        )
        //#endif
    }

    private fun RenderPipeline.Builder.quads(format: VertexFormat): RenderPipeline.Builder =
        //#if MC >= 26.2
        //$$ withVertexBinding(0, format).withPrimitiveTopology(PrimitiveTopology.QUADS)
        //#else
        withVertexFormat(format, VertexFormat.Mode.QUADS)
        //#endif

    /** Forces class initialisation so the pipelines are registered before resources load. */
    fun init() {}
}
