plugins {
    kotlin("jvm") version libs.versions.kotlin.get()
    alias(libs.plugins.shadow)
    alias(libs.plugins.run.paper)
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://dl.cloudsmith.io/public/anand-beh/affero-gpl3/maven/")
    maven("https://dl.cloudsmith.io/public/anand-beh/lesser-gpl3/maven/")
    maven("https://repo.extendedclip.com/releases/")
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.velocity.api)
    compileOnly("space.arim.libertybans:bans-api:1.1.4")
    compileOnly(libs.placeholderapi)
    compileOnly(libs.luckperms)
    implementation(libs.kotlin.stdlib)
    testImplementation("org.slf4j:slf4j-simple:2.0.18")
    // Embedded web server (Jetty 11 under the hood). Shaded into the plugin jar.
    implementation(libs.javalin) {
        // SLF4J is provided by the Paper server at runtime (routes into the server log).
        exclude(group = "org.slf4j")
        // Kotlin stdlib is already shaded via libs.kotlin.stdlib above.
        exclude(group = "org.jetbrains.kotlin")
    }
}

kotlin {
    jvmToolchain(25)
}

tasks {
    build {
        dependsOn(shadowJar)
    }

    shadowJar {
        // Jetty relies on ServiceLoader registrations; merge them instead of overwriting.
        mergeServiceFiles()
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
    }

    runServer {
        minecraftVersion(libs.versions.minecraft.get())
        jvmArgs("-Xms2G", "-Xmx2G", "-Dcom.mojang.eula.agree=true")
    }

    processResources {
        val props = mapOf("version" to version)
        inputs.properties(props)
        filesMatching(listOf("plugin.yml", "velocity-plugin.json")) {
            expand(props)
        }
    }
}
