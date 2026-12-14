package me.gergerapex1.sponsys.hook.geyser

import me.gergerapex1.sponsys.Sponsys
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.nio.charset.StandardCharsets
import java.util.UUID

/** Result of resolving a Bedrock Edition player identifier to a server UUID and in-game username. */
sealed interface BedrockResolution {
    data class Found(
        val uuid: UUID,
        val javaUsername: String,
        val gamertag: String,
        val xuid: Long?,
        val isLinkedJava: Boolean,
        val offlineFallback: Boolean = false
    ) : BedrockResolution

    data class NotFound(val gamertag: String) : BedrockResolution
    data class Invalid(val reason: String) : BedrockResolution
}

/** Internal adapter boundary so Geyser API classes are only loaded when Geyser is present. */
internal interface GeyserRuntimeBridge {
    fun isBedrockPlayer(uuid: UUID): Boolean
    fun getBedrockUsername(uuid: UUID): String?
    fun getXuid(uuid: UUID): String?
    fun getUsernamePrefix(): String?
}

/** Internal adapter boundary so Floodgate API classes are only loaded when Floodgate is present. */
internal interface FloodgateRuntimeBridge {
    fun isFloodgatePlayer(uuid: UUID): Boolean
    fun getBedrockUsername(uuid: UUID): String?
    fun getJavaUsername(uuid: UUID): String?
    fun getXuid(uuid: UUID): String?
    fun getPlayerPrefix(): String?
    fun lookupUuidByGamertag(gamertag: String): UUID?
}

/** Internal adapter boundary so Cumulus Form classes are only loaded when Geyser/Floodgate is present. */
internal interface BedrockFormsBridge {
    fun openMainForm(player: Player): Boolean
    fun openVouchForm(player: Player): Boolean
}

/**
 * Paper-side GeyserMC & Floodgate integration hook.
 *
 * Safely detects Geyser-Spigot and Floodgate at runtime without hard dependencies, and still
 * supports Bedrock players (via Floodgate UUIDs, configured prefix, and the Geyser Global API)
 * even when Geyser/Floodgate is installed exclusively on a Velocity proxy.
 */
class GeyserHook(private val plugin: Sponsys) {

    private var geyserBridge: GeyserRuntimeBridge? = null
    private var floodgateBridge: FloodgateRuntimeBridge? = null
    private var formsBridge: BedrockFormsBridge? = null

    val isEnabled: Boolean
        get() = plugin.config.getBoolean("geyser.enabled", true)

    val isGeyserHooked: Boolean
        get() = geyserBridge != null

    val isFloodgateHooked: Boolean
        get() = floodgateBridge != null

    val canSendForms: Boolean
        get() = isEnabled &&
                plugin.config.getBoolean("geyser.use-bedrock-forms", true) &&
                formsBridge != null

    /**
     * Live Floodgate username prefix when Floodgate is installed on Paper,
     * otherwise the configured `geyser.username-prefix` (default `.`).
     */
    val usernamePrefix: String
        get() = floodgateBridge?.getPlayerPrefix()
            ?: geyserBridge?.getUsernamePrefix()
            ?: plugin.config.getString("geyser.username-prefix", ".").orEmpty()

    val replaceSpaces: Boolean
        get() = plugin.config.getBoolean("geyser.replace-spaces", true)

    val bedrockAddress: String
        get() = plugin.config.getString("geyser.bedrock-address").orEmpty().trim()
            .ifBlank { plugin.config.getString("web.server-address", "").orEmpty().trim() }

    val bedrockPort: Int
        get() = plugin.config.getInt("geyser.bedrock-port", 19132)

