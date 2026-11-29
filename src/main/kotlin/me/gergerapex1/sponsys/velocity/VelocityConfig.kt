package me.gergerapex1.sponsys.velocity

import org.slf4j.Logger
import org.yaml.snakeyaml.Yaml
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Configuration loader for Sponsys when running on Velocity.
 * Reads the `velocity:` section (and fallback values from `web:` / `settings:`) from `plugins/sponsys/config.yml`.
 */
class VelocityConfig(
    private val dataDirectory: Path,
    private val logger: Logger
) {
    var enabled: Boolean = true
        private set
    var mainServer: String = "main"
        private set
    var limboServer: String = "limbo"
        private set
    var protectedServers: Set<String> = emptySet()
        private set
    var autoDetectMainServer: Boolean = true
        private set
    var autoForwardFromLimbo: Boolean = true
        private set
    var checkMode: String = "API"
        private set
    var apiUrl: String = "http://127.0.0.1:8080"
        private set
    var apiToken: String = ""
        private set
    var checkIntervalSeconds: Long = 3L
        private set
    var reminderIntervalSeconds: Long = 15L
        private set
    var publicUrl: String = ""
        private set

    // Database fallback settings (for check-mode: DATABASE or AUTO)
    var sqliteFile: String = "../main/plugins/sponsys/trustData.db"
        private set
    var dbUrl: String = ""
        private set
    var dbUsername: String = ""
        private set
    var dbPassword: String = ""
        private set

    // Messages
    var limboWelcomeMessage: String =
        "<red><bold>[WHITELIST]</bold></red> <yellow>You are not whitelisted on <aqua><main_server></aqua> yet! You have been placed in <aqua>Limbo</aqua>.</yellow><newline>" +
                "<gray>Register on our website to get whitelisted:</gray> <aqua><underlined><click:open_url:'<url>'><url></click></underlined></aqua><newline>" +
                "<dark_gray>You will be automatically connected to the main server once whitelisted!</dark_gray>"
        private set

    var limboReminderMessage: String =
        "<gold><bold>[WHITELIST]</bold></gold> <yellow>Waiting in Limbo... Register at <aqua><underlined><click:open_url:'<url>'><url></click></underlined></aqua> to join <aqua><main_server></aqua> automatically!</yellow>"
        private set

    var limboTitle: String = "<red><bold>NOT WHITELISTED</bold></red>"
        private set

    var limboSubtitle: String = "<yellow>Register at <aqua><url></aqua> to join!</yellow>"
        private set

    var limboActionbar: String = "<yellow>Waiting for whitelist... Register at <aqua><url></aqua></yellow>"
        private set

    var whitelistedTransferMessage: String =
        "<green><bold>[WHITELIST]</bold> You are now whitelisted! Connecting you to <aqua><main_server></aqua>...</green>"
        private set

    var whitelistedTitle: String = "<green><bold>WHITELISTED!</bold></green>"
        private set

    var whitelistedSubtitle: String = "<yellow>Sending you to <aqua><main_server></aqua>...</yellow>"
        private set

    var blockedServerSwitchMessage: String =
        "<red><bold>[WHITELIST]</bold> You cannot join <yellow><main_server></yellow> until you are whitelisted at <aqua><underlined><click:open_url:'<url>'><url></click></underlined></aqua>!</red>"
        private set

    var removedToLimboMessage: String =
        "<red><bold>[WHITELIST]</bold> You have been removed from the whitelist and moved to Limbo.</red>"
        private set

    fun load() {
        try {
            if (!Files.exists(dataDirectory)) {
                Files.createDirectories(dataDirectory)
            }
            val configFile = dataDirectory.resolve("config.yml")
            if (!Files.exists(configFile)) {
                val stream: InputStream? = javaClass.getResourceAsStream("/config.yml")
                if (stream != null) {
                    stream.use { Files.copy(it, configFile) }
                    logger.info("Created default config.yml in ${dataDirectory.toAbsolutePath()}")
                }
            }

            if (!Files.exists(configFile)) return

            val yaml = Yaml()
            val root = Files.newBufferedReader(configFile, StandardCharsets.UTF_8).use { reader ->
                yaml.load<Map<String, Any?>>(reader)
            } ?: emptyMap()

            val vel = root.map("velocity")
            val web = root.map("web")
            val settings = root.map("settings")
            val settingsDb = settings.map("database")
            val velDb = vel.map("database")
            val messages = vel.map("messages")

            enabled = vel.bool("enabled", true)
            mainServer = vel.string("main-server", "main").ifBlank { "main" }
            limboServer = vel.string("limbo-server", "limbo").ifBlank { "limbo" }
            protectedServers = vel.stringList("protected-servers").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            autoDetectMainServer = vel.bool("auto-detect-main-server", true)
            autoForwardFromLimbo = vel.bool("auto-forward-from-limbo", true)
            checkMode = vel.string("check-mode", "API").uppercase().ifBlank { "API" }

            val webPort = web.int("port", 8080)
            apiUrl = vel.string("api-url", "http://127.0.0.1:$webPort").trim().trimEnd('/')
            val rawVelToken = vel.string("api-token", "").trim()
            val rawAdminToken = web.string("admin-token", "").trim()
            apiToken = when {
                rawVelToken.isNotEmpty() && rawVelToken != "CHANGE_ME" -> rawVelToken
                rawAdminToken.isNotEmpty() && rawAdminToken != "CHANGE_ME" -> rawAdminToken
                else -> ""
            }
            checkIntervalSeconds = vel.long("check-interval-seconds", 3L).coerceAtLeast(1L)
            reminderIntervalSeconds = vel.long("reminder-interval-seconds", 15L).coerceAtLeast(0L)

            val configuredVelUrl = vel.string("public-url", "").trim()
            val configuredWebUrl = web.string("public-url", "http://localhost:$webPort").trim()
            publicUrl = configuredVelUrl.ifBlank { configuredWebUrl }

            sqliteFile = velDb.string("sqlite-file", "../main/plugins/sponsys/trustData.db")
            dbUrl = velDb.string("url", "").ifBlank { settingsDb.string("url", "") }
            dbUsername = velDb.string("username", "").ifBlank { settingsDb.string("username", "") }
            dbPassword = velDb.string("password", "").ifBlank { settingsDb.string("password", "") }

            limboWelcomeMessage = messages.string("limbo-welcome", limboWelcomeMessage)
            limboReminderMessage = messages.string("limbo-reminder", limboReminderMessage)
            limboTitle = messages.string("limbo-title", limboTitle)
            limboSubtitle = messages.string("limbo-subtitle", limboSubtitle)
            limboActionbar = messages.string("limbo-actionbar", limboActionbar)
            whitelistedTransferMessage = messages.string("whitelisted-transfer", whitelistedTransferMessage)
            whitelistedTitle = messages.string("whitelisted-title", whitelistedTitle)
            whitelistedSubtitle = messages.string("whitelisted-subtitle", whitelistedSubtitle)
            blockedServerSwitchMessage = messages.string("blocked-server-switch", blockedServerSwitchMessage)
            removedToLimboMessage = messages.string("removed-to-limbo", removedToLimboMessage)
        } catch (t: Throwable) {
            logger.error("Failed to load Sponsys Velocity config.yml: ${t.message}", t)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.map(key: String): Map<String, Any?> =
        (this[key] as? Map<String, Any?>) ?: emptyMap()

    private fun Map<String, Any?>.string(key: String, default: String): String =
        this[key]?.toString() ?: default

    private fun Map<String, Any?>.bool(key: String, default: Boolean): Boolean =
        when (val v = this[key]) {
            is Boolean -> v
            is String -> v.toBooleanStrictOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.int(key: String, default: Int): Int =
        when (val v = this[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.long(key: String, default: Long): Long =
        when (val v = this[key]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.stringList(key: String): List<String> =
        when (val v = this[key]) {
            is Iterable<*> -> v.mapNotNull { it?.toString() }
            else -> emptyList()
        }
}
