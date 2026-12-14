package me.gergerapex1.sponsys.hook.placeholder

import me.clip.placeholderapi.expansion.PlaceholderExpansion
import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.data.Sponsorship
import me.gergerapex1.sponsys.database.data.TrustProfile
import org.bukkit.OfflinePlayer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class SponsysExpansion(private val plugin: Sponsys) : PlaceholderExpansion() {

    private data class CachedData(
        val profile: TrustProfile?,
        val sponsorship: Sponsorship?,
        val sponsorName: String?,
        var sponseeNames: List<String>? = null,
        var referralCode: String? = null,
        var pendingReferrals: Int? = null,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val cache = ConcurrentHashMap<UUID, CachedData>()
    private val cacheTtlMs = 2000L // 2 seconds TTL

    fun invalidate(uuid: UUID) {
        cache.remove(uuid)
    }

    fun clearCache() {
        cache.clear()
    }

    override fun getIdentifier(): String = "sponsys"

    override fun getAuthor(): String = plugin.pluginMeta.authors.joinToString().ifEmpty { "GerGerApex1" }

    override fun getVersion(): String = plugin.pluginMeta.version

    override fun persist(): Boolean = true

    override fun canRegister(): Boolean = true

    override fun onRequest(player: OfflinePlayer?, params: String): String? {
        val lower = params.lowercase()

        // Global / Server-wide placeholders (player may be null)
        when (lower) {
            "total_whitelisted", "whitelist_total" -> return plugin.db.getWhitelistCount().toString()
            "member_threshold" -> return plugin.service.memberThreshold.toString()
            "sponsor_threshold" -> return plugin.service.sponsorThreshold.toString()
            "graduation_threshold", "graduation_required_minutes" -> return plugin.service.graduationMinutes.toString()
            "luckperms_hooked", "is_luckperms_hooked" -> return plugin.luckPermsHook.isHooked.toString()
            "geyser_hooked", "is_geyser_hooked" -> return plugin.geyserHook.isGeyserHooked.toString()
            "floodgate_hooked", "is_floodgate_hooked" -> return plugin.geyserHook.isFloodgateHooked.toString()
            "bedrock_prefix" -> return plugin.geyserHook.usernamePrefix
        }

        if (player == null) return null
        val uuid = player.uniqueId

        // Retrieve or load cached data
        val now = System.currentTimeMillis()
        var cached = cache[uuid]
        if (cached == null || (now - cached.timestamp) > cacheTtlMs) {
            val prof = plugin.db.getProfile(uuid)
            val sp = if (prof != null) plugin.db.getSponsorshipBySponsee(uuid) else null
            val spName = sp?.let { s -> plugin.db.getProfile(s.sponsorUuid)?.username }
            cached = CachedData(
                profile = prof,
                sponsorship = sp,
                sponsorName = spName,
                timestamp = now
            )
            cache[uuid] = cached
        }

        val profile = cached.profile

        // Whitelist & platform checks (work even before a trust profile is created)
        when (lower) {
            "is_whitelisted" -> {
                val name = player.name ?: profile?.username.orEmpty()
                val candidates = plugin.geyserHook.candidateNames(name)
                return plugin.db.isWhitelisted(uuid, name, candidates).toString()
            }
            "is_bedrock", "bedrock" -> return plugin.geyserHook.isBedrockPlayer(uuid).toString()
            "platform" -> return if (plugin.geyserHook.isBedrockPlayer(uuid)) "BEDROCK" else "JAVA"
            "bedrock_gamertag", "gamertag" -> {
                val name = player.name ?: profile?.username.orEmpty()
                return plugin.geyserHook.getBedrockGamertag(uuid, name)
            }
            "bedrock_xuid", "xuid" -> return plugin.geyserHook.getXuid(uuid).orEmpty()
        }

        // If no profile exists for this player yet, return sensible defaults
        if (profile == null) {
            return when (lower) {
                "score", "trust_score" -> "0"
                "tier" -> "UNVERIFIED"
                "tier_formatted", "tier_colored" -> "&7Unverified"
                "tier_minimessage" -> "<gray>Unverified"
                "status", "sponsorship_status" -> "NONE"
                "has_sponsor", "is_graduated", "is_unverified", "is_member", "is_sponsor", "is_elder" -> "false"
                "sponsor", "sponsor_name" -> "None"
                "sponsor_uuid", "referral_code", "code" -> ""
                "sponsee_count", "sponsees_count", "slots_used", "used_slots", "slots_max", "max_slots",
                "slots_available", "available_slots", "slots_pending", "pending_slots",
                "playtime", "playtime_minutes", "playtime_hours",
                "graduation_remaining_minutes" -> "0"
                "playtime_formatted" -> "0m"
                "graduation_progress", "graduation_progress_percent" -> "0%"
                "sponsees", "sponsees_list" -> "None"
                "chain", "trust_chain" -> player.name ?: ""
                else -> null
            }
        }

        val score = profile.trustScore
        val tier = plugin.service.tierOf(score)

        return when (lower) {
            // Scores & Tiers
            "score", "trust_score" -> score.toString()
            "tier" -> tier
            "tier_formatted", "tier_colored" -> when (tier) {
                "ELDER" -> "&5Elder"
                "SPONSOR" -> "&bSponsor"
                "MEMBER" -> "&aMember"
                else -> "&7Unverified"
            }
            "tier_minimessage" -> when (tier) {
                "ELDER" -> "<dark_purple>Elder"
                "SPONSOR" -> "<aqua>Sponsor"
                "MEMBER" -> "<green>Member"
                else -> "<gray>Unverified"
            }
            "is_unverified" -> (score < plugin.service.memberThreshold).toString()
            "is_member" -> (score in plugin.service.memberThreshold until plugin.service.sponsorThreshold).toString()
            "is_sponsor" -> (score in plugin.service.sponsorThreshold until 80).toString()
            "is_elder" -> (score >= 80).toString()

            // Slots
            "slots_used", "used_slots" -> profile.usedSlots.toString()
            "slots_max", "max_slots" -> profile.maxSlots.toString()
            "slots_available", "available_slots" -> plugin.service.availableSlots(profile).toString()
            "slots_pending", "pending_slots" -> {
                if (cached.pendingReferrals == null) {
                    cached.pendingReferrals = plugin.db.countPendingReferrals(uuid)
                }
                cached.pendingReferrals.toString()
            }

            // Playtime
            "playtime", "playtime_minutes" -> profile.playtimeMinutes.toString()
            "playtime_hours" -> (profile.playtimeMinutes / 60).toString()
            "playtime_formatted" -> "${profile.playtimeMinutes / 60}h ${profile.playtimeMinutes % 60}m"

            // Sponsor info
            "sponsor", "sponsor_name" -> cached.sponsorName ?: "None"
            "sponsor_uuid" -> cached.sponsorship?.sponsorUuid?.toString() ?: ""
            "has_sponsor" -> (cached.sponsorship != null).toString()
            "status", "sponsorship_status" -> cached.sponsorship?.status ?: "NONE"
            "is_graduated" -> (cached.sponsorship?.status == "GRADUATED").toString()

            // Sponsees info
            "sponsee_count", "sponsees_count" -> {
                if (cached.sponseeNames == null) {
                    cached.sponseeNames = plugin.db.getSponseeNames(uuid)
                }
                cached.sponseeNames!!.size.toString()
            }
            "sponsees", "sponsees_list" -> {
                if (cached.sponseeNames == null) {
                    cached.sponseeNames = plugin.db.getSponseeNames(uuid)
                }
                if (cached.sponseeNames!!.isEmpty()) "None" else cached.sponseeNames!!.joinToString(", ")
            }

            // Graduation progress
            "graduation_remaining_minutes" -> {
                val targetMinutes = plugin.service.graduationMinutes
                val rem = (targetMinutes - profile.playtimeMinutes).coerceAtLeast(0)
                rem.toString()
            }
            "graduation_progress", "graduation_progress_percent" -> {
                val targetMinutes = plugin.service.graduationMinutes
                if (targetMinutes <= 0) "100%"
                else {
                    val pct = ((profile.playtimeMinutes.toDouble() / targetMinutes) * 100).toInt().coerceIn(0, 100)
                    "$pct%"
                }
            }

            // Referral code
            "code", "referral_code" -> {
                if (cached.referralCode == null) {
                    cached.referralCode = plugin.db.getReferralCode(uuid) ?: ""
                }
                cached.referralCode
            }

            // LuckPerms
            "luckperms_primary_group", "lp_primary_group" -> plugin.luckPermsHook.getPrimaryGroup(uuid) ?: "none"

            // Trust chain
            "chain", "trust_chain" -> {
                val chain = plugin.db.getTrustChainUpwards(uuid)
                if (chain.isEmpty()) (player.name ?: profile.username) else chain.joinToString(" ➔ ")
            }

            else -> null
        }
    }
}
