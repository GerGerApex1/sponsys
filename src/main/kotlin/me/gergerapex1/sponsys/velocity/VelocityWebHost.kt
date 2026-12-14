package me.gergerapex1.sponsys.velocity

import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import me.gergerapex1.sponsys.service.ActionResult
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.web.WebHost
import me.gergerapex1.sponsys.web.WebServerManager
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.ceil

/**
 * Velocity proxy implementation of [WebHost].
 *
 * Mutates the shared SQLite/MySQL database directly, updates Velocity's in-memory Limbo/Whitelist state
 * immediately (instant Limbo -> Main server transfer!), messages online players across the proxy,
 * and broadcasts `sponsys:velocity` sync packets to the Paper backend when online players are present.
 */
class VelocityWebHost(
    private val velocity: SponsysVelocity,
    override val db: DatabaseManager
) : WebHost {

    private val mm: MiniMessage = MiniMessage.miniMessage()

    override val platformName: String = "Velocity"
    override val dataFolder: File get() = velocity.dataDirectory.toFile()
    override val pluginClassLoader: ClassLoader get() = velocity.javaClass.classLoader

    override val webEnabled: Boolean
        get() = velocity.config.webEnabled

    override val webHostOnRaw: String
        get() = velocity.config.webHostOn

    override val shouldStartWebServer: Boolean
        get() = velocity.config.shouldRunWebServerOnVelocity

    override val webBindHost: String
        get() = velocity.config.webHost

    override val webPort: Int
        get() = velocity.config.webPort

    override val publicUrl: String
        get() = velocity.effectivePublicUrlForWeb()

    override val serverName: String
        get() = velocity.config.webServerName

    override val serverAddress: String
        get() = velocity.config.webServerAddress

    override val adminToken: String
        get() = velocity.config.webAdminToken

    override val referralExpiryDays: Int
        get() = velocity.config.referralExpiryDays

    override val mojangLookup: Boolean
        get() = velocity.config.mojangLookup

    override val trustProxyHeaders: Boolean
        get() = velocity.config.trustProxyHeaders

    override fun queryServerOnlineMode(): Boolean = velocity.proxy.configuration.isOnlineMode

    override val whitelistEnabled: Boolean
        get() = velocity.config.whitelistEnabled

    override val requireReferral: Boolean
        get() = velocity.config.requireReferral

    override val memberThreshold: Int
        get() = velocity.config.memberThreshold

    override val sponsorThreshold: Int
        get() = velocity.config.sponsorThreshold

    override val graduationMinutes: Int
        get() = velocity.config.graduationMinutes

    override val velocityMainServer: String
        get() = velocity.resolveMainServer()?.serverInfo?.name ?: velocity.config.mainServer

    override val velocityLimboServer: String
        get() = velocity.resolveLimboServer()?.serverInfo?.name ?: velocity.config.limboServer

    override val velocityApiToken: String
        get() = velocity.config.apiToken

    override val velocityRequireApiToken: Boolean
        get() = velocity.config.requireApiToken

    override val velocityAllowedIps: List<String>
        get() = velocity.config.allowedIps

    override val geyserEnabled: Boolean
        get() = velocity.geyserHook.isEnabled

    override val bedrockPrefix: String
        get() = velocity.geyserHook.usernamePrefix

    override val bedrockReplaceSpaces: Boolean
        get() = velocity.geyserHook.replaceSpaces

    override val bedrockAddress: String
        get() = velocity.geyserHook.bedrockAddress

    override val bedrockPort: Int
        get() = velocity.geyserHook.bedrockPort

    override fun isBedrockPlayer(uuid: UUID?): Boolean = velocity.geyserHook.isBedrockPlayer(uuid)

    override fun isBedrockInput(raw: String, explicitPlatform: String?): Boolean =
        velocity.geyserHook.isBedrockInput(raw, explicitPlatform)

    override fun getXuid(uuid: UUID?): String? = velocity.geyserHook.getXuid(uuid)

    override fun candidateNames(raw: String): List<String> = velocity.geyserHook.candidateNames(raw)

    override fun resolveBedrockAccount(rawInput: String): BedrockResolution =
        velocity.geyserHook.resolveBedrockAccount(rawInput)

    override val onlinePlayerUuids: Set<UUID>
        get() = velocity.proxy.allPlayers.mapTo(HashSet()) { it.uniqueId }

    override fun isOperatorOrBypass(uuid: UUID): Boolean =
        velocity.proxy.getPlayer(uuid)
            .map { it.hasPermission("trustsponsor.whitelist.bypass") || it.hasPermission("trustsponsor.admin") }
            .orElse(false)

    override fun logInfo(message: String) = velocity.logger.info(message)
    override fun logWarn(message: String) = velocity.logger.warn(message)
    override fun logError(message: String) = velocity.logger.error(message)

    override fun runAsync(task: Runnable) {
        velocity.proxy.scheduler.buildTask(velocity, task).schedule()
    }

    override fun onPlayerRegistered(
        uuid: UUID,
        resolvedName: String,
        sponsorUuid: UUID?,
        syncWhitelist: Boolean
    ) {
        velocity.onWebWhitelistAdded(uuid, resolvedName, sponsorUuid, syncWhitelist)
        if (sponsorUuid != null) {
            velocity.proxy.getPlayer(sponsorUuid).ifPresent { sponsorOnline ->
                sponsorOnline.sendMessage(
                    mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>$resolvedName registered on the website with your referral code. They'll be auto-vouched when they join.")
                )
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Admin Actions on Velocity
    // ------------------------------------------------------------------------------------------

    override fun cancelReferral(referralId: Int, actor: String): ActionResult {
        val referral = db.getPendingReferralById(referralId) ?: return ActionResult.fail("Referral #$referralId not found.")
        if (referral.status != "PENDING") return ActionResult.fail("Referral #$referralId is already ${referral.status}.")
        db.resolvePendingReferral(referralId, "CANCELLED")
        db.logAudit(actor, "CANCEL_REFERRAL", referral.minecraftUsername, "Referral #$referralId by ${referral.sponsorName}")
        return ActionResult.ok("Cancelled referral #$referralId for ${referral.minecraftUsername}. The sponsor's reserved slot is free again.")
    }

    override fun addWhitelistResolved(uuid: UUID, javaUsername: String, actor: String, detail: String): ActionResult {
        val candidates = candidateNames(javaUsername)
        if (db.isWhitelisted(uuid, javaUsername, candidates)) {
            return ActionResult.fail("$javaUsername is already whitelisted.")
        }
        db.addWhitelist(uuid, javaUsername, actor)
        db.logAudit(actor, "WHITELIST_ADD", javaUsername, detail)
        velocity.onWebWhitelistAdded(uuid, javaUsername, sponsorUuid = null, syncNativeWhitelist = true)
        return ActionResult.ok("Added $javaUsername to the whitelist.")
    }

    override fun addWhitelist(targetNameOrUuid: String, actor: String): ActionResult {
        val trimmed = targetNameOrUuid.trim()
        val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()

        val (uuid, name) = if (parsedUuid != null) {
            val online = velocity.proxy.getPlayer(parsedUuid).orElse(null)
            val profile = db.getProfile(parsedUuid)
            parsedUuid to (online?.username ?: profile?.username ?: trimmed)
        } else {
            val online = velocity.findPlayerOnProxy(null, trimmed)
            val profile = db.findProfile(trimmed, candidateNames(trimmed))
            when {
                online != null -> online.uniqueId to online.username
                profile != null -> profile.uuid to profile.username
                queryServerOnlineMode() && mojangLookup -> {
                    when (val lookup = WebServerManager.lookupMojangAccount(trimmed)) {
                        is WebServerManager.MojangLookup.Found -> lookup.uuid to lookup.name
                        WebServerManager.MojangLookup.NotFound -> {
                            return ActionResult.fail("No Java Minecraft account named '$trimmed' exists.")
                        }
                        WebServerManager.MojangLookup.Unavailable -> {
                            UUID.nameUUIDFromBytes("OfflinePlayer:$trimmed".toByteArray(StandardCharsets.UTF_8)) to trimmed
                        }
                    }
                }
                else -> UUID.nameUUIDFromBytes("OfflinePlayer:$trimmed".toByteArray(StandardCharsets.UTF_8)) to trimmed
            }
        }

        return addWhitelistResolved(uuid, name, actor, "Manually added")
    }

    override fun removeWhitelist(targetNameOrUuid: String, actor: String): ActionResult {
        val trimmed = targetNameOrUuid.trim()
        val candidates = candidateNames(trimmed)
        val knownProfile = db.findProfile(trimmed, candidates)
        val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()
        val online = velocity.findPlayerOnProxy(parsedUuid ?: knownProfile?.uuid, trimmed)

        val name = online?.username ?: knownProfile?.username ?: trimmed
        val uuid = online?.uniqueId
            ?: knownProfile?.uuid
            ?: parsedUuid
            ?: UUID.nameUUIDFromBytes("OfflinePlayer:$name".toByteArray(StandardCharsets.UTF_8))

        val allCandidates = (candidates + candidateNames(name)).distinct()
        val removedByTarget = db.removeWhitelist(trimmed, actor, allCandidates)
        val removedByName = if (!name.equals(trimmed, ignoreCase = true)) db.removeWhitelist(name, actor, allCandidates) else false
        val removedByUuid = db.removeWhitelist(uuid.toString(), actor, allCandidates)
        val removed = removedByTarget || removedByName || removedByUuid

        velocity.onWebWhitelistRemoved(uuid, name)

        return if (removed || online != null) {
            ActionResult.ok("Removed $name from the whitelist.")
        } else {
            ActionResult.fail("$name was not on the whitelist.")
        }
    }

    override fun setScore(targetUuid: UUID, score: Int, actor: String): ActionResult {
        val target = db.getProfile(targetUuid) ?: return ActionResult.fail("Player not found.")
        val clamped = score.coerceIn(0, 100)
        db.setTrustScore(targetUuid, clamped)
        db.logAudit(actor, "SET_SCORE", target.username, "${target.trustScore} -> $clamped")

        velocity.proxy.getPlayer(targetUuid).ifPresent { online ->
            online.sendMessage(mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Staff set your Trust Score to <aqua>$clamped</aqua>."))
        }
        velocity.syncBackendTrustChanged(listOf(targetUuid))
        return ActionResult.ok("Set ${target.username}'s Trust Score to $clamped.")
    }

    override fun adminRevoke(targetUuid: UUID, actor: String): ActionResult {
        val sponsee = db.getProfile(targetUuid) ?: return ActionResult.fail("Player not found.")
        val removed = db.forceRevokeSponsorship(targetUuid)
            ?: return ActionResult.fail("${sponsee.username} has no sponsorship to revoke.")
        val sponsorName = db.getProfile(removed.sponsorUuid)?.username ?: "unknown"
        db.logAudit(actor, "ADMIN_REVOKE", sponsee.username, "Removed ${removed.status} sponsorship by $sponsorName")

        velocity.proxy.getPlayer(targetUuid).ifPresent { online ->
            online.sendMessage(mm.deserialize("<red><bold>[TRUST]</bold> Staff removed your sponsorship link."))
        }
        velocity.proxy.getPlayer(removed.sponsorUuid).ifPresent { sponsorOnline ->
            sponsorOnline.sendMessage(
                mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <yellow>Staff removed your sponsorship of <gold><sponsee></gold>. Any reserved slot was refunded.",
                    Placeholder.unparsed("sponsee", sponsee.username)
                )
            )
        }

        val cmdKey = if (removed.status == "ACTIVE") "settings.commands.on-demote" else ""
        velocity.syncBackendTrustChanged(listOf(removed.sponsorUuid, targetUuid), cmdKey, sponsee.username)
        return ActionResult.ok("Revoked ${removed.status} sponsorship of ${sponsee.username} (sponsor: $sponsorName).")
    }

    override fun forceGraduate(targetUuid: UUID, actor: String): ActionResult {
        val sponsee = db.getProfile(targetUuid) ?: return ActionResult.fail("Player not found.")
        val sponsorUuid = db.forceGraduate(targetUuid)
            ?: return ActionResult.fail("${sponsee.username} has no ACTIVE sponsorship to graduate.")
        val sponsorName = db.getProfile(sponsorUuid)?.username ?: "unknown"
        db.logAudit(actor, "FORCE_GRADUATE", sponsee.username, "Sponsor: $sponsorName")

        velocity.proxy.getPlayer(targetUuid).ifPresent { online ->
            online.sendMessage(
                mm.deserialize("<gold><bold>[TRUST]</bold> <aqua>Congratulations! You have graduated from your sponsorship probation!")
            )
        }
        velocity.proxy.getPlayer(sponsorUuid).ifPresent { sponsorOnline ->
            sponsorOnline.sendMessage(
                mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <green>Your sponsee <yellow><sponsee></yellow> graduated! You earned <bold>+10 Trust</bold> and your slot was refunded.",
                    Placeholder.unparsed("sponsee", sponsee.username)
                )
            )
        }

        velocity.syncBackendTrustChanged(listOf(sponsorUuid, targetUuid))
        return ActionResult.ok("Force-graduated ${sponsee.username}. $sponsorName received +10 Trust and a refunded slot.")
    }

    override fun adminChangeSponsor(targetUuid: UUID, newSponsorRaw: String, actor: String): ActionResult {
        val sponsee = db.getProfile(targetUuid) ?: return ActionResult.fail("Sponsee player not found.")
        val newSponsor = db.findProfile(newSponsorRaw, candidateNames(newSponsorRaw))
            ?: return ActionResult.fail("New sponsor '$newSponsorRaw' not found.")

        if (newSponsor.uuid == sponsee.uuid) {
            return ActionResult.fail("A player cannot sponsor themselves.")
        }
        if (newSponsor.trustScore < sponsorThreshold) {
            return ActionResult.fail("${newSponsor.username} needs at least $sponsorThreshold Trust Score to sponsor players (currently ${newSponsor.trustScore}).")
        }
        if (availableSlots(newSponsor) <= 0) {
            return ActionResult.fail("${newSponsor.username} has no free sponsor slots available (${newSponsor.usedSlots}/${newSponsor.maxSlots}).")
        }

        // Prevent circular sponsorship by walking sponsor UUID ancestors
        var cursor: UUID? = newSponsor.uuid
        var depth = 0
        while (cursor != null && depth < 16) {
            if (cursor == sponsee.uuid) {
                return ActionResult.fail("Circular sponsorship detected: ${sponsee.username} is already an ancestor of ${newSponsor.username}.")
            }
            cursor = db.getSponsorshipBySponsee(cursor)?.sponsorUuid
            depth++
        }

        val currentSponsorship = db.getSponsorshipBySponsee(sponsee.uuid)
        if (currentSponsorship != null && currentSponsorship.sponsorUuid == newSponsor.uuid) {
            return ActionResult.fail("${newSponsor.username} is already ${sponsee.username}'s sponsor.")
        }

        val oldSponsorName = currentSponsorship?.let { db.getProfile(it.sponsorUuid)?.username } ?: "None"
        val oldSponsorUuid = currentSponsorship?.sponsorUuid

        if (db.changeSponsor(sponsee.uuid, newSponsor.uuid) == null) {
            return ActionResult.fail("Failed to change sponsor in database.")
        }

        db.logAudit(actor, "CHANGE_SPONSOR", sponsee.username, "Changed sponsor from $oldSponsorName to ${newSponsor.username}")
        db.addWhitelist(sponsee.uuid, sponsee.username, "SPONSOR:${newSponsor.username}")
        velocity.onWebWhitelistAdded(sponsee.uuid, sponsee.username, sponsorUuid = null, syncNativeWhitelist = true)

        val changedUuids = buildList {
            add(sponsee.uuid)
            add(newSponsor.uuid)
            if (oldSponsorUuid != null) add(oldSponsorUuid)
        }
        velocity.syncBackendTrustChanged(changedUuids, "settings.commands.on-vouch", sponsee.username)

        velocity.proxy.getPlayer(sponsee.uuid).ifPresent { online ->
            online.sendMessage(mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Staff updated your sponsor to <aqua>${newSponsor.username}</aqua>."))
        }
        if (oldSponsorUuid != null) {
            velocity.proxy.getPlayer(oldSponsorUuid).ifPresent { oldOnline ->
                oldOnline.sendMessage(
                    mm.deserialize(
                        "<gold><bold>[TRUST]</bold> <yellow>Staff reassigned your sponsee <gold><sponsee></gold> to <aqua><new_sponsor></aqua>. Your sponsor slot was refunded.",
                        Placeholder.unparsed("sponsee", sponsee.username),
                        Placeholder.unparsed("new_sponsor", newSponsor.username)
                    )
                )
            }
        }
        velocity.proxy.getPlayer(newSponsor.uuid).ifPresent { newOnline ->
            newOnline.sendMessage(
                mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <green>Staff assigned <yellow><sponsee></yellow> as your new sponsee! Your Trust Score is linked to their behavior.",
                    Placeholder.unparsed("sponsee", sponsee.username)
                )
            )
        }

        return ActionResult.ok("Changed ${sponsee.username}'s sponsor from $oldSponsorName to ${newSponsor.username}.")
    }

    override fun penalize(targetUuid: UUID, severity: PenaltySeverity, actor: String, reason: String?): ActionResult {
        val offender = db.getProfile(targetUuid) ?: return ActionResult.fail("Player not found.")
        val setting = velocity.config.penalties[severity]
        val sponseePenalty = setting?.sponseePenalty ?: when (severity) {
            PenaltySeverity.WARN -> 10
            PenaltySeverity.TEMPBAN -> 30
            PenaltySeverity.PERMBAN -> 100
        }
        val sponsorCollateral = setting?.sponsorCollateral ?: when (severity) {
            PenaltySeverity.WARN -> 5
            PenaltySeverity.TEMPBAN -> 25
            PenaltySeverity.PERMBAN -> 50
        }
        val finalReason = reason?.takeIf { it.isNotBlank() }?.take(200) ?: "Collateral penalty ($severity)"

        db.adjustTrustScore(offender.uuid, -sponseePenalty)
        val sponsorship = db.getSponsorshipBySponsee(offender.uuid)

        var summary = "Penalized ${offender.username} (-$sponseePenalty)"
        var sponsorName: String? = null

        if (sponsorship != null) {
            val finalCollateral = if (sponsorship.status == "GRADUATED") {
                ceil(sponsorCollateral * 0.25).toInt()
            } else {
                sponsorCollateral
            }

            db.adjustTrustScore(sponsorship.sponsorUuid, -finalCollateral)
            if (sponsorship.status != "GRADUATED" && sponsorCollateral >= 25) {
                db.markSponsorshipPenalized(sponsorship.id)
            }

            sponsorName = db.getProfile(sponsorship.sponsorUuid)?.username
            summary += " and their sponsor ${sponsorName ?: "unknown"} (-$finalCollateral collateral)."

            velocity.proxy.getPlayer(sponsorship.sponsorUuid).ifPresent { sponsorOnline ->
                sponsorOnline.sendMessage(
                    mm.deserialize(
                        "<dark_red><bold>[COLLATERAL ALERT]</bold> <red>Your sponsee <yellow><offender></yellow> was penalized (${severity.name}). You lost <bold>$finalCollateral Trust Score</bold>!",
                        Placeholder.unparsed("offender", offender.username)
                    )
                )
            }
        } else {
            summary += ". They had no sponsor."
        }

        // Delegate enforcement to Paper backend if reachable via plugin messaging; otherwise enforce directly on Velocity
        val delegatedToPaper = velocity.syncBackendEnforcePenalty(
            offenderUuid = offender.uuid,
            severity = severity,
            reason = finalReason,
            sponsorName = sponsorName,
            sponsorUuid = sponsorship?.sponsorUuid,
            actor = actor
        )

        if (!delegatedToPaper) {
            enforcePenaltyOnProxy(offender.uuid, offender.username, severity, finalReason, sponsorName, setting)
        }

        db.logAudit(actor, "PENALIZE_${severity.name}", offender.username, "$finalReason | $summary")
        return ActionResult.ok(summary)
    }

    private fun enforcePenaltyOnProxy(
        offenderUuid: UUID,
        offenderName: String,
        severity: PenaltySeverity,
        reason: String,
        sponsorName: String?,
        setting: VelocityConfig.PenaltySetting?
    ) {
        val customCmd = setting?.command.orEmpty()
        if (customCmd.isNotBlank()) {
            val cmd = customCmd
                .replace("%player%", offenderName)
                .replace("%reason%", reason)
                .replace("%sponsor%", sponsorName ?: "none")
            velocity.proxy.commandManager.executeAsync(velocity.proxy.consoleCommandSource, cmd)
            return
        }

        if (velocity.config.libertyBansEnabled &&
            velocity.config.libertyBansEnforce &&
            velocity.proxy.pluginManager.getPlugin("libertybans").isPresent
        ) {
            val lbTemplate = velocity.config.libertyBansProxyCommands[severity].orEmpty()
            if (lbTemplate.isNotBlank()) {
                val durationMin = setting?.banDurationMinutes ?: 4320L
                val cmd = lbTemplate
                    .replace("%player%", offenderName)
                    .replace("%reason%", reason)
                    .replace("%duration_minutes%", durationMin.toString())
                velocity.proxy.commandManager.executeAsync(velocity.proxy.consoleCommandSource, cmd)
                return
            }
        }

        val online = velocity.proxy.getPlayer(offenderUuid).orElse(null) ?: return
        when (severity) {
            PenaltySeverity.WARN -> online.sendMessage(
                mm.deserialize(
                    "<dark_red><bold>[WARNING]</bold> <red>You have received a formal warning: <yellow><reason></yellow>. Your sponsor shares the consequences.",
                    Placeholder.unparsed("reason", reason)
                )
            )

            PenaltySeverity.TEMPBAN, PenaltySeverity.PERMBAN -> {
                val temporary = severity == PenaltySeverity.TEMPBAN
                online.disconnect(
                    mm.deserialize(
                        "<red><bold>You have been ${if (temporary) "temporarily" else "permanently"} banned.</bold>\n<gray><reason>",
                        Placeholder.unparsed("reason", reason)
                    )
                )
            }
        }
    }
}
