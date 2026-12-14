package me.gergerapex1.sponsys.web

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import me.gergerapex1.sponsys.service.ActionResult
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.service.TrustService
import org.bukkit.Bukkit
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Paper / Bukkit implementation of [WebHost].
 * Hop-schedules mutating game actions onto Paper's main server thread via [Bukkit.getScheduler].
 */
class PaperWebHost(
    private val plugin: Sponsys,
    override val db: DatabaseManager,
    private val service: TrustService
) : WebHost {

    override val platformName: String = "Paper"
    override val dataFolder: File get() = plugin.dataFolder
    override val pluginClassLoader: ClassLoader get() = plugin.javaClass.classLoader

    override val webEnabled: Boolean
        get() = plugin.config.getBoolean("web.enabled", true)

    override val webHostOnRaw: String
        get() = plugin.config.getString("web.host-on", "PAPER").orEmpty().trim().ifBlank { "PAPER" }

    override val shouldStartWebServer: Boolean
        get() = webEnabled && WebHostTarget.parse(webHostOnRaw).let {
            it == WebHostTarget.PAPER || it == WebHostTarget.BOTH
        }

    override val webBindHost: String
        get() = plugin.config.getString("web.host", "0.0.0.0") ?: "0.0.0.0"

    override val webPort: Int
        get() = plugin.config.getInt("web.port", 8080)

    override val publicUrl: String
        get() = plugin.velocityHook.getPublicUrl()

    override val serverName: String
        get() = plugin.config.getString("web.server-name", "Minecraft Server") ?: "Minecraft Server"

    override val serverAddress: String
        get() = plugin.config.getString("web.server-address", "") ?: ""

    override val adminToken: String
        get() = plugin.config.getString("web.admin-token").orEmpty()

    override val referralExpiryDays: Int
        get() = service.referralExpiryDays

    override val mojangLookup: Boolean
        get() = plugin.config.getBoolean("web.mojang-lookup", true)

    override val trustProxyHeaders: Boolean
        get() = plugin.config.getBoolean("web.trust-proxy-headers", false)

    override fun queryServerOnlineMode(): Boolean = Bukkit.getOnlineMode()

    override val whitelistEnabled: Boolean
        get() = plugin.config.getBoolean("whitelist.enabled", true)

    override val requireReferral: Boolean
        get() = plugin.config.getBoolean("whitelist.require-referral", false)

    override val memberThreshold: Int
        get() = service.memberThreshold

    override val sponsorThreshold: Int
        get() = service.sponsorThreshold

    override val graduationMinutes: Int
        get() = service.graduationMinutes

    override val velocityMainServer: String
        get() = plugin.velocityHook.mainServer

    override val velocityLimboServer: String
        get() = plugin.velocityHook.limboServer

    override val velocityApiToken: String
        get() = plugin.config.getString("velocity.api-token").orEmpty().trim()

    override val velocityRequireApiToken: Boolean
        get() = plugin.config.getBoolean("velocity.require-api-token", true)

    override val velocityAllowedIps: List<String>
        get() = plugin.config.getStringList("velocity.allowed-ips")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    override val geyserEnabled: Boolean
        get() = plugin.geyserHook.isEnabled

    override val bedrockPrefix: String
        get() = plugin.geyserHook.usernamePrefix

    override val bedrockReplaceSpaces: Boolean
        get() = plugin.geyserHook.replaceSpaces

    override val bedrockAddress: String
        get() = plugin.geyserHook.bedrockAddress

    override val bedrockPort: Int
        get() = plugin.geyserHook.bedrockPort

    override fun isBedrockPlayer(uuid: UUID?): Boolean = plugin.geyserHook.isBedrockPlayer(uuid)

    override fun isBedrockInput(raw: String, explicitPlatform: String?): Boolean =
        plugin.geyserHook.isBedrockInput(raw, explicitPlatform)

    override fun getXuid(uuid: UUID?): String? = plugin.geyserHook.getXuid(uuid)

    override fun candidateNames(raw: String): List<String> = plugin.geyserHook.candidateNames(raw)

    override fun resolveBedrockAccount(rawInput: String): BedrockResolution =
        plugin.geyserHook.resolveBedrockAccount(rawInput)

    override val onlinePlayerUuids: Set<UUID>
        get() = plugin.onlinePlayers

    override fun isOperatorOrBypass(uuid: UUID): Boolean =
        runCatching { Bukkit.getOfflinePlayer(uuid).isOp }.getOrDefault(false)

    override fun logInfo(message: String) = plugin.logger.info(message)
    override fun logWarn(message: String) = plugin.logger.warning(message)
    override fun logError(message: String) = plugin.logger.severe(message)

    override fun runAsync(task: Runnable) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, task)
    }

    override fun availableSlots(profile: TrustProfile): Int = service.availableSlots(profile)
    override fun tierOf(score: Int): String = service.tierOf(score)

    override fun onPlayerRegistered(
        uuid: UUID,
        resolvedName: String,
        sponsorUuid: UUID?,
        syncWhitelist: Boolean
    ) {
        if (!plugin.isEnabled) return
        val candidates = candidateNames(resolvedName)
        Bukkit.getScheduler().runTask(plugin, Runnable {
            if (syncWhitelist) {
                plugin.geyserHook.syncBukkitWhitelist(uuid, resolvedName, true)
            }
            plugin.velocityHook.onPlayerWhitelisted(uuid, resolvedName)
            if (sponsorUuid != null) {
                Bukkit.getPlayer(sponsorUuid)?.sendMessage(
                    plugin.mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>$resolvedName registered on the website with your referral code. They'll be auto-vouched when they join.")
                )
                val joined = Bukkit.getPlayer(uuid)
                    ?: Bukkit.getPlayerExact(resolvedName)
                    ?: candidates.firstNotNullOfOrNull { Bukkit.getPlayerExact(it) }
                if (joined != null) service.applyPendingReferral(joined)
            }
        })
    }

    override fun cancelReferral(referralId: Int, actor: String): ActionResult =
        runOnMainThread { service.cancelReferral(referralId, actor) }

    override fun addWhitelistResolved(uuid: UUID, javaUsername: String, actor: String, detail: String): ActionResult =
        runOnMainThread { service.addWhitelistResolved(uuid, javaUsername, actor, detail) }

    override fun addWhitelist(targetNameOrUuid: String, actor: String): ActionResult =
        runOnMainThread { service.addWhitelist(targetNameOrUuid, actor) }

    override fun removeWhitelist(targetNameOrUuid: String, actor: String): ActionResult =
        runOnMainThread { service.removeWhitelist(targetNameOrUuid, actor) }

    override fun penalize(targetUuid: UUID, severity: PenaltySeverity, actor: String, reason: String?): ActionResult =
        runOnMainThread { service.penalize(targetUuid, severity, actor, reason) }

    override fun setScore(targetUuid: UUID, score: Int, actor: String): ActionResult =
        runOnMainThread { service.setScore(targetUuid, score, actor) }

    override fun adminRevoke(targetUuid: UUID, actor: String): ActionResult =
        runOnMainThread { service.adminRevoke(targetUuid, actor) }

    override fun forceGraduate(targetUuid: UUID, actor: String): ActionResult =
        runOnMainThread { service.forceGraduate(targetUuid, actor) }

    override fun adminChangeSponsor(targetUuid: UUID, newSponsorRaw: String, actor: String): ActionResult =
        runOnMainThread { service.adminChangeSponsor(targetUuid, newSponsorRaw, actor) }

    /** Executes [block] on Paper's main server thread and waits (bounded) for its result. */
    private fun runOnMainThread(block: () -> ActionResult): ActionResult {
        if (!plugin.isEnabled) return ActionResult.fail("Server is shutting down.")
        return try {
            Bukkit.getScheduler().callSyncMethod(plugin) { block() }.get(10, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            ActionResult.fail("The server did not respond in time (is it lagging?). The action may still apply.")
        } catch (e: Exception) {
            plugin.logger.warning("Admin action failed: ${e.message}")
            ActionResult.fail("Action failed: ${e.cause?.message ?: e.message}")
        }
    }
}