    fun initialize() {
        if (!isEnabled) {
            plugin.logger.info("GeyserMC integration is disabled in config.yml (geyser.enabled=false).")
            return
        }

        if (isFloodgateAvailable()) {
            runCatching {
                floodgateBridge = FloodgateApiAdapter()
                plugin.logger.info("Successfully hooked into Floodgate API (prefix='${usernamePrefix}').")
            }.onFailure {
                plugin.logger.warning("Failed to initialize Floodgate API hook: ${it.message}")
            }
        }

        if (isGeyserAvailable()) {
            runCatching {
                geyserBridge = GeyserApiAdapter()
                plugin.logger.info("Successfully hooked into GeyserMC API.")
            }.onFailure {
                plugin.logger.warning("Failed to initialize GeyserMC API hook: ${it.message}")
            }
        }

        if ((floodgateBridge != null || geyserBridge != null) && isCumulusAvailable()) {
            runCatching {
                formsBridge = BedrockFormsHandler(plugin, this)
                plugin.logger.info("Native Bedrock Cumulus Forms enabled for Geyser players.")
            }.onFailure {
                plugin.logger.warning("Failed to initialize Bedrock Cumulus Forms: ${it.message}")
            }
        }

        if (floodgateBridge == null && geyserBridge == null) {
            plugin.logger.info(
                "Geyser/Floodgate not installed on Paper backend; operating in proxy/prefix compatibility mode " +
                        "(prefix='${usernamePrefix}', Geyser Global API lookup enabled=${plugin.config.getBoolean("geyser.xbox-lookup", true)})."
            )
        }
    }

    fun shutdown() {
        formsBridge = null
        geyserBridge = null
        floodgateBridge = null
    }

    fun isBedrockPlayer(uuid: UUID?): Boolean {
        if (!isEnabled || uuid == null) return false
        if (runCatching { floodgateBridge?.isFloodgatePlayer(uuid) }.getOrNull() == true) return true
        if (runCatching { geyserBridge?.isBedrockPlayer(uuid) }.getOrNull() == true) return true
        return BedrockUtil.isFloodgateUuid(uuid)
    }

    fun isBedrockPlayer(player: Player): Boolean {
        if (!isEnabled) return false
        if (isBedrockPlayer(player.uniqueId)) return true
        val prefix = usernamePrefix
        return prefix.isNotEmpty() && player.name.startsWith(prefix) && BedrockUtil.isFloodgateUuid(player.uniqueId)
    }

