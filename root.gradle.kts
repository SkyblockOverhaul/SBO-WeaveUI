plugins {
    alias(libs.plugins.loom) apply false
    kotlin("jvm") apply false
    id("com.replaymod.preprocess-root")
}

// No mappings: every target is 26.1+ and unobfuscated, and remapping (Kotlin analysis) made preprocessCode very slow.
preprocess {
    val fabric264 = createNode("26.4-fabric", 26_04_00, null)
    val fabric263 = createNode("26.3-fabric", 26_03_00, null)
    val fabric262 = createNode("26.2-fabric", 26_02_00, null)
    val fabric2612 = createNode("26.1.2-fabric", 26_01_02, null)

    fabric264.link(fabric263)
    fabric263.link(fabric262)
    fabric262.link(fabric2612)
}
