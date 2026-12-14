package me.gergerapex1.sponsys.velocity

import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import me.gergerapex1.sponsys.hook.geyser.BedrockUtil
import me.gergerapex1.sponsys.hook.geyser.FloodgateApiAdapter
import me.gergerapex1.sponsys.hook.geyser.FloodgateRuntimeBridge
import me.gergerapex1.sponsys.hook.geyser.GeyserApiAdapter
import me.gergerapex1.sponsys.hook.geyser.GeyserGlobalApi
import me.gergerapex1.sponsys.hook.geyser.GeyserRuntimeBridge
import org.slf4j.Logger
import java.nio.charset.StandardCharsets
import java.util.UUID

internal interface VelocityLimboFormBridge {
    fun sendLimboForm(
        player: Player,
        mainServer: String,
        publicUrl: String,
        gamertag: String,
        statusNote: String?,
        onCheckNow: () -> Unit
    ): Boolean
}

/**
 * Velocity-side GeyserMC & Floodgate hook.
 * Safely detects Geyser-Velocity and Floodgate-Velocity without requiring them at runtime.
 */
class VelocityGeyserHook(
    private val proxy: ProxyServer,
    private val config: VelocityConfig,
    private val logger: Logger
) {
    private var geyserBridge: GeyserRuntimeBridge? = null
    private var floodgateBridge: FloodgateRuntimeBridge? = null
    private var formBridge: VelocityLimboFormBridge? = null

    val isEnabled: Boolean
        get() = config.geyserEnabled

    val isGeyserHooked: Boolean
        get() = geyserBridge != null

    val isFloodgateHooked: Boolean
        get() = floodgateBridge != null

    val usernamePrefix: String
        get() = floodgateBridge?.getPlayerPrefix()
            ?: geyserBridge?.getUsernamePrefix()
            ?: config.geyserUsernamePrefix

    val replaceSpaces: Boolean
        get() = config.geyserReplaceSpaces

    val bedrockAddress: String
        get() = config.geyserBedrockAddress

    val bedrockPort: Int
        get() = config.geyserBedrockPort

    fun initialize() {
        shutdown()
        if (!isEnabled) {
            logger.info("GeyserMC integration disabled in config.yml (geyser.enabled=false).")
            return
        }

        if (isFloodgateAvailable()) {
            runCatching {
                floodgateBridge = FloodgateApiAdapter()
                logger.info("Hooked into Floodgate on Velocity (prefix='${usernamePrefix}').")
            }.onFailure {
                logger.warn("Failed to initialize Floodgate hook on Velocity: ${it.message}")
            }
        }

        if (isGeyserAvailable()) {
            runCatching {
                geyserBridge = GeyserApiAdapter()
                logger.info("Hooked into GeyserMC on Velocity.")
            }.onFailure {
                logger.warn("Failed to initialize GeyserMC hook on Velocity: ${it.message}")
            }
        }

        if ((floodgateBridge != null || geyserBridge != null) && isCumulusAvailable()) {
            runCatching {
                formBridge = VelocityGeyserForms(this)
                logger.info("Bedrock Limbo Cumulus Forms enabled on Velocity.")
            }.onFailure {
                logger.warn("Failed to initialize Bedrock Limbo forms on Velocity: ${it.message}")
            }
        }
    }

    fun shutdown() {
        formBridge = null
        geyserBridge = null
        floodgateBridge = null
    }

    fun isBedrockPlayer(uuid: UUID?): Boolean {
        if (!isEnabled || uuid == null) return false
        if (runCatching { floodgateBridge?.isFloodgatePlayer(uuid) }.getOrNull() == true) return true
        if (runCatching { geyserBridge?.isBedrockPlayer(uuid) }.getOrNull() == true) return true
        return BedrockUtil.isFloodgateUuid(uuid)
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

    fun isBedrockInput(raw: String, explicitPlatform: String? = null): Boolean =
        isEnabled && BedrockUtil.isLikelyBedrockInput(raw, usernamePrefix, explicitPlatform)

    fun formatBedrockName(gamertag: String): String =
        BedrockUtil.formatBedrockJavaUsername(gamertag, usernamePrefix, replaceSpaces)

    fun candidateNames(raw: String): List<String> =
        if (!isEnabled) listOf(raw.trim()).filter { it.isNotEmpty() }
        else BedrockUtil.candidateUsernames(raw, usernamePrefix, replaceSpaces)

    /**
     * Resolves a Bedrock Xbox Gamertag on Velocity via live online proxy players, local Floodgate API,
     * or the Geyser Global API (including Geyser Global Linking).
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

        // 1. Check online Bedrock players on Velocity first (instant, no external HTTP call)
        val onlineMatch = findOnlineBedrockPlayer(cleanGamertag)
        if (onlineMatch != null) {
            val uuid = onlineMatch.uniqueId
            val xuid = getXuid(uuid)?.let(BedrockUtil::parseXuid)
            val realGamertag = getBedrockGamertag(uuid, onlineMatch.username)
            return BedrockResolution.Found(
                uuid = uuid,
                javaUsername = onlineMatch.username,
                gamertag = realGamertag,
                xuid = xuid,
                isLinkedJava = !BedrockUtil.isFloodgateUuid(uuid)
            )
        }

        // 2. Offline fallback if xbox-lookup is disabled
        if (!config.geyserXboxLookup) {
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

        // 3. Try Floodgate API installed on Velocity
        var resolvedXuid: Long? = null
        var canonicalGamertag = cleanGamertag
        val fgUuid = runCatching { floodgateBridge?.lookupUuidByGamertag(cleanGamertag) }.getOrNull()
        if (fgUuid != null && BedrockUtil.isFloodgateUuid(fgUuid)) {
            resolvedXuid = BedrockUtil.xuidFromFloodgateUuid(fgUuid)
        }

        // 4. Query Geyser Global API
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
                    logger.warn("Geyser Global API unavailable; registering Bedrock player '$cleanGamertag' by formatted username '$formattedFallbackName'.")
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

        // 5. Check Geyser Global Linking
        if (config.geyserResolveGlobalLinks) {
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
        return proxy.allPlayers.firstOrNull { p ->
            val gt = getBedrockGamertag(p.uniqueId, p.username).lowercase()
            p.username.lowercase() in candidates || gt in candidates
        }
    }

    fun shouldShowLimboForm(player: Player): Boolean =
        isEnabled && config.geyserLimboForm && formBridge != null && isBedrockPlayer(player.uniqueId)

    fun sendLimboForm(
        player: Player,
        mainServer: String,
        publicUrl: String,
        statusNote: String? = null,
        onCheckNow: () -> Unit
    ): Boolean {
        if (!shouldShowLimboForm(player)) return false
        val gamertag = getBedrockGamertag(player.uniqueId, player.username)
        return runCatching {
            formBridge?.sendLimboForm(player, mainServer, publicUrl, gamertag, statusNote, onCheckNow) == true
        }.onFailure {
            logger.warn("Failed to send Bedrock Limbo form to ${player.username}: ${it.message}")
        }.getOrDefault(false)
    }

    private fun isFloodgateAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.floodgate.api.FloodgateApi")
        proxy.pluginManager.getPlugin("floodgate").isPresent
    }.getOrDefault(false)

    private fun isGeyserAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.geyser.api.GeyserApi")
        proxy.pluginManager.getPlugin("geyser").isPresent
    }.getOrDefault(false)

    private fun isCumulusAvailable(): Boolean = runCatching {
        Class.forName("org.geysermc.cumulus.form.SimpleForm")
        true
    }.getOrDefault(false)
}
