import net.minecrell.pluginyml.bukkit.BukkitPluginDescription.Permission
import versioning.BuildConfig

plugins {
    `maven-publish`
    grim.`base-conventions`
    grim.`shadow-conventions`
    id("net.minecrell.plugin-yml.bukkit") version "0.6.0"
    id("xyz.jpenilla.run-paper") version "3.0.0-beta.1"
}

repositories {
    if (BuildConfig.mavenLocalOverride) {
        mavenLocal()
    }
    maven("https://repo.codemc.io/repository/maven-releases/") {
        content { includeGroup("com.github.retrooper") }
    }
    maven {
        name = "papermc"
        url = uri("https://repo.papermc.io/repository/maven-public/")
    }
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/") // Spigot
    maven("https://repo.grim.ac/snapshots") { // Grim API
        content {
            includeGroup("ac.grim.grimac")
            includeGroup("com.github.retrooper")
        }
    }
    maven("https://repo.viaversion.com") // ViaVersion
    maven("https://nexus.scarsz.me/content/repositories/releases") // Configuralize
    maven("https://repo.opencollab.dev/maven-snapshots/") // Floodgate
    maven("https://repo.opencollab.dev/maven-releases/") // Cumulus (for Floodgate)
    maven("https://s01.oss.sonatype.org/content/repositories/snapshots/")
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/") // placeholderapi
    mavenCentral() // FastUtil
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.placeholderapi)
    testImplementation(libs.paper.api)
    testImplementation(libs.packetevents.spigot)
    testImplementation(libs.junit.jupiter)
    testImplementation("org.mockito:mockito-core:5.23.0")
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.via.version.api)
    testRuntimeOnly("io.netty:netty-transport:${libs.versions.netty.get()}")

    if (BuildConfig.shadePE) {
        implementation(libs.packetevents.spigot)
    } else {
        compileOnly(libs.packetevents.spigot)
    }
    implementation(libs.cloud.paper)
    implementation(libs.adventure.platform.bukkit)

    implementation(project(":common"))
    shadow(project(":common"))
}

tasks.test {
    useJUnitPlatform()
}

bukkit {
    name = "WatchNeko"
    author = "P01_4rU5er"
    main = "cc.watchneko.platform.bukkit.WatchNekoBukkitLoaderPlugin"
    website = "https://watchneko.zkmjnic.tech"
    apiVersion = "1.13"
    foliaSupported = true

    if (!BuildConfig.shadePE) {
        depend = listOf("packetevents")
    }

    softDepend = listOf(
        "ProtocolLib",
        "ProtocolSupport",
        "Essentials",
        "ViaVersion",
        "ViaBackwards",
        "ViaRewind",
        "Geyser-Spigot",
        "floodgate",
        "FastLogin",
        "PlaceholderAPI",
    )

    permissions {
        register("watchneko.alerts") {
            description = "Receive alerts for violations"
            default = Permission.Default.OP
        }

        register("watchneko.alerts.enable-on-join") {
            description = "Enable alerts on join"
            default = Permission.Default.OP
        }

        register("watchneko.performance") {
            description = "Check performance metrics"
            default = Permission.Default.OP
        }

        register("watchneko.profile") {
            description = "Check user profile"
            default = Permission.Default.OP
        }

        register("watchneko.brand") {
            description = "Show client brands on join"
            default = Permission.Default.OP
        }

        register("watchneko.brand.enable-on-join") {
            description = "Enable showing client brands on join"
            default = Permission.Default.OP
        }

        register("watchneko.sendalert") {
            description = "Send cheater alert"
            default = Permission.Default.OP
        }

        register("watchneko.nosetback") {
            description = "Disable setback"
            default = Permission.Default.FALSE
        }

        register("watchneko.nomodifypacket") {
            description = "Disable modifying packets"
            default = Permission.Default.FALSE
        }

        register("watchneko.exempt") {
            description = "Exempt from all checks"
            default = Permission.Default.FALSE
        }

        register("watchneko.verbose") {
            description = "Receive verbose alerts for violations"
            default = Permission.Default.OP
        }

        register("watchneko.verbose.enable-on-join") {
            description =
                "Enable verbose alerts on join"
            default = Permission.Default.FALSE
        }

        register("watchneko.list") {
            description =
                "Shows lists of specific data"
            default = Permission.Default.FALSE
        }

    }
}

publishing.publications.create<MavenPublication>("maven") {
    artifact(tasks["shadowJar"])
}

tasks {
    runServer {
        minecraftVersion("1.8.8")
        systemProperty("com.mojang.eula.agree", "true")
        jvmArgs("-Xmx2G", "-Xms2G")
        runDirectory(file("run"))
    }

    shadowJar {
        manifest {
            attributes["paperweight-mappings-namespace"] = "mojang"
        }
    }
}
