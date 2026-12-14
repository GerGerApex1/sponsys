package me.gergerapex1.sponsys.hook.geyser

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.data.SponseeEntry
import org.bukkit.Bukkit
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.geysermc.cumulus.form.CustomForm
import org.geysermc.cumulus.form.Form
import org.geysermc.cumulus.form.ModalForm
import org.geysermc.cumulus.form.SimpleForm
import org.geysermc.cumulus.util.FormImage
import org.geysermc.floodgate.api.FloodgateApi
import org.geysermc.geyser.api.GeyserApi
import java.util.UUID

/**
 * Native Bedrock Edition UI powered by Cumulus Forms (SimpleForm, ModalForm, CustomForm).
 *
 * Replaces Java chest inventories for Bedrock players so touch/controller players can browse
 * their trust profile, copy referral codes from text inputs, vouch for online unverified players,
 * view their Chain of Trust, and revoke sponsorships without needing Shift + Right-Click.
 *
 * All form response handlers hop back onto the Bukkit main thread before calling [TrustService]
 * or Bukkit APIs.
 */
internal class BedrockFormsHandler(
    private val plugin: Sponsys,
    private val hook: GeyserHook
) : BedrockFormsBridge {

    private val db get() = plugin.db
    private val service get() = plugin.service

    override fun openMainForm(player: Player): Boolean {
        val profile = db.getProfile(player.uniqueId)
        if (profile == null) {
            val form = SimpleForm.builder()
                .title("§6§lTrust & Sponsorship")
                .content("§cYour trust profile could not be loaded.\n§7Please try rejoining the server.")
                .button("Close")
                .build()
            return sendForm(player.uniqueId, form)
        }

        val code = db.getOrCreateReferralCode(player.uniqueId)
        val pending = db.countPendingReferrals(player.uniqueId)
        val available = service.availableSlots(profile)
        val sponsees = db.getSponsees(player.uniqueId)
        val webUrl = plugin.config.getString("web.public-url").orEmpty().trim()
        val tier = service.tierOf(profile.trustScore)
        val scoreColor = legacyScoreColor(profile.trustScore)

        val content = buildString {
            append("§fPlayer: §6§l${profile.username}\n")
            append("§7Tier: $scoreColor§l$tier\n")
            append("§7Trust Score: $scoreColor${profile.trustScore}§8/100\n")
            append("§7Sponsor Slots: §e${profile.usedSlots}§8/§e${profile.maxSlots}")
            if (pending > 0) append(" §8(+$pending reserved)")
            append("\n")
            append("§7Clean Playtime: §a${formatPlaytime(profile.playtimeMinutes)}\n")
            append("§7Referral Code: §b§l$code\n")
            if (webUrl.isNotBlank()) {
                append("§7Website: §f$webUrl")
            }
        }

        val canSponsor = profile.trustScore >= service.sponsorThreshold
        val vouchSubtitle = when {
            !canSponsor -> "§cNeeds ${service.sponsorThreshold}+ Trust Score"
            available <= 0 -> "§cNo free slots available"
            else -> "§a$available free slot${if (available == 1) "" else "s"}"
        }
        val vouchIcon = if (canSponsor && available > 0) "textures/items/emerald" else "textures/items/redstone_dust"

        val form = SimpleForm.builder()
            .title("§6§lTrust & Sponsorship")
            .content(content)
            .button("§lVouch for a Player\n$vouchSubtitle", FormImage.Type.PATH, vouchIcon)
            .button("§lMy Sponsees\n§7${sponsees.size} player${if (sponsees.size == 1) "" else "s"}", FormImage.Type.PATH, "textures/items/name_tag")
            .button("§lReferral Code & Website\n§7Copy code or reset it", FormImage.Type.PATH, "textures/items/paper")
            .button("§lChain of Trust\n§7View your sponsor lineage", FormImage.Type.PATH, "textures/blocks/sapling_oak")
            .validResultHandler { response ->
                val clicked = response.clickedButtonId()
                runSync(player.uniqueId) { p ->
                    when (clicked) {
                        0 -> openVouchForm(p)
                        1 -> openSponseesForm(p)
                        2 -> openReferralForm(p)
                        3 -> openChainForm(p)
                    }
                }
            }
            .build()

        return sendForm(player.uniqueId, form)
    }

    override fun openVouchForm(player: Player): Boolean {
        val profile = db.getProfile(player.uniqueId) ?: return false
        if (profile.trustScore < service.sponsorThreshold) {
            val form = SimpleForm.builder()
                .title("§cCannot Vouch Yet")
                .content(
                    "§cYou need at least §e${service.sponsorThreshold} Trust Score §cto sponsor players.\n\n" +
                            "§7Your current Trust Score: §f${profile.trustScore}/100"
                )
                .button("« Back")
                .validResultHandler { runSync(player.uniqueId) { openMainForm(it) } }
                .build()
            return sendForm(player.uniqueId, form)
        }

        val available = service.availableSlots(profile)
        if (available <= 0) {
            val form = SimpleForm.builder()
                .title("§cNo Free Sponsor Slots")
                .content(
                    "§cAll of your sponsor slots are currently in use (§e${profile.usedSlots}/${profile.maxSlots}§c).\n\n" +
                            "§7Wait for a sponsee to graduate or revoke an active sponsorship."
                )
                .button("« Back")
                .validResultHandler { runSync(player.uniqueId) { openMainForm(it) } }
                .build()
            return sendForm(player.uniqueId, form)
        }

        val threshold = service.memberThreshold
        val candidates = Bukkit.getOnlinePlayers()
            .asSequence()
            .filter { it.uniqueId != player.uniqueId }
            .mapNotNull { online -> db.getProfile(online.uniqueId)?.let { online to it } }
            .filter { (_, p) -> p.trustScore < threshold }
            .filter { (online, _) -> db.getSponsorshipBySponsee(online.uniqueId) == null }
            .sortedBy { (online, _) -> online.name.lowercase() }
            .toList()

        val builder = SimpleForm.builder()
            .title("§a§lVouch for a Player")
            .content(
                if (candidates.isEmpty()) {
                    "§aNobody needs a vouch right now!\n§7There are no Unverified players online."
                } else {
                    "§7Select an online §cUnverified §7player to vouch for.\n" +
                            "§7Free slots: §a$available\n" +
                            "§8Your Trust Score is tied to their behavior until they graduate."
                }
            )

        candidates.forEach { (online, targetProfile) ->
            val tag = if (hook.isBedrockPlayer(online)) " §8[BE]" else ""
            builder.button(
                "§e${online.name}$tag\n§7Score: §c${targetProfile.trustScore} §8| §7${formatPlaytime(targetProfile.playtimeMinutes)}",
                FormImage.Type.PATH,
                "textures/items/emerald"
            )
        }

        val refreshIdx = candidates.size
        val backIdx = candidates.size + 1
        builder.button("§eRefresh List", FormImage.Type.PATH, "textures/items/compass_item")
        builder.button("§7« Back to Menu", FormImage.Type.PATH, "textures/items/door_wood")

        val candidateUuids = candidates.map { it.first.uniqueId }
        val candidateNames = candidates.map { it.first.name }

        builder.validResultHandler { response ->
            val idx = response.clickedButtonId()
            runSync(player.uniqueId) { p ->
                when {
                    idx == refreshIdx -> openVouchForm(p)
                    idx == backIdx -> openMainForm(p)
                    idx in candidateUuids.indices -> openConfirmVouchForm(p, candidateUuids[idx], candidateNames[idx])
                }
            }
        }

        return sendForm(player.uniqueId, builder.build())
    }

    private fun openConfirmVouchForm(player: Player, targetUuid: UUID, targetName: String) {
        val gradTime = formatPlaytime(service.graduationMinutes)
        val form = ModalForm.builder()
            .title("§a§lConfirm Vouch")
            .content(
                "§fAre you sure you want to sponsor §e§l$targetName§f?\n\n" +
                        "§7• Probation restrictions will be lifted immediately.\n" +
                        "§7• Your Trust Score will be tied to their behavior until they graduate (§f$gradTime §7clean playtime).\n" +
                        "§7• If they break rules, you will also lose Trust Score."
            )
            .button1("§a§lConfirm Vouch")
            .button2("§7Cancel")
            .validResultHandler { response ->
                val confirmed = response.clickedFirst()
                runSync(player.uniqueId) { p ->
                    if (!confirmed) {
                        openVouchForm(p)
                        return@runSync
                    }
                    val target = Bukkit.getPlayer(targetUuid)
                    if (target == null) {
                        p.sendMessage(plugin.mm.deserialize("<red>$targetName is no longer online."))
                        openVouchForm(p)
                        return@runSync
                    }
                    val result = service.vouch(p, target)
                    p.sendMessage(result.toComponent())
                    if (result.success) {
                        p.playSound(p.location, Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.2f)
                        openMainForm(p)
                    } else {
                        p.playSound(p.location, Sound.ENTITY_VILLAGER_NO, 0.7f, 1f)
                        openVouchForm(p)
                    }
                }
            }
            .build()

        sendForm(player.uniqueId, form)
    }

    private fun openSponseesForm(player: Player) {
        val sponsees = db.getSponsees(player.uniqueId)
        val required = service.graduationMinutes

        val builder = SimpleForm.builder()
            .title("§b§lMy Sponsees")
            .content(
                if (sponsees.isEmpty()) {
                    "§7You haven't sponsored anyone yet.\n§8Vouch for new players to grow your Chain of Trust."
                } else {
                    "§7Tap a sponsee to view details or revoke an §bACTIVE §7sponsorship."
                }
            )

        sponsees.forEach { entry ->
            val p = entry.profile
            val status = entry.sponsorship.status
            val statusColor = when (status) {
                "ACTIVE" -> "§b"
                "GRADUATED" -> "§a"
                "PENALIZED" -> "§c"
                else -> "§7"
            }
            val pct = if (required > 0) ((p.playtimeMinutes.toDouble() / required) * 100).toInt().coerceIn(0, 100) else 100
            val subtitle = if (status == "ACTIVE") {
                "${statusColor}$status §8| §7Score: ${p.trustScore} §8| §f$pct%"
            } else {
                "${statusColor}$status §8| §7Score: ${p.trustScore}"
            }
            val icon = when (status) {
                "ACTIVE" -> "textures/items/diamond"
                "GRADUATED" -> "textures/items/emerald"
                "PENALIZED" -> "textures/items/barrier"
                else -> "textures/items/paper"
            }
            builder.button("§f${p.username}\n$subtitle", FormImage.Type.PATH, icon)
        }

        val backIdx = sponsees.size
        builder.button("§7« Back to Menu", FormImage.Type.PATH, "textures/items/door_wood")

        builder.validResultHandler { response ->
            val idx = response.clickedButtonId()
            runSync(player.uniqueId) { p ->
                if (idx == backIdx) {
                    openMainForm(p)
                } else if (idx in sponsees.indices) {
                    openSponseeDetailForm(p, sponsees[idx])
                }
            }
        }

        sendForm(player.uniqueId, builder.build())
    }

    private fun openSponseeDetailForm(player: Player, entry: SponseeEntry) {
        val p = entry.profile
        val status = entry.sponsorship.status
        val required = service.graduationMinutes
        val pct = if (required > 0) ((p.playtimeMinutes.toDouble() / required) * 100).toInt().coerceIn(0, 100) else 100
        val since = entry.sponsorship.createdAt?.substringBefore(' ').orEmpty()

        val details = buildString {
            append("§fPlayer: §e§l${p.username}\n")
            append("§7Status: §b$status\n")
            append("§7Trust Score: ${legacyScoreColor(p.trustScore)}${p.trustScore}§8/100\n")
            if (status == "ACTIVE") {
                append("§7Graduation: §f${p.playtimeMinutes}§8/§f$required min §7($pct%)\n")
            } else {
                append("§7Clean Playtime: §f${formatPlaytime(p.playtimeMinutes)}\n")
            }
            if (since.isNotBlank()) {
                append("§8Sponsored since $since\n")
            }
        }

        if (status == "ACTIVE") {
            val form = ModalForm.builder()
                .title("§b§lSponsee: ${p.username}")
                .content("$details\n§cRevoking places ${p.username} back on probation and refunds your sponsor slot.")
                .button1("§c§lRevoke Sponsorship")
                .button2("§7« Back")
                .validResultHandler { response ->
                    val revoke = response.clickedFirst()
                    runSync(player.uniqueId) { viewer ->
                        if (revoke) {
                            val result = service.revoke(viewer.uniqueId, viewer.name, p.uuid)
                            viewer.sendMessage(result.toComponent())
                            viewer.playSound(
                                viewer.location,
                                if (result.success) Sound.BLOCK_CHAIN_BREAK else Sound.ENTITY_VILLAGER_NO,
                                0.8f,
                                1f
                            )
                        }
                        openSponseesForm(viewer)
                    }
                }
                .build()
            sendForm(player.uniqueId, form)
        } else {
            val form = SimpleForm.builder()
                .title("§b§lSponsee: ${p.username}")
                .content(details)
                .button("§7« Back to Sponsees")
                .validResultHandler { runSync(player.uniqueId) { openSponseesForm(it) } }
                .build()
            sendForm(player.uniqueId, form)
        }
    }

    private fun openReferralForm(player: Player) {
        val code = db.getOrCreateReferralCode(player.uniqueId)
        val url = plugin.config.getString("web.public-url").orEmpty().trim()

        val builder = CustomForm.builder()
            .title("§b§lReferral Code & Dashboard")
            .label("§7Share your referral code with friends so they are automatically vouched for when they register and join!")
            .input("§fYour Referral Code §7(tap to select & copy)", code, code)

        val hasUrl = url.isNotBlank()
        if (hasUrl) {
            builder.input("§fRegistration Website §7(tap to select & copy)", url, url)
        }

        builder.toggle("§cRegenerate / Reset Referral Code §7(invalidates old code)", false)

        val toggleIdx = if (hasUrl) 3 else 2
        builder.validResultHandler { response ->
            val shouldReset = runCatching { response.asToggle(toggleIdx) }.getOrDefault(false)
            runSync(player.uniqueId) { p ->
                if (shouldReset) {
                    val newCode = db.regenerateReferralCode(p.uniqueId)
                    db.logAudit(p.name, "RESET_CODE", p.name, "Reset via Bedrock form")
                    p.sendMessage(
                        plugin.mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Your NEW referral code is: <aqua><bold>$newCode</bold></aqua>")
                    )
                    p.playSound(p.location, Sound.UI_BUTTON_CLICK, 0.7f, 1.3f)
                    openReferralForm(p)
                } else {
                    openMainForm(p)
                }
            }
        }

        sendForm(player.uniqueId, builder.build())
    }

    private fun openChainForm(player: Player) {
        val chain = db.getTrustChainUpwards(player.uniqueId)
        val chainText = if (chain.isEmpty()) {
            "§7No chain data available yet."
        } else {
            chain.joinToString("\n§8  ↓\n") { "§e$it" }
        }

        val form = SimpleForm.builder()
            .title("§6§lChain of Trust")
            .content("§7Your sponsorship lineage from root to you:\n\n$chainText")
            .button("§7« Back to Menu")
            .validResultHandler { runSync(player.uniqueId) { openMainForm(it) } }
            .build()

        sendForm(player.uniqueId, form)
    }

    private fun sendForm(uuid: UUID, form: Form): Boolean {
        if (hook.isFloodgateHooked) {
            val sent = runCatching {
                val api = FloodgateApi.getInstance()
                if (api.isFloodgatePlayer(uuid)) api.sendForm(uuid, form) else false
            }.getOrDefault(false)
            if (sent) return true
        }
        if (hook.isGeyserHooked) {
            val sent = runCatching {
                val api = GeyserApi.api()
                if (api.isBedrockPlayer(uuid)) api.sendForm(uuid, form) else false
            }.getOrDefault(false)
            if (sent) return true
        }
        return false
    }

    private fun runSync(uuid: UUID, action: (Player) -> Unit) {
        Bukkit.getScheduler().runTask(plugin, Runnable {
            val p = Bukkit.getPlayer(uuid) ?: return@Runnable
            if (p.isOnline) action(p)
        })
    }

    private fun legacyScoreColor(score: Int): String = when {
        score >= 80 -> "§6"
        score >= service.sponsorThreshold -> "§a"
        score >= service.memberThreshold -> "§e"
        else -> "§c"
    }

    private fun formatPlaytime(minutes: Int): String = "${minutes / 60}h ${minutes % 60}m"
}
