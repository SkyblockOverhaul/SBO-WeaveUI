package net.sbo.weaveui.fabric.image

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
//#if MC >= 26.4
//$$ import com.mojang.blaze3d.systems.RenderSystem
//$$ import net.minecraft.client.renderer.texture.ExternalTextureProvider
//$$ import net.minecraft.client.renderer.texture.TextureResources
//#else
import net.minecraft.client.renderer.texture.DynamicTexture
//#endif

/**
 * A texture WeaveUI makes from pixels (glyph atlas pages, SVGs, GIF frames, filtered images), registered under [id] so
 * `blit` and texture setups find it. Up to 26.3 this is a vanilla `DynamicTexture`; 26.4 dropped that class, so there
 * the pixels are copied to a GPU texture that is registered through an `ExternalTextureProvider`.
 *
 * The texture takes ownership of the image: [close] frees it. With `keepImage = false` the image may already be freed
 * once it is on the GPU (26.4), so only pass `true` when the pixels change later and are sent again with [upload].
 */
class DynamicImageTexture private constructor(val id: Identifier, label: String, image: NativeImage, keepImage: Boolean = false) : AutoCloseable {
    //#if MC >= 26.4
    //$$ private val resources = TextureResources.from2dImage({ label }, image)
    //$$ private val image: NativeImage? = if (keepImage) image else null.also { image.close() }
    //$$
    //$$ init {
    //$$     Minecraft.getInstance().textureManager.registerProvider(id, ExternalTextureProvider(resources))
    //$$ }
    //$$
    //$$ val textureView get() = resources.textureView()
    //$$ val sampler get() = resources.sampler()
    //$$
    //$$ /** Sends the image's current pixels to the GPU again (only for textures made with `keepImage = true`). */
    //$$ fun upload() {
    //$$     val img = checkNotNull(image) { "DynamicImageTexture $id was made without keepImage" }
    //$$     img.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), resources.texture())
    //$$ }
    //$$
    //$$ /** Unregisters the texture and frees the GPU texture and the image. */
    //$$ override fun close() {
    //$$     Minecraft.getInstance().textureManager.release(id)
    //$$     resources.close()
    //$$     image?.close()
    //$$ }
    //#else
    private val texture = DynamicTexture({ label }, image)

    init {
        Minecraft.getInstance().textureManager.register(id, texture)
    }

    val textureView get() = texture.textureView
    val sampler get() = texture.sampler

    /** Sends the image's current pixels to the GPU again (only for textures made with `keepImage = true`). */
    fun upload() = texture.upload()

    /** Unregisters the texture; the texture manager closes it and, with it, the image. */
    override fun close() = Minecraft.getInstance().textureManager.release(id)
    //#endif

    companion object {
        private val live = HashMap<Identifier, DynamicImageTexture>()

        /** Creates a texture from [image] (taking ownership of it) and registers it under [id]. */
        fun register(id: Identifier, label: String, image: NativeImage, keepImage: Boolean = false): DynamicImageTexture {
            live.remove(id)?.close()
            return DynamicImageTexture(id, label, image, keepImage).also { live[id] = it }
        }

        /** The texture registered under [id] by [register], or `null` for any other texture. */
        fun get(id: Identifier): DynamicImageTexture? = live[id]

        /** Frees the texture registered under [id] by [register]; does nothing for an unknown id. */
        fun release(id: Identifier) {
            live.remove(id)?.close()
        }
    }
}
