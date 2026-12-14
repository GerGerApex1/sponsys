package me.gergerapex1.sponsys.service

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import org.bukkit.BanList
import org.bukkit.Bukkit
import org.bukkit.ban.ProfileBanList
import org.bukkit.entity.Player
import java.time.Duration
import java.util.UUID
import kotlin.math.ceil

/** Result of a trust action; [message] is plain text so it can be shown in chat or returned as JSON. */
data class ActionResult(val success: Boolean, val message: String) {
    fun toComponent(): Component = Component.text(message, if (success) NamedTextColor.GREEN else NamedTextColor.RED)

    companion object {
        fun ok(message: String) = ActionResult(true, message)
        fun fail(message: String) = ActionResult(false, message)
    }
}

enum class PenaltySeverity { WARN, TEMPBAN, PERMBAN }

/**
 * Central business logic shared by the command, the chest GUI and the web API.
 *
 * Every method that mutates state may dispatch console commands, ban, kick or message players,
 * so they MUST be called on the main server thread (the web server hops onto it via callSyncMethod).
 */
class TrustService(private val plugin: Sponsys, private val db: DatabaseManager) {

    private val mm get() = plugin.mm
    private val config get() = plugin.config

    val memberThreshold: Int get() = config.getInt("settings.member-threshold", 20)
    val sponsorThreshold: Int get() = config.getInt("settings.sponsor-threshold", 50)
    val graduationMinutes: Int get() = config.getInt("settings.graduation-playtime-minutes", 1200)
    val referralExpiryDays: Int get() = config.getInt("web.referral-expiry-days", 7).coerceAtLeast(1)

    /** Free sponsor slots, counting web referrals that are still waiting for the player to join. */
    fun availableSlots(profile: TrustProfile): Int =
        (profile.maxSlots - profile.usedSlots - db.countPendingReferrals(profile.uuid)).coerceAtLeast(0)

    fun tierOf(score: Int): String = when {
        score >= 80 -> "ELDER"
        score >= sponsorThreshold -> "SPONSOR"
        score >= memberThreshold -> "MEMBER"
        else -> "UNVERIFIED"
    }

    // ------------------------------------------------------------------------------------------
    // Vouching / revoking
    // ------------------------------------------------------------------------------------------

