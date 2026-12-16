package net.sbo.weaveui.fabric

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.resource.v1.ResourceLoader
import net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.PackType
import net.minecraft.server.packs.resources.ResourceManagerReloadListener
import net.sbo.weaveui.core.Log
import net.sbo.weaveui.core.Warmup
import net.sbo.weaveui.fabric.font.FontManager
import net.sbo.weaveui.fabric.image.Images
import net.sbo.weaveui.fabric.render.EntityEffects
import net.sbo.weaveui.fabric.render.GuiPipelines
import net.sbo.weaveui.fabric.resources.HotReload
import net.sbo.weaveui.fabric.resources.Stylesheets
import net.sbo.weaveui.fabric.showcase.Showcase
import org.slf4j.LoggerFactory

object WeaveUIMod : ClientModInitializer {
    const val MOD_ID = "weaveui"
    val logger = LoggerFactory.getLogger("WeaveUI")

    override fun onInitializeClient() {
        installRichText()
        Log.sink = { level, msg ->
            when (level) {
                Log.Level.DEBUG -> logger.debug(msg)
                Log.Level.INFO -> logger.info(msg)
                Log.Level.WARN -> logger.warn(msg)
                Log.Level.ERROR -> logger.error(msg)
            }
        }

        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            dispatcher.register(
                ClientCommands.literal("weaveui")
                    .then(ClientCommands.literal("showcase").executes {
                        // Open after the chat screen has closed.
                        Minecraft.getInstance().schedule { Showcase.open() }
                        1
                    })
                    .then(ClientCommands.literal("reload").executes {
                        Minecraft.getInstance().schedule { Stylesheets.reloadAll() }
                        1
                    }),
            )
        }
        registerFontReload()
        GuiPipelines.init()
        EntityEffects.init()
        HotReload.init()
        Images.warmUp()
        startWarmup()
        logger.info("WeaveUI initialized")
    }

    /**
     * Drops cached widths, metrics, TTFs and glyphs when resources reload, after the Minecraft font: a resource pack
     * can change the Minecraft font or a `@font-face` font, and text measured before must not keep the old widths.
     */
    private fun registerFontReload() {
        val id = Identifier.fromNamespaceAndPath(MOD_ID, "fonts")
        val loader = ResourceLoader.get(PackType.CLIENT_RESOURCES)
        loader.registerReloadListener(id, ResourceManagerReloadListener {
            FontManager.clearCaches()
            Stylesheets.reloadAll()
        })
        loader.addListenerOrdering(ResourceReloaderKeys.Client.FONTS, id)
    }

    /** Warms up the core in the background (see [Warmup]) with the bundled ua.css; a resource pack's copy is parsed when used. */
    private fun startWarmup() {
        val ua = WeaveUIMod::class.java.getResourceAsStream("/assets/weaveui/css/ua.css")?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return
        Warmup.start(ua) { Warmup.userAgent?.let { Stylesheets.primeUserAgent(ua, it) } }
    }
}
