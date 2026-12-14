package me.gergerapex1.sponsys.gui

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.data.SponseeEntry
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.service.TrustService
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.SkullMeta
import java.util.UUID

/**
 * In-game chest menus:
 *  - Main menu (45 slots): own profile (slot 4), sponsees (slots 19-25, paginated with 18/26), vouch button (slot 40).
 *  - Vouch menu (54 slots): paginated list of online Unverified players; clicking a head vouches for them.
 *
 * Menus are identified by their custom [InventoryHolder], never by title, so renamed items can't spoof them.
 */
class TrustGui(
    private val plugin: Sponsys,
    private val db: DatabaseManager,
    private val service: TrustService
) : Listener {

    private val mm get() = plugin.mm

    // ------------------------------------------------------------------------------------------
    // Holders
    // ------------------------------------------------------------------------------------------

    sealed class MenuHolder(val viewer: UUID) : InventoryHolder {
        lateinit var backing: Inventory
        var page: Int = 0
        /** Slot -> player UUID represented by the head in that slot. */
        val headSlots = mutableMapOf<Int, UUID>()
        /** Double-click revoke confirmation state for Bedrock clients using the chest GUI fallback. */
        var pendingRevokeUuid: UUID? = null
        var pendingRevokeAt: Long = 0L
        override fun getInventory(): Inventory = backing
    }

    class MainMenuHolder(viewer: UUID) : MenuHolder(viewer)
    class VouchMenuHolder(viewer: UUID) : MenuHolder(viewer)

    // ------------------------------------------------------------------------------------------
    // Opening
    // ------------------------------------------------------------------------------------------

    fun openMain(player: Player, page: Int = 0) {
        if (page == 0 && plugin.geyserHook.openMainMenu(player)) return
        val holder = MainMenuHolder(player.uniqueId)
        holder.page = page
        holder.backing = Bukkit.createInventory(holder, MAIN_SIZE, mm.deserialize("<dark_gray>Trust & Sponsorship"))
        renderMain(player, holder)
        player.openInventory(holder.backing)
    }

    fun openVouch(player: Player, page: Int = 0) {
        if (page == 0 && plugin.geyserHook.openVouchMenu(player)) return
        val holder = VouchMenuHolder(player.uniqueId)
        holder.page = page
        holder.backing = Bukkit.createInventory(holder, VOUCH_SIZE, mm.deserialize("<dark_gray>Vouch for an Unverified Player"))
        renderVouch(holder)
        player.openInventory(holder.backing)
    }

    // ------------------------------------------------------------------------------------------
    // Rendering - main menu
    // ------------------------------------------------------------------------------------------

    private fun renderMain(player: Player, holder: MainMenuHolder) {
        val inv = holder.backing
        inv.clear()
        holder.headSlots.clear()
        fillBorder(inv)

        val profile = db.getProfile(player.uniqueId)
        if (profile == null) {
            inv.setItem(PROFILE_SLOT, icon(Material.BARRIER, "<red>Profile not found", listOf("<gray>Try rejoining the server.")))
            return
        }

        val isBedrock = plugin.geyserHook.isBedrockPlayer(player)
        // Slot 4: own head + stats
        val code = db.getOrCreateReferralCode(player.uniqueId)
        val pending = db.countPendingReferrals(player.uniqueId)
        val webUrl = plugin.config.getString("web.public-url").orEmpty()
        val profileLore = buildList {
            add("<gray>Tier: ${tierColor(profile.trustScore)}${service.tierOf(profile.trustScore)}")
            add("<gray>Trust Score: ${scoreColor(profile.trustScore)}${profile.trustScore}<dark_gray>/100")
            add("<gray>Sponsor Slots: <yellow>${profile.usedSlots}<dark_gray>/<yellow>${profile.maxSlots}" +
                    if (pending > 0) " <dark_gray>(+$pending reserved)" else "")
            add("<gray>Clean Playtime: <green>${formatPlaytime(profile.playtimeMinutes)}")
            add("")
            add("<gray>Web Referral Code: <aqua><bold>$code")
            if (webUrl.isNotBlank()) add("<dark_gray>Share it at <white>$webUrl")
            add("")
            add(if (isBedrock) "<yellow>Tap <gray>to print your referral code in chat" else "<yellow>Click <gray>to copy your referral code")
        }
        inv.setItem(PROFILE_SLOT, playerHead(profile.uuid, profile.username, "<gold><bold>${profile.username}", profileLore))

        // Slots 19-25: sponsees (paginated)
        val sponsees = db.getSponsees(player.uniqueId)
        val pages = maxOf(1, (sponsees.size + SPONSEE_SLOTS.size - 1) / SPONSEE_SLOTS.size)
        holder.page = holder.page.coerceIn(0, pages - 1)
        val slice = sponsees.drop(holder.page * SPONSEE_SLOTS.size).take(SPONSEE_SLOTS.size)

        if (sponsees.isEmpty()) {
            inv.setItem(22, icon(Material.GRAY_DYE, "<gray>No sponsees yet", listOf(
                "<dark_gray>Vouch for new players to grow",
                "<dark_gray>your Chain of Trust."
            )))
        }

        slice.forEachIndexed { i, entry ->
            val slot = SPONSEE_SLOTS[i]
            inv.setItem(slot, sponseeHead(entry, isBedrock))
            holder.headSlots[slot] = entry.profile.uuid
        }
        if (holder.page > 0) inv.setItem(PREV_SPONSEE_SLOT, icon(Material.ARROW, "<yellow>Previous Page", listOf("<gray>Page ${holder.page}/$pages")))
        if (holder.page < pages - 1) inv.setItem(NEXT_SPONSEE_SLOT, icon(Material.ARROW, "<yellow>Next Page", listOf("<gray>Page ${holder.page + 2}/$pages")))

        // Slot 40: vouch button
        val available = service.availableSlots(profile)
        val canSponsor = profile.trustScore >= service.sponsorThreshold
        val vouchLore = when {
            !canSponsor -> listOf(
                "<red>Requires ${service.sponsorThreshold} Trust Score.",
                "<gray>Current: ${profile.trustScore}"
            )
            available <= 0 -> listOf(
                "<red>All sponsor slots are in use.",
                "<gray>Wait for a sponsee to graduate."
            )
            else -> listOf(
                "<gray>Browse online <red>Unverified</red> players",
                "<gray>and vouch for them with one click.",
                "",
                "<gray>Free slots: <green>$available",
                "<yellow>Click to open"
            )
        }
        inv.setItem(VOUCH_BUTTON_SLOT, icon(
            if (canSponsor && available > 0) Material.EMERALD else Material.REDSTONE,
            "<green><bold>Vouch for a Player", vouchLore
        ))

        inv.setItem(CLOSE_SLOT_MAIN, icon(Material.BARRIER, "<red>Close", emptyList()))
    }

    private fun sponseeHead(entry: SponseeEntry, isBedrockViewer: Boolean = false): ItemStack {
        val p = entry.profile
        val status = entry.sponsorship.status
        val required = service.graduationMinutes
        val progress = (p.playtimeMinutes.toDouble() / required).coerceIn(0.0, 1.0)
        val statusColor = when (status) {
            "ACTIVE" -> "<aqua>"
            "GRADUATED" -> "<green>"
            "PENALIZED" -> "<red>"
            else -> "<gray>"
        }
        val lore = buildList {
            add("<gray>Status: $statusColor<bold>$status")
            add("<gray>Trust Score: ${scoreColor(p.trustScore)}${p.trustScore}<dark_gray>/100")
            if (status == "ACTIVE") {
                add("<gray>Graduation: <white>${p.playtimeMinutes}<dark_gray>/<white>$required min <dark_gray>(${(progress * 100).toInt()}%)")
                add(progressBar(progress))
            } else {
                add("<gray>Playtime: <white>${formatPlaytime(p.playtimeMinutes)}")
            }
            entry.sponsorship.createdAt?.let { add("<dark_gray>Sponsored since ${it.substringBefore(' ')}") }
            if (status == "ACTIVE") {
                add("")
                add(if (isBedrockViewer) "<red>Tap twice <gray>to revoke sponsorship" else "<red>Shift + Right-Click <gray>to revoke sponsorship")
            }
        }
        return playerHead(p.uuid, p.username, "$statusColor${p.username}", lore)
    }

    // ------------------------------------------------------------------------------------------
    // Rendering - vouch menu
    // ------------------------------------------------------------------------------------------

    private fun renderVouch(holder: VouchMenuHolder) {
        val inv = holder.backing
        inv.clear()
        holder.headSlots.clear()

        val threshold = service.memberThreshold
        val candidates = Bukkit.getOnlinePlayers()
            .asSequence()
            .filter { it.uniqueId != holder.viewer }
            .mapNotNull { online -> db.getProfile(online.uniqueId)?.let { online to it } }
            .filter { (_, profile) -> profile.trustScore < threshold }
            .filter { (online, _) -> db.getSponsorshipBySponsee(online.uniqueId) == null }
            .sortedBy { (online, _) -> online.name.lowercase() }
            .toList()

        val perPage = VOUCH_CONTENT_SLOTS
        val pages = maxOf(1, (candidates.size + perPage - 1) / perPage)
        holder.page = holder.page.coerceIn(0, pages - 1)

        candidates.drop(holder.page * perPage).take(perPage).forEachIndexed { slot, (online, profile) ->
            inv.setItem(slot, unverifiedHead(online, profile))
            holder.headSlots[slot] = online.uniqueId
        }

        if (candidates.isEmpty()) {
            inv.setItem(22, icon(Material.LIME_DYE, "<green>Nobody needs a vouch!", listOf("<gray>There are no Unverified players online.")))
        }

        // Bottom navigation row
        for (slot in VOUCH_CONTENT_SLOTS until VOUCH_SIZE) inv.setItem(slot, filler())
        if (holder.page > 0) inv.setItem(VOUCH_PREV_SLOT, icon(Material.ARROW, "<yellow>Previous Page", listOf("<gray>Page ${holder.page}/$pages")))
        if (holder.page < pages - 1) inv.setItem(VOUCH_NEXT_SLOT, icon(Material.ARROW, "<yellow>Next Page", listOf("<gray>Page ${holder.page + 2}/$pages")))
        inv.setItem(VOUCH_BACK_SLOT, icon(Material.OAK_DOOR, "<yellow>Back", listOf("<gray>Return to your trust profile")))
        inv.setItem(VOUCH_REFRESH_SLOT, icon(Material.SUNFLOWER, "<yellow>Refresh", listOf("<gray>${candidates.size} unverified online")))
    }

    private fun unverifiedHead(online: Player, profile: TrustProfile): ItemStack {
        val lore = listOf(
            "<gray>Trust Score: <red>${profile.trustScore}<dark_gray>/100",
            "<gray>Playtime: <white>${formatPlaytime(profile.playtimeMinutes)}",
            "",
            "<dark_gray>Your Trust Score will be tied to",
            "<dark_gray>their behavior until they graduate.",
            "",
            "<green>Click <gray>to vouch for ${online.name}"
        )
        return playerHead(online.uniqueId, online.name, "<yellow>${online.name}", lore, online)
    }

    // ------------------------------------------------------------------------------------------
    // Click handling
    // ------------------------------------------------------------------------------------------

    @EventHandler
    fun onClick(event: InventoryClickEvent) {
        val holder = event.view.topInventory.holder as? MenuHolder ?: return
        // Block every interaction (including shift-clicking items in from the player inventory).
        event.isCancelled = true

        val player = event.whoClicked as? Player ?: return
        if (player.uniqueId != holder.viewer) return
        if (event.clickedInventory != event.view.topInventory) return

        when (holder) {
            is MainMenuHolder -> handleMainClick(player, holder, event.slot, event.click)
            is VouchMenuHolder -> handleVouchClick(player, holder, event.slot)
        }
    }

    @EventHandler
    fun onDrag(event: InventoryDragEvent) {
        if (event.view.topInventory.holder is MenuHolder) event.isCancelled = true
    }

    private fun handleMainClick(player: Player, holder: MainMenuHolder, slot: Int, click: ClickType) {
        val isBedrock = plugin.geyserHook.isBedrockPlayer(player)
        when (slot) {
            PROFILE_SLOT -> {
                val code = db.getOrCreateReferralCode(player.uniqueId)
                val url = plugin.config.getString("web.public-url").orEmpty()
                if (isBedrock) {
                    player.sendMessage(
                        mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>Your referral code: <aqua><bold>$code</bold></aqua>")
                    )
                    if (url.isNotBlank()) {
                        player.sendMessage(mm.deserialize("<gray>New players can register at <aqua>$url</aqua>"))
                    }
                } else {
                    player.sendMessage(
                        Component.text("[TRUST] ", NamedTextColor.GOLD)
                            .append(Component.text("Your referral code: ", NamedTextColor.YELLOW))
                            .append(
                                Component.text(code, NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.copyToClipboard(code))
                                    .hoverEvent(HoverEvent.showText(Component.text("Click to copy", NamedTextColor.GRAY)))
                            )
                            .append(Component.text(if (url.isNotBlank()) " - new players can register at $url" else "", NamedTextColor.GRAY))
                    )
                }
                player.playSound(player.location, Sound.UI_BUTTON_CLICK, 0.6f, 1.4f)
            }

            PREV_SPONSEE_SLOT -> if (holder.page > 0) {
                holder.page--
                renderMain(player, holder)
            }

            NEXT_SPONSEE_SLOT -> {
                holder.page++
                renderMain(player, holder)
            }

            VOUCH_BUTTON_SLOT -> {
                val profile = db.getProfile(player.uniqueId) ?: return
                if (profile.trustScore < service.sponsorThreshold) {
                    player.sendMessage(Component.text("You need at least ${service.sponsorThreshold} Trust Score to sponsor players.", NamedTextColor.RED))
                    player.playSound(player.location, Sound.ENTITY_VILLAGER_NO, 0.7f, 1f)
                    return
                }
                openVouch(player)
            }

            CLOSE_SLOT_MAIN -> player.closeInventory()

            else -> {
                val sponseeUuid = holder.headSlots[slot] ?: return
                val sponsorship = db.getSponsorshipBySponsee(sponseeUuid)
                if (sponsorship == null || sponsorship.sponsorUuid != player.uniqueId || sponsorship.status != "ACTIVE") {
                    player.sendMessage(Component.text("Only ACTIVE sponsorships can be revoked.", NamedTextColor.RED))
                    player.playSound(player.location, Sound.ENTITY_VILLAGER_NO, 0.7f, 1f)
                    return
                }
                if (click != ClickType.SHIFT_RIGHT) {
                    if (isBedrock) {
                        val now = System.currentTimeMillis()
                        if (holder.pendingRevokeUuid == sponseeUuid && now - holder.pendingRevokeAt <= 5_000L) {
                            holder.pendingRevokeUuid = null
                        } else {
                            holder.pendingRevokeUuid = sponseeUuid
                            holder.pendingRevokeAt = now
                            val sponseeName = db.getProfile(sponseeUuid)?.username ?: "this player"
                            player.sendMessage(
                                mm.deserialize("<yellow>Tap <aqua>$sponseeName</aqua> again within 5 seconds to confirm revoking sponsorship.")
                            )
                            return
                        }
                    } else {
                        player.sendActionBar(mm.deserialize("<gray>Shift + Right-Click an <aqua>ACTIVE</aqua> sponsee to revoke."))
                        return
                    }
                }
                val result = service.revoke(player.uniqueId, player.name, sponseeUuid)
                player.sendMessage(result.toComponent())
                player.playSound(player.location, if (result.success) Sound.BLOCK_CHAIN_BREAK else Sound.ENTITY_VILLAGER_NO, 0.8f, 1f)
                renderMain(player, holder)
            }
        }
    }

    private fun handleVouchClick(player: Player, holder: VouchMenuHolder, slot: Int) {
        when (slot) {
            VOUCH_PREV_SLOT -> if (holder.page > 0) {
                holder.page--
                renderVouch(holder)
            }

            VOUCH_NEXT_SLOT -> {
                holder.page++
                renderVouch(holder)
            }

            VOUCH_BACK_SLOT -> openMain(player)

            VOUCH_REFRESH_SLOT -> renderVouch(holder)

            else -> {
                val targetUuid = holder.headSlots[slot] ?: return
                val target = Bukkit.getPlayer(targetUuid)
                if (target == null) {
                    player.sendMessage(Component.text("That player is no longer online.", NamedTextColor.RED))
                    renderVouch(holder)
                    return
                }
                val result = service.vouch(player, target)
                player.sendMessage(result.toComponent())
                if (result.success) {
                    player.playSound(player.location, Sound.ENTITY_PLAYER_LEVELUP, 0.7f, 1.2f)
                    openMain(player)
                } else {
                    player.playSound(player.location, Sound.ENTITY_VILLAGER_NO, 0.7f, 1f)
                    renderVouch(holder)
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Item helpers
    // ------------------------------------------------------------------------------------------

    private fun icon(material: Material, name: String, lore: List<String>): ItemStack =
        ItemStack(material).apply {
            editMeta { meta ->
                meta.displayName(text(name))
                meta.lore(lore.map(::text))
            }
        }

    private fun playerHead(uuid: UUID, name: String, displayName: String, lore: List<String>, online: Player? = null): ItemStack =
        ItemStack(Material.PLAYER_HEAD).apply {
            editMeta(SkullMeta::class.java) { meta ->
                // Online players carry their full profile (with skin textures); offline/Bedrock ones are resolved safely.
                try {
                    meta.playerProfile = (online ?: Bukkit.getPlayer(uuid))?.playerProfile
                        ?: Bukkit.createProfile(uuid, name.take(16))
                } catch (_: Throwable) {
                    // Fallback to default skull texture if profile creation fails for non-standard names
                }
                meta.displayName(text(displayName))
                meta.lore(lore.map(::text))
            }
        }

    private fun filler(): ItemStack = ItemStack(Material.BLACK_STAINED_GLASS_PANE).apply {
        editMeta { it.displayName(Component.empty()) }
    }

    private fun fillBorder(inv: Inventory) {
        val pane = filler()
        for (slot in 0 until inv.size) {
            val row = slot / 9
            val col = slot % 9
            if (row == 0 || row == inv.size / 9 - 1 || col == 0 || col == 8) inv.setItem(slot, pane)
        }
    }

    /** MiniMessage with italics disabled (item lore is italic by default). */
    private fun text(raw: String): Component =
        if (raw.isEmpty()) Component.empty() else mm.deserialize("<!italic>$raw")

    private fun progressBar(progress: Double, length: Int = 20): String {
        val filled = (progress * length).toInt().coerceIn(0, length)
        return "<green>" + "|".repeat(filled) + "<dark_gray>" + "|".repeat(length - filled)
    }

    private fun scoreColor(score: Int) = when {
        score >= 80 -> "<gold>"
        score >= service.sponsorThreshold -> "<green>"
        score >= service.memberThreshold -> "<yellow>"
        else -> "<red>"
    }

    private fun tierColor(score: Int) = scoreColor(score)

    private fun formatPlaytime(minutes: Int) = "${minutes / 60}h ${minutes % 60}m"

    companion object {
        private const val MAIN_SIZE = 45
        private const val VOUCH_SIZE = 54

        const val PROFILE_SLOT = 4
        val SPONSEE_SLOTS = (19..25).toList()
        const val PREV_SPONSEE_SLOT = 18
        const val NEXT_SPONSEE_SLOT = 26
        const val VOUCH_BUTTON_SLOT = 40
        const val CLOSE_SLOT_MAIN = 44

        const val VOUCH_CONTENT_SLOTS = 45
        const val VOUCH_PREV_SLOT = 45
        const val VOUCH_BACK_SLOT = 48
        const val VOUCH_REFRESH_SLOT = 50
        const val VOUCH_NEXT_SLOT = 53
    }
}