    fun vouch(sponsor: Player, target: Player): ActionResult {
        if (target.uniqueId == sponsor.uniqueId) return ActionResult.fail("You cannot sponsor yourself!")

        // Prevent Alt-Account Self-Vouching via IP check
        val sponsorIp = sponsor.address?.address
        val targetIp = target.address?.address
        if (sponsorIp != null && sponsorIp == targetIp && !sponsor.isOp) {
            return ActionResult.fail("You cannot sponsor a player on the same IP address!")
        }

        val sponsorProfile = db.getProfile(sponsor.uniqueId) ?: return ActionResult.fail("Your trust profile could not be loaded.")
        if (sponsorProfile.trustScore < sponsorThreshold) {
            return ActionResult.fail("You need at least $sponsorThreshold Trust Score to sponsor players. (Current: ${sponsorProfile.trustScore})")
        }
        val pending = db.countPendingReferrals(sponsor.uniqueId)
        if (sponsorProfile.usedSlots + pending >= sponsorProfile.maxSlots) {
            val extra = if (pending > 0) " ($pending reserved by pending web referrals)" else ""
            return ActionResult.fail("You have used all your sponsor slots (${sponsorProfile.usedSlots}/${sponsorProfile.maxSlots})$extra.")
        }

        val targetProfile = db.getProfile(target.uniqueId) ?: return ActionResult.fail("That player's profile could not be loaded.")
        if (targetProfile.trustScore >= memberThreshold) return ActionResult.fail("That player is already a verified member!")

        if (!db.createSponsorship(sponsor.uniqueId, target.uniqueId)) {
            return ActionResult.fail("Could not sponsor player (they may already have a sponsor).")
        }

        plugin.placeholderHook.invalidateCache(sponsor.uniqueId)
        plugin.placeholderHook.invalidateCache(target.uniqueId)
        plugin.luckPermsHook.onTrustChanged(sponsor.uniqueId)
        plugin.luckPermsHook.onTrustChanged(target.uniqueId)

        runConfiguredCommand("settings.commands.on-vouch", target.name)
        db.logAudit(sponsor.name, "VOUCH", target.name, "In-game vouch")
        target.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <green>You have been sponsored by <yellow><sponsor></yellow>! Probation restrictions lifted.",
                Placeholder.unparsed("sponsor", sponsor.name)
            )
        )
        return ActionResult.ok("You are now sponsoring ${target.name}! Your Trust Score is tied to their behavior until they graduate.")
    }

    /** Sponsor-initiated revoke (only their own ACTIVE sponsees). */
    fun revoke(sponsorUuid: UUID, sponsorName: String, sponseeUuid: UUID): ActionResult {
        val sponsee = db.getProfile(sponseeUuid) ?: return ActionResult.fail("Player not found.")
        if (!db.revokeSponsorship(sponsorUuid, sponseeUuid)) {
            return ActionResult.fail("You do not have an active sponsorship with that player.")
        }
        plugin.placeholderHook.invalidateCache(sponsorUuid)
        plugin.placeholderHook.invalidateCache(sponseeUuid)
        plugin.luckPermsHook.onTrustChanged(sponsorUuid)
        plugin.luckPermsHook.onTrustChanged(sponseeUuid)
        runConfiguredCommand("settings.commands.on-demote", sponsee.username)
        db.logAudit(sponsorName, "REVOKE", sponsee.username, "Revoked by sponsor")
        Bukkit.getPlayer(sponseeUuid)?.sendMessage(
            mm.deserialize("<red><bold>[TRUST]</bold> Your sponsor revoked their vouch! You are back on probation.")
        )
        return ActionResult.ok("You revoked your sponsorship of ${sponsee.username}. They have been placed back on probation.")
    }

    /** Staff-initiated revoke of any sponsorship. */
    fun adminRevoke(sponseeUuid: UUID, actor: String): ActionResult {
        val sponsee = db.getProfile(sponseeUuid) ?: return ActionResult.fail("Player not found.")
        val removed = db.forceRevokeSponsorship(sponseeUuid) ?: return ActionResult.fail("${sponsee.username} has no sponsorship to revoke.")
        val sponsorName = db.getProfile(removed.sponsorUuid)?.username ?: "unknown"

        plugin.placeholderHook.invalidateCache(removed.sponsorUuid)
        plugin.placeholderHook.invalidateCache(sponseeUuid)
        plugin.luckPermsHook.onTrustChanged(removed.sponsorUuid)
        plugin.luckPermsHook.onTrustChanged(sponseeUuid)

        if (removed.status == "ACTIVE") runConfiguredCommand("settings.commands.on-demote", sponsee.username)
        db.logAudit(actor, "ADMIN_REVOKE", sponsee.username, "Removed ${removed.status} sponsorship by $sponsorName")

        Bukkit.getPlayer(sponseeUuid)?.sendMessage(
            mm.deserialize("<red><bold>[TRUST]</bold> Staff removed your sponsorship link.")
        )
        Bukkit.getPlayer(removed.sponsorUuid)?.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <yellow>Staff removed your sponsorship of <gold><sponsee></gold>. Any reserved slot was refunded.",
                Placeholder.unparsed("sponsee", sponsee.username)
            )
        )
        return ActionResult.ok("Revoked ${removed.status} sponsorship of ${sponsee.username} (sponsor: $sponsorName).")
    }

    /** Staff-initiated reassignment of a sponsee to a new sponsor. */
    fun adminChangeSponsor(sponseeUuid: UUID, newSponsorRaw: String, actor: String): ActionResult {
        val sponsee = db.getProfile(sponseeUuid) ?: return ActionResult.fail("Sponsee player not found.")
        val newSponsor = db.findProfile(newSponsorRaw, plugin.geyserHook.candidateNames(newSponsorRaw))
            ?: return ActionResult.fail("New sponsor '$newSponsorRaw' not found.")

        if (newSponsor.uuid == sponsee.uuid) {
            return ActionResult.fail("A player cannot sponsor themselves.")
        }
        if (newSponsor.trustScore < sponsorThreshold) {
            return ActionResult.fail("${newSponsor.username} needs at least $sponsorThreshold Trust Score to sponsor players (currently ${newSponsor.trustScore}).")
        }
        val available = availableSlots(newSponsor)
        if (available <= 0) {
            return ActionResult.fail("${newSponsor.username} has no free sponsor slots available (${newSponsor.usedSlots}/${newSponsor.maxSlots}).")
        }

        // Prevent circular sponsorship
        val upwardsChain = db.getTrustChainUpwards(newSponsor.uuid)
        if (sponsee.username in upwardsChain) {
            return ActionResult.fail("Circular sponsorship detected: ${sponsee.username} is already an ancestor of ${newSponsor.username}.")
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
        runConfiguredCommand("settings.commands.on-vouch", sponsee.username)

        db.addWhitelist(sponsee.uuid, sponsee.username, "SPONSOR:${newSponsor.username}")
        plugin.geyserHook.syncBukkitWhitelist(sponsee.uuid, sponsee.username, true)
        plugin.velocityHook.onPlayerWhitelisted(sponsee.uuid, sponsee.username)

        plugin.placeholderHook.invalidateCache(sponsee.uuid)
        plugin.placeholderHook.invalidateCache(newSponsor.uuid)
        if (oldSponsorUuid != null) plugin.placeholderHook.invalidateCache(oldSponsorUuid)
        plugin.luckPermsHook.onTrustChanged(sponsee.uuid)
        plugin.luckPermsHook.onTrustChanged(newSponsor.uuid)
        if (oldSponsorUuid != null) plugin.luckPermsHook.onTrustChanged(oldSponsorUuid)

        // In-game messages
        Bukkit.getPlayer(sponsee.uuid)?.sendMessage(
            mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Staff updated your sponsor to <aqua>${newSponsor.username}</aqua>.")
        )
        if (oldSponsorUuid != null) {
            Bukkit.getPlayer(oldSponsorUuid)?.sendMessage(
                mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <yellow>Staff reassigned your sponsee <gold><sponsee></gold> to <aqua><new_sponsor></aqua>. Your sponsor slot was refunded.",
                    Placeholder.unparsed("sponsee", sponsee.username),
                    Placeholder.unparsed("new_sponsor", newSponsor.username)
                )
            )
        }
        Bukkit.getPlayer(newSponsor.uuid)?.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <green>Staff assigned <yellow><sponsee></yellow> as your new sponsee! Your Trust Score is linked to their behavior.",
                Placeholder.unparsed("sponsee", sponsee.username)
            )
        )

        return ActionResult.ok("Changed ${sponsee.username}'s sponsor from $oldSponsorName to ${newSponsor.username}.")
    }

    fun forceGraduate(sponseeUuid: UUID, actor: String): ActionResult {
        val sponsee = db.getProfile(sponseeUuid) ?: return ActionResult.fail("Player not found.")
        val sponsorUuid = db.forceGraduate(sponseeUuid)
            ?: return ActionResult.fail("${sponsee.username} has no ACTIVE sponsorship to graduate.")
        val sponsorName = db.getProfile(sponsorUuid)?.username ?: "unknown"
        plugin.placeholderHook.invalidateCache(sponsorUuid)
        plugin.placeholderHook.invalidateCache(sponseeUuid)
        plugin.luckPermsHook.onTrustChanged(sponsorUuid)
        plugin.luckPermsHook.onTrustChanged(sponseeUuid)
        db.logAudit(actor, "FORCE_GRADUATE", sponsee.username, "Sponsor: $sponsorName")
        announceGraduation(sponseeUuid, sponsee.username, sponsorUuid)
        return ActionResult.ok("Force-graduated ${sponsee.username}. $sponsorName received +10 Trust and a refunded slot.")
    }

    fun announceGraduation(sponseeUuid: UUID, sponseeName: String, sponsorUuid: UUID) {
        Bukkit.getPlayer(sponseeUuid)?.sendMessage(
            mm.deserialize("<gold><bold>[TRUST]</bold> <aqua>Congratulations! You have graduated from your sponsorship probation!")
        )
        Bukkit.getPlayer(sponsorUuid)?.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <green>Your sponsee <yellow><sponsee></yellow> graduated! You earned <bold>+10 Trust</bold> and your slot was refunded.",
                Placeholder.unparsed("sponsee", sponseeName)
            )
        )
    }

    // ------------------------------------------------------------------------------------------
    // Staff tools
    // ------------------------------------------------------------------------------------------

    fun setScore(targetUuid: UUID, score: Int, actor: String): ActionResult {
        val target = db.getProfile(targetUuid) ?: return ActionResult.fail("Player not found.")
        val clamped = score.coerceIn(0, 100)
        db.setTrustScore(targetUuid, clamped)
        plugin.placeholderHook.invalidateCache(targetUuid)
        plugin.luckPermsHook.onTrustChanged(targetUuid)
        db.logAudit(actor, "SET_SCORE", target.username, "${target.trustScore} -> $clamped")
        Bukkit.getPlayer(targetUuid)?.sendMessage(
            mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Staff set your Trust Score to <aqua>$clamped</aqua>.")
        )
        return ActionResult.ok("Set ${target.username}'s Trust Score to $clamped.")
    }

    fun penalize(offenderUuid: UUID, severity: PenaltySeverity, actor: String, reason: String?): ActionResult {
        return applyPenalty(offenderUuid, severity, actor, reason, alreadyEnacted = false)
    }

    /**
     * Applies trust deductions and collateral penalties.
     * When [alreadyEnacted] is true (e.g. LibertyBans event or DB sync), enforcement (bans/kicks) is skipped
     * because the punishment was already executed by the punishment plugin.
     */
    fun applyPenalty(
        offenderUuid: UUID,
        severity: PenaltySeverity,
        actor: String,
        reason: String?,
        alreadyEnacted: Boolean = false
    ): ActionResult {
        val offender = db.getProfile(offenderUuid) ?: return ActionResult.fail("Player not found.")
        val section = "settings.penalties.${severity.name}"
        val sponseePenalty = config.getInt("$section.sponsee-penalty", defaultSponseePenalty(severity))
        val sponsorCollateral = config.getInt("$section.sponsor-collateral", defaultSponsorCollateral(severity))
        val finalReason = reason?.takeIf { it.isNotBlank() }?.take(200) ?: "Collateral penalty ($severity)"

        db.adjustTrustScore(offender.uuid, -sponseePenalty)
        plugin.placeholderHook.invalidateCache(offender.uuid)
        plugin.luckPermsHook.onTrustChanged(offender.uuid)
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
            plugin.placeholderHook.invalidateCache(sponsorship.sponsorUuid)
            plugin.luckPermsHook.onTrustChanged(sponsorship.sponsorUuid)
            if (sponsorship.status != "GRADUATED" && sponsorCollateral >= 25) {
                db.markSponsorshipPenalized(sponsorship.id)
            }

            sponsorName = db.getProfile(sponsorship.sponsorUuid)?.username
            summary += " and their sponsor ${sponsorName ?: "unknown"} (-$finalCollateral collateral)."

            Bukkit.getPlayer(sponsorship.sponsorUuid)?.sendMessage(
                mm.deserialize(
                    "<dark_red><bold>[COLLATERAL ALERT]</bold> <red>Your sponsee <yellow><offender></yellow> was penalized (${severity.name}). You lost <bold>$finalCollateral Trust Score</bold>!",
                    Placeholder.unparsed("offender", offender.username)
                )
            )
        } else {
            summary += ". They had no sponsor."
        }

        if (!alreadyEnacted) {
            enforcePenalty(offender, severity, finalReason, sponsorName, actor)
        }

        db.logAudit(actor, "PENALIZE_${severity.name}", offender.username, "$finalReason | $summary")
        return ActionResult.ok(summary)
    }

    internal fun enforcePenalty(offender: TrustProfile, severity: PenaltySeverity, reason: String, sponsorName: String?, actor: String) {
        val section = "settings.penalties.${severity.name}"

        // A custom command (e.g. LiteBans / EssentialsX) replaces the built-in enforcement if configured.
        val custom = config.getString("$section.command").orEmpty()
        if (custom.isNotBlank()) {
            val online = Bukkit.getPlayer(offender.uuid)
            val replaced = custom.replace("%player%", offender.username)
                .replace("%reason%", reason)
                .replace("%sponsor%", sponsorName ?: "none")
            val cmd = plugin.placeholderHook.parse(online, replaced)
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
            return
        }

        // LibertyBans integration (API or proxy mode)
        if (plugin.libertyBansHook.enforce(offender, severity, reason, sponsorName, actor)) {
            return
        }

        val online = Bukkit.getPlayer(offender.uuid)
        when (severity) {
            PenaltySeverity.WARN -> online?.sendMessage(
                mm.deserialize(
                    "<dark_red><bold>[WARNING]</bold> <red>You have received a formal warning: <yellow><reason></yellow>. Your sponsor shares the consequences.",
                    Placeholder.unparsed("reason", reason)
                )
            )

            PenaltySeverity.TEMPBAN, PenaltySeverity.PERMBAN -> {
                val duration: Duration? = if (severity == PenaltySeverity.TEMPBAN) {
                    Duration.ofMinutes(config.getLong("$section.ban-duration-minutes", 4320L).coerceAtLeast(1L))
                } else null

                val banList: ProfileBanList = Bukkit.getBanList(BanList.Type.PROFILE)
                val expires = duration?.let { java.util.Date.from(java.time.Instant.now().plus(it)) }
                banList.addBan(Bukkit.createProfile(offender.uuid, offender.username.take(16)), reason, expires, "TrustSponsor ($actor)")

                online?.kick(
                    mm.deserialize(
                        "<red><bold>You have been ${if (duration != null) "temporarily" else "permanently"} banned.</bold>\n<gray><reason>",
                        Placeholder.unparsed("reason", reason)
                    )
                )
            }
        }
    }

    private fun defaultSponseePenalty(s: PenaltySeverity) = when (s) {
        PenaltySeverity.WARN -> 10
        PenaltySeverity.TEMPBAN -> 30
        PenaltySeverity.PERMBAN -> 100
    }

    private fun defaultSponsorCollateral(s: PenaltySeverity) = when (s) {
        PenaltySeverity.WARN -> 5
        PenaltySeverity.TEMPBAN -> 25
        PenaltySeverity.PERMBAN -> 50
    }

    // ------------------------------------------------------------------------------------------
    // Whitelist
    // ------------------------------------------------------------------------------------------

    fun addWhitelistResolved(uuid: UUID, name: String, actor: String, detail: String = "Manually added"): ActionResult {
        val candidates = plugin.geyserHook.candidateNames(name)
        if (db.isWhitelisted(uuid, name, candidates)) {
            return ActionResult.fail("$name is already whitelisted.")
        }

        db.addWhitelist(uuid, name, actor)
        plugin.placeholderHook.invalidateCache(uuid)
        db.logAudit(actor, "WHITELIST_ADD", name, detail)

        plugin.geyserHook.syncBukkitWhitelist(uuid, name, true)
        plugin.velocityHook.onPlayerWhitelisted(uuid, name)

        return ActionResult.ok("Added $name to the whitelist.")
    }

    /**
     * Asynchronously resolves Bedrock accounts (Floodgate / Geyser Global API) when the target
     * uses a Bedrock prefix (e.g. `.Steve`, `bedrock:Cool Gamer`), then adds them on the main thread.
     */
    fun addWhitelistAsync(targetNameOrUuid: String, actor: String, onResult: (ActionResult) -> Unit) {
        val trimmed = targetNameOrUuid.trim()
        if (!plugin.geyserHook.isBedrockInput(trimmed)) {
            onResult(addWhitelist(trimmed, actor))
            return
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            val resolution = plugin.geyserHook.resolveBedrockAccount(trimmed)
            Bukkit.getScheduler().runTask(plugin, Runnable {
                val result = when (resolution) {
                    is BedrockResolution.Found -> {
                        val note = when {
                            resolution.isLinkedJava -> "Bedrock (${resolution.gamertag}) -> Linked Java account"
                            resolution.offlineFallback -> "Bedrock (${resolution.gamertag}, offline fallback)"
                            else -> "Bedrock (${resolution.gamertag}, XUID=${resolution.xuid?.let(java.lang.Long::toUnsignedString)})"
                        }
                        addWhitelistResolved(resolution.uuid, resolution.javaUsername, actor, note)
                    }
                    is BedrockResolution.NotFound -> ActionResult.fail(
                        "No Xbox / Bedrock account named '${resolution.gamertag}' was found."
                    )
                    is BedrockResolution.Invalid -> ActionResult.fail(resolution.reason)
                }
                onResult(result)
            })
        })
    }

    fun addWhitelist(targetNameOrUuid: String, actor: String): ActionResult {
        val offlinePlayer = runCatching { UUID.fromString(targetNameOrUuid) }
            .getOrNull()
            ?.let { Bukkit.getOfflinePlayer(it) }
            ?: Bukkit.getOfflinePlayer(targetNameOrUuid)

        val name = offlinePlayer.name ?: targetNameOrUuid
        val uuid = offlinePlayer.uniqueId
        return addWhitelistResolved(uuid, name, actor)
    }

    fun removeWhitelist(targetNameOrUuid: String, actor: String): ActionResult {
        val trimmed = targetNameOrUuid.trim()
        val candidates = plugin.geyserHook.candidateNames(trimmed)
        val knownProfile = db.findProfile(trimmed, candidates)
        val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()

        val online = knownProfile?.let { Bukkit.getPlayer(it.uuid) }
            ?: parsedUuid?.let { Bukkit.getPlayer(it) }
            ?: Bukkit.getPlayerExact(trimmed)
            ?: candidates.firstNotNullOfOrNull { Bukkit.getPlayerExact(it) }

        val offlinePlayer = online
            ?: knownProfile?.let { Bukkit.getOfflinePlayer(it.uuid) }
            ?: parsedUuid?.let { Bukkit.getOfflinePlayer(it) }
            ?: Bukkit.getOfflinePlayer(trimmed)

        val name = online?.name ?: knownProfile?.username ?: offlinePlayer.name ?: trimmed
        val uuid = online?.uniqueId ?: knownProfile?.uuid ?: offlinePlayer.uniqueId
        val allCandidates = (candidates + plugin.geyserHook.candidateNames(name)).distinct()

        val removedByTarget = db.removeWhitelist(trimmed, actor, allCandidates)
        val removedByName = if (!name.equals(trimmed, ignoreCase = true)) db.removeWhitelist(name, actor, allCandidates) else false
        val removedByUuid = db.removeWhitelist(uuid.toString(), actor, allCandidates)
        val removed = removedByTarget || removedByName || removedByUuid
        plugin.placeholderHook.invalidateCache(uuid)
        plugin.geyserHook.syncBukkitWhitelist(uuid, name, false)

        val handledByVelocity = plugin.velocityHook.onPlayerUnwhitelisted(uuid, name)
        if (!handledByVelocity) {
            online?.kick(mm.deserialize("<red>You have been removed from the whitelist.</red>"))
        }

        return if (removed || online != null) {
            ActionResult.ok("Removed $name from the whitelist.")
        } else {
            ActionResult.fail("$name was not on the whitelist.")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Web referrals
    // ------------------------------------------------------------------------------------------

    /** Called on join: if the player registered on the website with a referral code, vouch automatically. */
    fun applyPendingReferral(player: Player) {
        val candidates = plugin.geyserHook.candidateNames(player.name)
        val referral = db.findPendingReferral(player.uniqueId, player.name, candidates) ?: return

        val existing = db.getSponsorshipBySponsee(player.uniqueId)
        val profile = db.getProfile(player.uniqueId)
        if (existing != null || (profile != null && profile.trustScore >= memberThreshold)) {
            db.resolvePendingReferral(referral.id, "SKIPPED")
            return
        }

        val sponsorProfile = db.getProfile(referral.sponsorUuid)
        val sponsorName = sponsorProfile?.username ?: "your referrer"

        val failure: String? = when {
            sponsorProfile == null -> "the referrer no longer exists"
            sponsorProfile.uuid == player.uniqueId -> "you cannot refer yourself"
            sponsorProfile.trustScore < sponsorThreshold -> "$sponsorName no longer has enough Trust Score to sponsor"
            // The pending referral itself is being consumed here, so only real used slots matter.
            sponsorProfile.usedSlots >= sponsorProfile.maxSlots -> "$sponsorName has no free sponsor slots"
            else -> {
                val sponsorOnline = Bukkit.getPlayer(sponsorProfile.uuid)
                val sameIp = sponsorOnline != null && !sponsorOnline.isOp &&
                        sponsorOnline.address?.address != null &&
                        sponsorOnline.address?.address == player.address?.address
                if (sameIp) "you share an IP address with your referrer" else null
            }
        }

        if (failure != null) {
            db.resolvePendingReferral(referral.id, "FAILED")
            db.logAudit("SYSTEM", "REFERRAL_FAILED", player.name, failure)
            player.sendMessage(
                mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <red>Your web referral could not be applied: <reason>. Ask a trusted player to <aqua>/sponsor vouch</aqua> you instead.",
                    Placeholder.unparsed("reason", failure)
                )
            )
            return
        }

        if (!db.createSponsorship(sponsorProfile!!.uuid, player.uniqueId)) {
            db.resolvePendingReferral(referral.id, "FAILED")
            return
        }

        plugin.placeholderHook.invalidateCache(sponsorProfile.uuid)
        plugin.placeholderHook.invalidateCache(player.uniqueId)
        plugin.luckPermsHook.onTrustChanged(sponsorProfile.uuid)
        plugin.luckPermsHook.onTrustChanged(player.uniqueId)

        db.resolvePendingReferral(referral.id, "APPLIED")
        runConfiguredCommand("settings.commands.on-vouch", player.name)
        db.logAudit("SYSTEM", "REFERRAL_APPLIED", player.name, "Referral #${referral.id} by ${sponsorProfile.username}")

        player.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <green>Welcome! Your web registration was linked and <yellow><sponsor></yellow> is now your sponsor. Probation restrictions lifted.",
                Placeholder.unparsed("sponsor", sponsorProfile.username)
            )
        )
        Bukkit.getPlayer(sponsorProfile.uuid)?.sendMessage(
            mm.deserialize(
                "<gold><bold>[TRUST]</bold> <green><sponsee></green> <yellow>joined using your referral code - you are now their sponsor.",
                Placeholder.unparsed("sponsee", player.name)
            )
        )
    }

    fun cancelReferral(id: Int, actor: String): ActionResult {
        val referral = db.getPendingReferralById(id) ?: return ActionResult.fail("Referral #$id not found.")
        if (referral.status != "PENDING") return ActionResult.fail("Referral #$id is already ${referral.status}.")
        db.resolvePendingReferral(id, "CANCELLED")
        db.logAudit(actor, "CANCEL_REFERRAL", referral.minecraftUsername, "Referral #$id by ${referral.sponsorName}")
        return ActionResult.ok("Cancelled referral #$id for ${referral.minecraftUsername}. The sponsor's reserved slot is free again.")
    }

    internal fun runConfiguredCommand(path: String, playerName: String) {
        val rawCmd = config.getString(path).orEmpty()
        if (rawCmd.isNotEmpty()) {
            val player = Bukkit.getPlayerExact(playerName)
            val replaced = rawCmd.replace("%player%", playerName)
            val cmd = plugin.placeholderHook.parse(player, replaced)
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
        }
    }
}
