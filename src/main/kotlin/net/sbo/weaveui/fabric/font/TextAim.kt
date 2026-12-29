package net.sbo.weaveui.fabric.font

import org.joml.Matrix3x2fc

/**
 * Lets a mod that replaces the letters of the Minecraft font draw them for their exact size on the screen. Vanilla text
 * tells its pose while Minecraft prepares it, WeaveUI prepares its own text earlier. Set it as [VanillaFont.aim].
 */
interface TextAim {
    /** Runs before a text is prepared. [pose] leads from the space of the font to GUI pixels. */
    fun begin(pose: Matrix3x2fc)

    /** Runs after it. False when the letters are only a stand-in, so the text is prepared again in the next frame. */
    fun end(): Boolean
}
