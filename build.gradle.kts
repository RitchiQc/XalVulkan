import dev.kikugie.loomx.LoomCompatProjectExtension
import dev.kikugie.stonecutter.build.StonecutterBuildExtension

plugins {
    java
    id("dev.kikugie.loom-back-compat")
}

val stonecutter = extensions.getByName("stonecutter") as StonecutterBuildExtension
val (versionTag, loaderTag) = stonecutter.current.project.split("-", limit = 2)
stonecutter.properties.tags(versionTag, loaderTag)

val mcVersion: String = stonecutter.current.version
val legacy: Boolean = stonecutter.current.parsed < "26.1"
val loomx = extensions.getByType(LoomCompatProjectExtension::class.java)

val modId: String = property("mod.id") as String
val modName: String = property("mod.name") as String
val modVersion: String = property("mod.version") as String
val modGroup: String = property("mod.group") as String
val modMcCompat: String = property("mod.mc_compat") as String
val fabricLoaderVersion: String = property("deps.fabric_loader") as String
val xallibVersion: String = property("deps.xallib") as String
val lwjglVersion: String = property("deps.lwjgl") as String
val javaVersion: Int = (property("deps.java") as String).toInt()

group = modGroup
version = "$modVersion+$mcVersion"

base {
    archivesName.set(modId)
}

repositories {
    mavenLocal()
    maven("https://jitpack.io")
    mavenCentral()
    maven("https://api.modrinth.com/maven") {
        content { includeGroup("maven.modrinth") }
    }
}

java {
    sourceCompatibility = JavaVersion.toVersion(javaVersion)
    targetCompatibility = JavaVersion.toVersion(javaVersion)
    withSourcesJar()
    // Backend Blaze3D Vulkan (Phase 2) : l'API Blaze3D de 26.1 diffère (ex. DepthTestFunction retiré).
    if (mcVersion != "1.21.11") {
        sourceSets.named("main") {
            java.exclude("org/xaltar/xalvulkan/blaze/**")
            java.exclude("org/xaltar/xalvulkan/sodium/**")
            resources.exclude("xalvulkan.blaze.mixins.json")
            resources.exclude("xalvulkan.sodium.mixins.json")
        }
        sourceSets.named("test") { java.exclude("org/xaltar/xalvulkan/blaze/**") }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(javaVersion)
    options.encoding = "UTF-8"
}

dependencies {
    add("minecraft", "com.mojang:minecraft:$mcVersion")
    loomx.applyMojangMappings()
    add("modImplementation", "net.fabricmc:fabric-loader:$fabricLoaderVersion")
    add("implementation", "org.xaltar:xallib:$xallibVersion")
    add("include", "org.xaltar:xallib:$xallibVersion")
    // Minecraft 1.21.11 et 26.1 ne chargent jamais lwjgl-vulkan : on l'ajoute dans la
    // version exacte de LWJGL de la cible, et on l'embarque pour que le mod fonctionne.
    add("implementation", "org.lwjgl:lwjgl-vulkan:$lwjglVersion")
    add("include", "org.lwjgl:lwjgl-vulkan:$lwjglVersion")
    // Compilateur de shaders GLSL -> SPIR-V (étape V3), même version que LWJGL.
    add("implementation", "org.lwjgl:lwjgl-shaderc:$lwjglVersion")
    add("runtimeOnly", "org.lwjgl:lwjgl-shaderc:$lwjglVersion:natives-windows")
    add("include", "org.lwjgl:lwjgl-shaderc:$lwjglVersion")
    add("include", "org.lwjgl:lwjgl-shaderc:$lwjglVersion:natives-windows")
    if (mcVersion == "1.21.11") {
        add("modCompileOnly", "maven.modrinth:sodium:mc1.21.11-0.8.12-fabric")
    }
    add("testImplementation", "org.junit.jupiter:junit-jupiter:5.11.4")
    add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    val props = mapOf(
        "id" to modId,
        "name" to modName,
        "version" to "$modVersion+$mcVersion",
        "mc_compat" to modMcCompat,
        "java" to javaVersion.toString(),
        "mixin_compat" to if (legacy) "JAVA_21" else "JAVA_25",
        "blaze_mixins" to if (mcVersion == "1.21.11")
            ",\n    {\n      \"config\": \"xalvulkan.blaze.mixins.json\",\n      \"environment\": \"client\"\n    }"
        else "",
        "sodium_mixins" to if (mcVersion == "1.21.11")
            ",\n    {\n      \"config\": \"xalvulkan.sodium.mixins.json\",\n      \"environment\": \"client\"\n    }"
        else "",
    )
    inputs.properties(props)
    filesMatching("fabric.mod.json") { expand(props) }
    filesMatching("*.mixins.json") { expand(props) }
}

tasks.test {
    useJUnitPlatform()
}

tasks.jar {
    from(rootProject.file("LICENSE.md"))
    from(rootProject.file("NOTICE"))
}