    fun getBedrockGamertag(uuid: UUID?, fallbackName: String): String {
        if (uuid != null) {
            runCatching { floodgateBridge?.getBedrockUsername(uuid) }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { return it }
            runCatching { geyserBridge?.getBedrockUsername(uuid) }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return BedrockUtil.stripPrefix(fallbackName, usernamePrefix)
    }

    fun getXuid(uuid: UUID?): String? {
        if (uuid == null) return null
        runCatching { floodgateBridge?.getXuid(uuid) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { return it }
        runCatching { geyserBridge?.getXuid(uuid) }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return BedrockUtil.xuidStringFromFloodgateUuid(uuid)
    }

    fun isBedrockInput(raw: String, explicitPlatform: String? = null): Boolean {
        if (!isEnabled) return false
        return BedrockUtil.isLikelyBedrockInput(raw, usernamePrefix, explicitPlatform)
    }

    fun formatBedrockName(gamertag: String): String =
        BedrockUtil.formatBedrockJavaUsername(gamertag, usernamePrefix, replaceSpaces)

    fun candidateNames(raw: String): List<String> {
        if (!isEnabled) return listOf(raw.trim()).filter { it.isNotEmpty() }
        return BedrockUtil.candidateUsernames(raw, usernamePrefix, replaceSpaces)
    }

    /**
     * Resolves a Bedrock Xbox Gamertag (with or without Floodgate prefix / `bedrock:` tag) into its
     * real Floodgate UUID (or linked Java UUID if Geyser Global Linking is active) and formatted username.
     *
     * May perform network I/O against the Floodgate/Geyser Global API — call off the main server thread.
     */
    fun resolveBedrockAccount(rawInput: String): BedrockResolution {
        val prefix = usernamePrefix
        if (!BedrockUtil.isValidBedrockGamertag(rawInput, prefix)) {
            return BedrockResolution.Invalid(
                "Bedrock Gamertags must be 3-16 characters (letters, numbers, spaces, underscores or hyphens)."
            )
        }

        val (withoutTag, _) = BedrockUtil.stripPlatformTag(rawInput)
        val cleanGamertag = BedrockUtil.stripPrefix(withoutTag, prefix).trim()
        val formattedFallbackName = formatBedrockName(cleanGamertag)

        // 1. Check online Bedrock players first (instant, no external HTTP request)
        val onlineMatch = findOnlineBedrockPlayer(cleanGamertag)
        if (onlineMatch != null) {
            val uuid = onlineMatch.uniqueId
            val xuid = getXuid(uuid)?.let(BedrockUtil::parseXuid)
            val realGamertag = getBedrockGamertag(uuid, onlineMatch.name)
            return BedrockResolution.Found(
                uuid = uuid,
                javaUsername = onlineMatch.name,
                gamertag = realGamertag,
                xuid = xuid,
                isLinkedJava = !BedrockUtil.isFloodgateUuid(uuid)
            )
        }

        // 2. If xbox-lookup is disabled, register by formatted Bedrock username with offline fallback UUID
        if (!plugin.config.getBoolean("geyser.xbox-lookup", true)) {
            val offlineUuid = UUID.nameUUIDFromBytes("OfflinePlayer:$formattedFallbackName".toByteArray(StandardCharsets.UTF_8))
            return BedrockResolution.Found(
                uuid = offlineUuid,
                javaUsername = formattedFallbackName,
                gamertag = cleanGamertag,
                xuid = null,
                isLinkedJava = false,
                offlineFallback = true
            )
        }

        // 3. Try local Floodgate API first (if installed on Paper)
        var resolvedXuid: Long? = null
        var canonicalGamertag = cleanGamertag
        val fgUuid = runCatching { floodgateBridge?.lookupUuidByGamertag(cleanGamertag) }.getOrNull()
        if (fgUuid != null && BedrockUtil.isFloodgateUuid(fgUuid)) {
            resolvedXuid = BedrockUtil.xuidFromFloodgateUuid(fgUuid)
        }

        // 4. Query Geyser Global API (works even when Floodgate is only on Velocity or standalone Geyser)
        if (resolvedXuid == null) {
            when (val lookup = GeyserGlobalApi.lookupXuid(cleanGamertag)) {
                is GeyserGlobalApi.XuidLookup.Found -> {
                    resolvedXuid = lookup.xuid
                    canonicalGamertag = lookup.gamertag
                }
                GeyserGlobalApi.XuidLookup.NotFound -> {
                    return BedrockResolution.NotFound(cleanGamertag)
                }
                GeyserGlobalApi.XuidLookup.Unavailable -> {
                    plugin.logger.warning("Geyser Global API unavailable; registering Bedrock player '$cleanGamertag' by formatted username '$formattedFallbackName'.")
                    val offlineUuid = UUID.nameUUIDFromBytes("OfflinePlayer:$formattedFallbackName".toByteArray(StandardCharsets.UTF_8))
                    return BedrockResolution.Found(
                        uuid = offlineUuid,
                        javaUsername = formattedFallbackName,
                        gamertag = cleanGamertag,
                        xuid = null,
                        isLinkedJava = false,
                        offlineFallback = true
                    )
                }
            }
        }

        val xuid = resolvedXuid

        // 5. Check Geyser Global Linking (linked players log into Floodgate using their Java UUID & username)
        if (plugin.config.getBoolean("geyser.resolve-global-links", true)) {
            val link = GeyserGlobalApi.lookupGlobalLink(xuid)
            if (link != null) {
                return BedrockResolution.Found(
                    uuid = link.javaUuid,
                    javaUsername = link.javaUsername,
                    gamertag = canonicalGamertag,
                    xuid = xuid,
                    isLinkedJava = true
                )
            }
        }

        val floodgateUuid = BedrockUtil.floodgateUuidFromXuid(xuid)
        val javaUsername = formatBedrockName(canonicalGamertag)
        return BedrockResolution.Found(
            uuid = floodgateUuid,
            javaUsername = javaUsername,
            gamertag = canonicalGamertag,
            xuid = xuid,
            isLinkedJava = false
        )
    }

    private fun findOnlineBedrockPlayer(gamertag: String): Player? {
        val candidates = BedrockUtil.candidateUsernames(gamertag, usernamePrefix, replaceSpaces)
            .mapTo(HashSet()) { it.lowercase() }
        return Bukkit.getOnlinePlayers().firstOrNull { p ->
            val gt = getBedrockGamertag(p.uniqueId, p.name).lowercase()
            p.name.lowercase() in candidates || gt in candidates
        }
    }

    /**
     * Extracts the Mojang texture hash from an online player's profile (Floodgate automatically
     * uploads Bedrock skins to Paper's PlayerProfile) and caches it for web avatar rendering.
     */
    fun cacheOnlineBedrockSkin(player: Player) {
        val xuid = getXuid(player.uniqueId)?.let(BedrockUtil::parseXuid) ?: return
        val textureId = extractSkinTextureIdFromProfile(player) ?: return
        GeyserGlobalApi.cacheSkinTextureId(xuid, textureId)
    }

    fun extractSkinTextureIdFromProfile(player: Player): String? {
        return runCatching {
            val url = player.playerProfile.textures.skin?.toString() ?: return null
            val idx = url.lastIndexOf('/')
            if (idx >= 0 && idx < url.length - 1) url.substring(idx + 1).takeIf { it.isNotBlank() } else null
        }.getOrNull()
    }

    /**
     * Synchronizes Paper's native `whitelist.json` cleanly for both Java and Floodgate Bedrock players.
     * Must be called on the main server thread.
     */
    fun syncBukkitWhitelist(uuid: UUID, javaUsername: String, whitelisted: Boolean) {
        if (!plugin.config.getBoolean("whitelist.sync-bukkit-whitelist", true)) return

        if (isEnabled && BedrockUtil.isFloodgateUuid(uuid) && isFloodgateHooked) {
            val fwhitelistCmd = Bukkit.getPluginCommand("fwhitelist")
            if (fwhitelistCmd != null) {
                val gamertag = BedrockUtil.stripPrefix(javaUsername, usernamePrefix)
                val quoted = if (' ' in gamertag) "\"$gamertag\"" else gamertag
                val sub = if (whitelisted) "add" else "remove"
                val dispatched = runCatching {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "fwhitelist $sub $quoted")
                }.getOrDefault(false)
                if (dispatched) return
            }
        }

        runCatching {
            Bukkit.getOfflinePlayer(uuid).isWhitelisted = whitelisted
        }.onFailure {
            plugin.logger.warning("Failed to sync Bukkit whitelist for $javaUsername ($uuid): ${it.message}")
        }
    }

    /** Opens the native Bedrock Cumulus Main Form if supported; returns false to fall back to Chest GUI. */
    fun openMainMenu(player: Player): Boolean {
        if (!canSendForms || !isBedrockPlayer(player)) return false
        return runCatching { formsBridge?.openMainForm(player) == true }
            .onFailure { plugin.logger.warning("Failed to open Bedrock main form for ${player.name}: ${it.message}") }
            .getOrDefault(false)
    }

    /** Opens the native Bedrock Cumulus Vouch Form if supported; returns false to fall back to Chest GUI. */
    fun openVouchMenu(player: Player): Boolean {
        if (!canSendForms || !isBedrockPlayer(player)) return false
        return runCatching { formsBridge?.openVouchForm(player) == true }
            .onFailure { plugin.logger.warning("Failed to open Bedrock vouch form for ${player.name}: ${it.message}") }
            .getOrDefault(false)
    }

    private fun isFloodgateAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.floodgate.api.FloodgateApi")
        Bukkit.getPluginManager().isPluginEnabled("floodgate")
    }.getOrDefault(false)

    private fun isGeyserAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.geyser.api.GeyserApi")
        Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")
    }.getOrDefault(false)

    private fun isCumulusAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.cumulus.form.SimpleForm")
        true
    }.getOrDefault(false)
}
