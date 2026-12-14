package me.gergerapex1.sponsys.web

import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import me.gergerapex1.sponsys.service.ActionResult
import me.gergerapex1.sponsys.service.PenaltySeverity
import java.io.File
import java.util.UUID

/**
 * Configures which server platform starts the embedded Javalin web server (`web.host-on` in `config.yml`).
 */
enum class WebHostTarget {
    PAPER,
    VELOCITY,
    BOTH;

    companion object {
        fun parse(raw: String?): WebHostTarget = when (raw?.trim()?.uppercase()) {
            "VELOCITY", "PROXY" -> VELOCITY
            "BOTH", "ALL" -> BOTH
            else -> PAPER
        }
    }
}

/**
 * Platform adapter interface allowing [WebServerManager] to run identically on Paper or Velocity
 * without touching `org.bukkit.*` or `com.velocitypowered.*` APIs directly.
 */
interface WebHost {
    val platformName: String
    val dataFolder: File
    val pluginClassLoader: ClassLoader
    val db: DatabaseManager

    // Web server lifecycle & config
    val webEnabled: Boolean
    val webHostOnRaw: String
    val shouldStartWebServer: Boolean
    val webBindHost: String
    val webPort: Int
    val publicUrl: String
    val serverName: String
    val serverAddress: String
    val adminToken: String
    val referralExpiryDays: Int
    val mojangLookup: Boolean
    val trustProxyHeaders: Boolean
    fun queryServerOnlineMode(): Boolean

    // Whitelist & Trust settings
    val whitelistEnabled: Boolean
    val requireReferral: Boolean
    val memberThreshold: Int
    val sponsorThreshold: Int
    val graduationMinutes: Int

    // Velocity API auth settings
    val velocityMainServer: String
    val velocityLimboServer: String
    val velocityApiToken: String
    val velocityRequireApiToken: Boolean
    val velocityAllowedIps: List<String>

    // Geyser / Bedrock settings & resolution
    val geyserEnabled: Boolean
    val bedrockPrefix: String
    val bedrockReplaceSpaces: Boolean
    val bedrockAddress: String
    val bedrockPort: Int
    fun isBedrockPlayer(uuid: UUID?): Boolean
    fun isBedrockInput(raw: String, explicitPlatform: String? = null): Boolean
    fun getXuid(uuid: UUID?): String?
    fun candidateNames(raw: String): List<String>
    fun resolveBedrockAccount(rawInput: String): BedrockResolution

    // Live player state
    val onlinePlayerUuids: Set<UUID>
    fun isOperatorOrBypass(uuid: UUID): Boolean

    // Logging & async execution
    fun logInfo(message: String)
    fun logWarn(message: String)
    fun logError(message: String)
    fun runAsync(task: Runnable)

    // Trust calculations
    fun availableSlots(profile: TrustProfile): Int =
        (profile.maxSlots - profile.usedSlots - db.countPendingReferrals(profile.uuid)).coerceAtLeast(0)

    fun tierOf(score: Int): String = when {
        score >= 80 -> "ELDER"
        score >= sponsorThreshold -> "SPONSOR"
        score >= memberThreshold -> "MEMBER"
        else -> "UNVERIFIED"
    }

    // Registration & Whitelist callbacks
    fun onPlayerRegistered(
        uuid: UUID,
        resolvedName: String,
        sponsorUuid: UUID?,
        syncWhitelist: Boolean
    )

    // Admin actions
    fun cancelReferral(referralId: Int, actor: String): ActionResult
    fun addWhitelistResolved(uuid: UUID, javaUsername: String, actor: String, detail: String): ActionResult
    fun addWhitelist(targetNameOrUuid: String, actor: String): ActionResult
    fun removeWhitelist(targetNameOrUuid: String, actor: String): ActionResult
    fun penalize(targetUuid: UUID, severity: PenaltySeverity, actor: String, reason: String?): ActionResult
    fun setScore(targetUuid: UUID, score: Int, actor: String): ActionResult
    fun adminRevoke(targetUuid: UUID, actor: String): ActionResult
    fun forceGraduate(targetUuid: UUID, actor: String): ActionResult
    fun adminChangeSponsor(targetUuid: UUID, newSponsorRaw: String, actor: String): ActionResult
}
