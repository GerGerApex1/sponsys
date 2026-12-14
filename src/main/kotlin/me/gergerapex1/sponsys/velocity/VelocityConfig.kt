package me.gergerapex1.sponsys.velocity

import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.web.WebHostTarget
import org.slf4j.Logger
import org.yaml.snakeyaml.Yaml
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64

/**
 * Configuration loader for Sponsys when running on Velocity.
 * Reads `velocity:`, `web:`, `whitelist:`, `settings:`, `libertybans:`, and `geyser:` from `plugins/sponsys/config.yml`.
 */
class VelocityConfig(
    private val dataDirectory: Path,
    private val logger: Logger
) {
    data class PenaltySetting(
        val sponseePenalty: Int,
        val sponsorCollateral: Int,
        val banDurationMinutes: Long,
        val command: String
    )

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
    var requireApiToken: Boolean = true
        private set
    var allowedIps: List<String> = emptyList()
        private set
    var checkIntervalSeconds: Long = 3L
        private set
    var reminderIntervalSeconds: Long = 15L
        private set
    var publicUrl: String = ""
        private set

    // Web Server settings (used when web.host-on is VELOCITY or BOTH)
    var webEnabled: Boolean = true
        private set
    var webHostOn: String = "PAPER"
        private set
    var webHost: String = "0.0.0.0"
        private set
    var webPort: Int = 8080
        private set
    var webPublicUrl: String = "http://localhost:8080"
        private set
    var webServerName: String = "My Minecraft Server"
        private set
    var webServerAddress: String = ""
        private set
    var webAdminToken: String = ""
        private set
    var referralExpiryDays: Int = 7
        private set
    var mojangLookup: Boolean = true
        private set
    var trustProxyHeaders: Boolean = false
        private set
    var exportIndexHtml: Boolean = false
        private set

    val shouldRunWebServerOnVelocity: Boolean
        get() = webEnabled && WebHostTarget.parse(webHostOn).let {
            it == WebHostTarget.VELOCITY || it == WebHostTarget.BOTH
        }

    // Whitelist & Trust settings
    var whitelistEnabled: Boolean = true
        private set
    var requireReferral: Boolean = false
        private set
    var memberThreshold: Int = 20
        private set
    var sponsorThreshold: Int = 50
        private set
    var graduationMinutes: Int = 1200
        private set
    var penalties: Map<PenaltySeverity, PenaltySetting> = emptyMap()
        private set
    var libertyBansEnabled: Boolean = true
        private set
    var libertyBansEnforce: Boolean = true
        private set
    var libertyBansProxyCommands: Map<PenaltySeverity, String> = emptyMap()
        private set

    // Database settings (for Velocity web server, check-mode: DATABASE, or fallback)
    var sqliteFile: String = "../main/plugins/sponsys/trustData.db"
        private set
    var dbUrl: String = ""
        private set
    var dbUsername: String = ""
        private set
    var dbPassword: String = ""
        private set

    // GeyserMC / Floodgate settings
    var geyserEnabled: Boolean = true
        private set
    var geyserUsernamePrefix: String = "."
        private set
    var geyserReplaceSpaces: Boolean = true
        private set
    var geyserLimboForm: Boolean = true
        private set
    var geyserXboxLookup: Boolean = true
        private set
    var geyserResolveGlobalLinks: Boolean = true
        private set
    var geyserBedrockAddress: String = ""
        private set
    var geyserBedrockPort: Int = 19132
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
            val whitelist = root.map("whitelist")
            val settings = root.map("settings")
            val settingsDb = settings.map("database")
            val settingsPenalties = settings.map("penalties")
            val velDb = vel.map("database")
            val messages = vel.map("messages")
            val geyser = root.map("geyser")
            val libertyBans = root.map("libertybans")
            val lbProxyCommands = libertyBans.map("proxy-mode").map("commands")

            // Web settings
            webEnabled = web.bool("enabled", true)
            webHostOn = web.string("host-on", "PAPER").trim().uppercase().ifBlank { "PAPER" }
            webHost = web.string("host", "0.0.0.0").trim().ifBlank { "0.0.0.0" }
            webPort = web.int("port", 8080)
            webPublicUrl = web.string("public-url", "http://localhost:$webPort").trim()
            webServerName = web.string("server-name", "Minecraft Server")
            webServerAddress = web.string("server-address", "")
            var rawAdminToken = web.string("admin-token", "").trim()
            referralExpiryDays = web.int("referral-expiry-days", 7).coerceAtLeast(1)
            mojangLookup = web.bool("mojang-lookup", true)
            trustProxyHeaders = web.bool("trust-proxy-headers", false)
            exportIndexHtml = web.bool("export-index-html", false)

            // Whitelist & Trust settings
            whitelistEnabled = whitelist.bool("enabled", true)
            requireReferral = whitelist.bool("require-referral", false)
            memberThreshold = settings.int("member-threshold", 20)
            sponsorThreshold = settings.int("sponsor-threshold", 50)
            graduationMinutes = settings.int("graduation-playtime-minutes", 1200)

            val warnMap = settingsPenalties.map("WARN")
            val tempBanMap = settingsPenalties.map("TEMPBAN")
            val permBanMap = settingsPenalties.map("PERMBAN")
            penalties = mapOf(
                PenaltySeverity.WARN to PenaltySetting(
                    sponseePenalty = warnMap.int("sponsee-penalty", 10),
                    sponsorCollateral = warnMap.int("sponsor-collateral", 5),
                    banDurationMinutes = 0L,
                    command = warnMap.string("command", "").trim()
                ),
                PenaltySeverity.TEMPBAN to PenaltySetting(
                    sponseePenalty = tempBanMap.int("sponsee-penalty", 30),
                    sponsorCollateral = tempBanMap.int("sponsor-collateral", 25),
                    banDurationMinutes = tempBanMap.long("ban-duration-minutes", 4320L).coerceAtLeast(1L),
                    command = tempBanMap.string("command", "").trim()
                ),
                PenaltySeverity.PERMBAN to PenaltySetting(
                    sponseePenalty = permBanMap.int("sponsee-penalty", 100),
                    sponsorCollateral = permBanMap.int("sponsor-collateral", 50),
                    banDurationMinutes = 0L,
                    command = permBanMap.string("command", "").trim()
                )
            )

            libertyBansEnabled = libertyBans.bool("enabled", true)
            libertyBansEnforce = libertyBans.bool("enforce-via-libertybans", true)
            libertyBansProxyCommands = mapOf(
                PenaltySeverity.WARN to lbProxyCommands.string("WARN", "warn %player% %reason%").trim(),
                PenaltySeverity.TEMPBAN to lbProxyCommands.string("TEMPBAN", "tempban %player% %duration_minutes%m %reason%").trim(),
                PenaltySeverity.PERMBAN to lbProxyCommands.string("PERMBAN", "ban %player% %reason%").trim()
            )

            // Velocity settings
            enabled = vel.bool("enabled", true)
            mainServer = vel.string("main-server", "main").ifBlank { "main" }
            limboServer = vel.string("limbo-server", "limbo").ifBlank { "limbo" }
            protectedServers = vel.stringList("protected-servers").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            autoDetectMainServer = vel.bool("auto-detect-main-server", true)
            autoForwardFromLimbo = vel.bool("auto-forward-from-limbo", true)
            checkMode = vel.string("check-mode", "API").uppercase().ifBlank { "API" }

            apiUrl = vel.string("api-url", "http://127.0.0.1:$webPort").trim().trimEnd('/')
            var rawVelToken = vel.string("api-token", "").trim()
            requireApiToken = vel.bool("require-api-token", true)
            allowedIps = vel.stringList("allowed-ips").map { it.trim() }.filter { it.isNotEmpty() }

            // When Velocity hosts the web server, auto-generate strong tokens if still left as CHANGE_ME / blank
            if (shouldRunWebServerOnVelocity) {
                val updatedTokens = ensureTokensInFile(configFile, rawAdminToken, rawVelToken)
                rawAdminToken = updatedTokens.first
                rawVelToken = updatedTokens.second
                exportWebAssetsIfConfigured()
            }

            webAdminToken = if (rawAdminToken.isNotEmpty() && rawAdminToken != "CHANGE_ME") rawAdminToken else ""
            apiToken = when {
                rawVelToken.isNotEmpty() && rawVelToken != "CHANGE_ME" -> rawVelToken
                webAdminToken.isNotEmpty() -> webAdminToken
                else -> ""
            }
            checkIntervalSeconds = vel.long("check-interval-seconds", 3L).coerceAtLeast(1L)
            reminderIntervalSeconds = vel.long("reminder-interval-seconds", 15L).coerceAtLeast(0L)

            val configuredVelUrl = vel.string("public-url", "").trim()
            publicUrl = configuredVelUrl.ifBlank { webPublicUrl }

            sqliteFile = velDb.string("sqlite-file", "../main/plugins/sponsys/trustData.db")
            dbUrl = velDb.string("url", "").trim().ifBlank { settingsDb.string("url", "").trim() }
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

            geyserEnabled = geyser.bool("enabled", true)
            geyserUsernamePrefix = geyser.string("username-prefix", ".")
            geyserReplaceSpaces = geyser.bool("replace-spaces", true)
            geyserLimboForm = geyser.bool("limbo-form", true)
            geyserXboxLookup = geyser.bool("xbox-lookup", true)
            geyserResolveGlobalLinks = geyser.bool("resolve-global-links", true)
            geyserBedrockAddress = geyser.string("bedrock-address", "").trim().ifBlank { webServerAddress.trim() }
            geyserBedrockPort = geyser.int("bedrock-port", 19132)
        } catch (t: Throwable) {
            logger.error("Failed to load Sponsys Velocity config.yml: ${t.message}", t)
        }
    }

    private fun ensureTokensInFile(
        configFile: Path,
        currentAdminToken: String,
        currentVelToken: String
    ): Pair<String, String> {
        var adminTok = currentAdminToken
        var velTok = currentVelToken
        var text = runCatching { Files.readString(configFile, StandardCharsets.UTF_8) }.getOrNull() ?: return adminTok to velTok
        var changed = false

        if (adminTok.isBlank() || adminTok == "CHANGE_ME") {
            val generated = generateToken()
            val regex = Regex("""(?m)^(\s*admin-token\s*:\s*)(?:"CHANGE_ME"|'CHANGE_ME'|CHANGE_ME|""|'')(\s*(?:#.*)?)$""")
            if (regex.containsMatchIn(text)) {
                text = regex.replaceFirst(text, "$1\"$generated\"$2")
                adminTok = generated
                changed = true
                logger.warn("Generated a new web admin token in Velocity config.yml (web.admin-token). Keep it secret!")
            }
        }

        if (velTok.isBlank() || velTok == "CHANGE_ME") {
            val generated = generateToken()
            val regex = Regex("""(?m)^(\s*api-token\s*:\s*)(?:"CHANGE_ME"|'CHANGE_ME'|CHANGE_ME|""|'')(\s*(?:#.*)?)$""")
            if (regex.containsMatchIn(text)) {
                text = regex.replaceFirst(text, "$1\"$generated\"$2")
                velTok = generated
                changed = true
                logger.warn("Generated a new Velocity API token in Velocity config.yml (velocity.api-token).")
            }
        }

        if (changed) {
            runCatching { Files.writeString(configFile, text, StandardCharsets.UTF_8) }
                .onFailure { logger.warn("Could not persist generated tokens to Velocity config.yml: ${it.message}") }
        }
        return adminTok to velTok
    }

    private fun exportWebAssetsIfConfigured() {
        if (!exportIndexHtml) return
        val target = dataDirectory.resolve("web").resolve("index.html")
        if (Files.exists(target)) return
        runCatching {
            Files.createDirectories(target.parent)
            javaClass.getResourceAsStream("/web/index.html")?.use { Files.copy(it, target) }
        }.onFailure {
            logger.warn("Failed to export web/index.html on Velocity: ${it.message}")
        }
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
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
