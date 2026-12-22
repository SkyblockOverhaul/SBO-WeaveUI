import com.replaymod.gradle.preprocess.PreprocessTask
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    java
    `maven-publish`
    kotlin("jvm")
    alias(libs.plugins.loom)
    id("com.replaymod.preprocess")
}

// Without mappings preprocessCode skips Kotlin analysis and finishes almost instantly (all targets are 26.1+, unobfuscated).
afterEvaluate {
    tasks.withType<PreprocessTask>().configureEach {
        sourceMappings = null
        destinationMappings = null
    }
}

tasks.matching { it.name == "generateIdentityMappingsFromSourceMinecraftJars" || it.name == "generateIdentityMappingsFromDestinationMinecraftJars" }.configureEach {
    outputs.cacheIf { true }
}

repositories {
    exclusiveContent {
        forRepository { maven("https://jitpack.io") }
        filter { includeGroup("com.github.replaymod") }
    }
}

version = project.property("mod.version").toString()
group = "net.sbo"

private val mcProject: String = project.name
private val mcVersion: String = mcProject.replace("-fabric", "")

// Fabric Loader: a version-specific fabricloader.version.<mc> wins over the shared one.
private val fabricLoaderVersion: String =
    (project.findProperty("fabricloader.version.$mcVersion") ?: project.property("fabricloader.version")).toString()

private fun versionedProperty(name: String): String =
    project.property("$name.$mcVersion")?.toString() ?: throw AssertionError("build.gradle.kts needs updating for $mcProject")

// Development-only tools (screenshot automation). Shared by all MC versions and deliberately not preprocessed,
// so the code there must stay version-independent. Not part of the jar, sources jar or Maven publication.
val devSourceSet: SourceSet = sourceSets.create("dev") {
    java.setSrcDirs(listOf(rootProject.file("src/dev/java")))
    resources.setSrcDirs(listOf(rootProject.file("src/dev/resources")))
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}
kotlin.sourceSets.named("dev") { kotlin.setSrcDirs(listOf(rootProject.file("src/dev/kotlin"))) }

// Every -Pweaveui.dev.<key>=<value> except shots reaches the dev client as -Dweaveui.dev.<key>=<value>.
val devSystemProperties: Provider<List<String>> = project.providers.gradlePropertiesPrefixedBy("weaveui.dev.")
    .map { props: Map<String, String> -> props.filterKeys { it != "weaveui.dev.shots" }.map { (k, v) -> "-D$k=$v" } }

loom {
    uncompressNestedJars.set(true)

    // A version that needs different entries (26.3: RenderPipeline moved to com.mojang.renderpearl) has its own copy in
    // versions/<mc>/src/main/resources, which also replaces the root copy in that version's jar.
    accessWidenerPath = file("src/main/resources/weaveui.classtweaker").takeIf { it.exists() }
        ?: rootProject.file("src/main/resources/weaveui.classtweaker")

    runs.configureEach {
        generateRunConfig.set(true)
        preferGradleTask = true
    }

    mods {
        create("weaveui") { sourceSet(sourceSets.main.get()) }
        create("weaveui-dev") { sourceSet(devSourceSet) }
    }

    // Visual checks: ./gradlew :26.2-fabric:runClient -Pweaveui.dev.shots=all (see src/dev, DevAutomation).
    // The dev source set is only on runClient's classpath; it is never packaged or published.
    runs.named("client") {
        sourceSet.set(devSourceSet.name)
        project.findProperty("weaveui.dev.shots")?.let { jvmArguments.add("-Dweaveui.dev.shots=$it") }
        jvmArguments.addAll(devSystemProperties)
        // Profiling: -Pweaveui.dev.jfr=<file.jfr> records a Java Flight Recording until the game exits.
        project.findProperty("weaveui.dev.jfr")?.let { jvmArguments.add("-XX:StartFlightRecording=filename=$it,settings=profile,dumponexit=true") }
    }
}

java {
    withSourcesJar()
}

