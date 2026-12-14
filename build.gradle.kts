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
    maven("https://repo.opencollab.dev/main/")
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly(libs.velocity.api)
    compileOnly("space.arim.libertybans:bans-api:1.1.4")
    compileOnly(libs.placeholderapi)
    compileOnly(libs.luckperms)
    compileOnly(libs.geyser.api)
    compileOnly(libs.floodgate.api)
    implementation(libs.kotlin.stdlib)
    testImplementation(kotlin("test"))
    testImplementation("org.slf4j:slf4j-simple:2.0.18")
    testImplementation(libs.velocity.api)
    // Embedded web server (Jetty 11 under the hood). Shaded into the plugin jar.
    implementation(libs.javalin) {
        // SLF4J is provided by the Paper/Velocity server at runtime (routes into the server log).
        exclude(group = "org.slf4j")
        // Kotlin stdlib is already shaded via libs.kotlin.stdlib above.
        exclude(group = "org.jetbrains.kotlin")
    }
    // JDBC drivers shaded so Velocity (which does not bundle SQLite/MySQL drivers) can host the DB & web server directly.
    implementation(libs.sqlite.jdbc) {
        exclude(group = "org.slf4j")
    }
    implementation(libs.mysql.connector) {
        exclude(group = "com.google.protobuf")
    }
}

kotlin {
    jvmToolchain(25)
}

tasks {
    test {
        useJUnitPlatform()
    }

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
