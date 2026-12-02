import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("com.rtm516.mcxboxbroadcast.shadow-conventions")
    id("com.rtm516.mcxboxbroadcast.modrinth-uploading-conventions")
}

relocate("org.yaml.snakeyaml")
relocate("org.spongepowered.configurate")
relocate("com.google.gson")
// Route MinecraftAuth's factory to the JDK executor without probing host libraries.
tasks.named<ShadowJar>("shadowJar") {
    exclude("net/raphimc/minecraftauth/MinecraftAuth.class")
    relocate("net.raphimc.minecraftauth.MinecraftAuth", "com.rtm516.mcxboxbroadcast.bootstrap.geyser.AuthHttpClientFactory")
}
relocate("net.raphimc.minecraftauth")
relocate("net.lenni0451.commons.httpclient")
relocate("net.lenni0451.commons.gson")

// Commons tries Brotli4j first. Resolve that probe to the bundled Java decoder.
tasks.named<ShadowJar>("shadowJar") {
    relocate("com.aayushatharva.brotli4j.decoder.BrotliInputStream", "com.rtm516.mcxboxbroadcast.shaded.org.brotli.dec.BrotliInputStream")
}
relocate("org.brotli.dec")
relocate("io.airlift.compress")

configurations.all {
    resolutionStrategy {
        // Force our version of MinecraftAuth to prevent using v5 from Geyser
        force(libs.minecraftauth)
    }
}

java.sourceCompatibility = JavaVersion.VERSION_21

dependencies {
    api(project(":core"))
    compileOnly(libs.bundles.geyser)
    runtimeOnly(libs.brotli.dec)
    runtimeOnly(libs.aircompressor)
}

sourceSets {
    main {
        blossom {
            val info = GitInfo(indraGit)
            resources {
                property("version", info.version)
            }
        }
    }
}

modrinth {
    uploadFile.set(tasks.getByPath("shadowJar"))
}

nameJar("MCXboxBroadcastExtension")

description = "bootstrap-geyser"