tasks.withType<JavaCompile> {
    options.release = Integer.parseInt(versionedProperty("java.version"))
}

tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(versionedProperty("java.version")))
        // No -Xbackend-threads: parallel codegen races in the compiler (ArrayIndexOutOfBounds in JvmSerializationBindings).
        moduleName.set("weaveui-$mcVersion")
    }
}

val runDirectory = rootProject.file("run")
runDirectory.mkdirs()

tasks.withType<Test> {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
    }
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    workingDir(runDirectory)
    // Used by CoreIsolationTest to verify that net.sbo.weaveui.core stays free of Minecraft imports.
    systemProperty("weaveui.srcDir", rootProject.file("src/main/kotlin").absolutePath)
    // Every incremental layout pass in the tests is compared with a full layout (LayoutCheck).
    systemProperty("weaveui.layout.verify", "true")
}

val archiveName = "weaveui-$mcProject"

afterEvaluate {
    tasks.named<Jar>("jar") {
        destinationDirectory.set(rootProject.layout.buildDirectory.asFile.get().resolve("versions"))
        archiveBaseName.set(archiveName)
    }
}

tasks.named<ProcessResources>("processResources") {
    val props = mapOf(
        "mod_name" to project.property("mod.name"),
        "mod_description" to project.property("mod.description"),
        "mod_id" to project.property("mod.id"),
        "mod_version" to project.property("mod.version"),
        "mod_group" to project.property("mod.group"),
        "mc_version_constraint" to (project.findProperty("mc$mcVersion.constraint")?.toString() ?: "~$mcVersion"),
        "fabric_loader_version" to fabricLoaderVersion,
        "fabric_api_version" to versionedProperty("fabricapi.version"),
        "fabric_language_kotlin_version" to project.property("fabriclanguagekotlin.version"),
        "java_version_major" to versionedProperty("java.version"),
    )
    props.forEach { (k, v) -> inputs.property(k, v) }
    filesMatching("fabric.mod.json") { expand(props) }
}

dependencies {
    minecraft("com.mojang:minecraft:$mcVersion")

    implementation("net.fabricmc:fabric-loader:$fabricLoaderVersion")
    implementation("net.fabricmc.fabric-api:fabric-api:${versionedProperty("fabricapi.version")}")
    implementation("net.fabricmc:fabric-language-kotlin:${property("fabriclanguagekotlin.version")}")

    implementation(include(libs.jsvg.get())!!)

    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.named<Jar>("jar") {
    // The license requires its text to ship with every copy of a release.
    from(rootProject.file("LICENSE")) { rename { "LICENSE_weaveui" } }
    from(rootProject.file("THIRD_PARTY_NOTICES")) { rename { "THIRD_PARTY_NOTICES_weaveui" } }
}

publishing {
    publications {
        create<MavenPublication>("mod") {
            artifactId = archiveName
            from(components["java"])
            pom {
                name.set("WeaveUI ($mcProject)")
                description.set(project.property("mod.description").toString())
                url.set("https://github.com/SkyblockOverhaul/SBO-WeaveUI")
                licenses {
                    license {
                        name.set("WeaveUI License")
                        url.set("https://github.com/SkyblockOverhaul/SBO-WeaveUI/blob/main/LICENSE")
                    }
                }
                developers {
                    developer {
                        id.set("Saotzuri")
                        name.set("Saotzuri")
                    }
                }
                scm { url.set("https://github.com/SkyblockOverhaul/SBO-WeaveUI") }
            }
        }
    }
    repositories {
        // Static Maven repository (a checkout of SkyblockOverhaul/maven, served by GitHub Pages).
        // Local test: ./gradlew publishAllPublicationsToStaticRepository -Pweaveui.maven.dir=../maven
        maven {
            name = "static"
            url = uri(project.findProperty("weaveui.maven.dir")?.toString() ?: rootProject.layout.buildDirectory.dir("maven-repo").get().asFile.path)
        }
    }
}
