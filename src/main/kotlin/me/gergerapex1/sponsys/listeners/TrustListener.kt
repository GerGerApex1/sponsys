package me.gergerapex1.sponsys.listeners

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.service.TrustService
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerLoginEvent
import org.bukkit.event.player.PlayerQuitEvent
import java.util.concurrent.TimeUnit

class TrustListener(
    private val plugin: Sponsys,
    private val db: DatabaseManager,
    private val service: TrustService
) : Listener {

    @EventHandler(priority = EventPriority.HIGH)
    fun onPreLogin(event: AsyncPlayerPreLoginEvent) {
        if (!plugin.config.getBoolean("whitelist.enabled", true)) return

        // When paper-redirect-on-join is true, let the player finish connecting so Paper can send a BungeeCord Connect packet to limbo
        if (plugin.velocityHook.isEnabled && plugin.config.getBoolean("velocity.paper-redirect-on-join", false)) {
            return
        }

        val uuid = event.uniqueId
        val name = event.name

        // Server operators always bypass whitelist
        if (Bukkit.getOfflinePlayer(uuid).isOp) return

        val candidates = plugin.geyserHook.candidateNames(name)
        if (!db.isWhitelisted(uuid, name, candidates)) {
            val url = getPublicUrl()
            val rawMsg = plugin.config.getString(
                "whitelist.kick-message",
                "<red><bold>You are not whitelisted on this server!</bold></red><newline><newline>" +
                        "<yellow>You must register on our website first to be whitelisted:</yellow><newline>" +
                        "<aqua><url></aqua>"
            ).orEmpty()
            val parsedMsg = plugin.placeholderHook.parse(Bukkit.getOfflinePlayer(uuid), rawMsg)
            val kickMsg = plugin.mm.deserialize(
                parsedMsg,
                Placeholder.unparsed("url", url),
                Placeholder.unparsed("player", name)
            )
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_WHITELIST, kickMsg)
        } else if (
            Bukkit.hasWhitelist() &&
            plugin.config.getBoolean("whitelist.sync-bukkit-whitelist", true) &&
            !Bukkit.isPrimaryThread() &&
            !Bukkit.getOfflinePlayer(uuid).isWhitelisted
        ) {
            // Ensure players whitelisted via Velocity's web server while Paper was empty are added to Paper's native whitelist before PlayerList checks it.
            try {
                Bukkit.getScheduler().callSyncMethod(plugin) {
                    plugin.geyserHook.syncBukkitWhitelist(uuid, name, true)
                }.get(3, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    fun onLogin(event: PlayerLoginEvent) {
        if (!plugin.config.getBoolean("whitelist.enabled", true)) return
        val player = event.player

        if (player.isOp || player.hasPermission("trustsponsor.whitelist.bypass") || player.hasPermission("trustsponsor.admin")) {
            return
        }

        if (plugin.velocityHook.isEnabled && plugin.config.getBoolean("velocity.paper-redirect-on-join", false)) {
            return
        }

        val candidates = plugin.geyserHook.candidateNames(player.name)
        if (!db.isWhitelisted(player.uniqueId, player.name, candidates)) {
            val url = getPublicUrl()
            val rawMsg = plugin.config.getString(
                "whitelist.kick-message",
                "<red><bold>You are not whitelisted on this server!</bold></red><newline><newline>" +
                        "<yellow>You must register on our website first to be whitelisted:</yellow><newline>" +
                        "<aqua><url></aqua>"
            ).orEmpty()
            val parsedMsg = plugin.placeholderHook.parse(player, rawMsg)
            val kickMsg = plugin.mm.deserialize(
                parsedMsg,
                Placeholder.unparsed("url", url),
                Placeholder.unparsed("player", player.name)
            )
            event.disallow(PlayerLoginEvent.Result.KICK_WHITELIST, kickMsg)
        }
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player

        val candidates = plugin.geyserHook.candidateNames(player.name)

        if (plugin.config.getBoolean("whitelist.enabled", true) &&
            !player.isOp &&
            !player.hasPermission("trustsponsor.whitelist.bypass") &&
            !player.hasPermission("trustsponsor.admin") &&
            !db.isWhitelisted(player.uniqueId, player.name, candidates)
        ) {
            val url = getPublicUrl()
            val rawMsg = plugin.config.getString(
                "whitelist.kick-message",
                "<red><bold>You are not whitelisted on this server!</bold></red><newline><newline>" +
                        "<yellow>You must register on our website first to be whitelisted:</yellow><newline>" +
                        "<aqua><url></aqua>"
            ).orEmpty()
            val parsedMsg = plugin.placeholderHook.parse(player, rawMsg)
            val kickMsg = plugin.mm.deserialize(
                parsedMsg,
                Placeholder.unparsed("url", url),
                Placeholder.unparsed("player", player.name)
            )
            if (plugin.velocityHook.isEnabled) {
                Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                    if (player.isOnline) {
                        plugin.velocityHook.sendToLimbo(player, kickMsg)
                    }
                }, 2L)
            } else {
                player.kick(kickMsg)
            }
            return
        }

        plugin.onlinePlayers += player.uniqueId
        db.ensureProfile(player.uniqueId, player.name)

        // If this player matched whitelist by username (e.g., registered while Geyser/Mojang API was down),
        // upgrade their whitelist row to their real Floodgate/Java UUID and sync Paper's whitelist.
        if (db.syncWhitelistUuid(player.uniqueId, player.name, candidates)) {
            plugin.geyserHook.syncBukkitWhitelist(player.uniqueId, player.name, true)
        }

        // Cache Floodgate-uploaded Bedrock skin texture hash for web dashboard avatars
        if (plugin.geyserHook.isBedrockPlayer(player)) {
            plugin.geyserHook.cacheOnlineBedrockSkin(player)
            Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                if (player.isOnline) plugin.geyserHook.cacheOnlineBedrockSkin(player)
            }, 40L)
        }

        // Sync LuckPerms tier if group sync on join is enabled
        if (plugin.config.getBoolean("luckperms.group-sync.sync-on-join", true)) {
            plugin.luckPermsHook.syncPlayerTier(player.uniqueId)
        }

        // Auto-vouch players who registered on the website with a referral code.
        service.applyPendingReferral(player)

        val profile = db.getProfile(player.uniqueId)
        val memberThreshold = plugin.config.getInt("settings.member-threshold", 20)
        if (profile != null && profile.trustScore < memberThreshold) {
            val url = getPublicUrl()
            val webHint = if (url.isNotBlank()) " or register with a referral code at <aqua>$url</aqua>" else ""
            player.sendMessage(
                plugin.mm.deserialize(
                    "<gold><bold>[TRUST]</bold> <yellow>You are currently <red>Unverified (Score: ${profile.trustScore})</red>. " +
                            "Ask a trusted player to run <aqua>/sponsor vouch ${player.name}</aqua>$webHint to unlock building!"
                )
            )
        }
    }

    private fun getPublicUrl(): String {
        val configured = plugin.config.getString("web.public-url").orEmpty().trim()
        if (configured.isNotBlank()) return configured
        val host = plugin.config.getString("web.host", "localhost")?.takeIf { it != "0.0.0.0" } ?: "localhost"
        val port = plugin.config.getInt("web.port", 8080)
        return "http://$host:$port"
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        plugin.onlinePlayers -= event.player.uniqueId
        plugin.libertyBansHook.onPlayerQuit(event.player.uniqueId)
    }

    private fun isUnverified(player: Player): Boolean {
        if (player.hasPermission("trustsponsor.admin")) return false
        val profile = db.getProfile(player.uniqueId) ?: return true
        val threshold = plugin.config.getInt("settings.member-threshold", 20)
        return profile.trustScore < threshold
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        if (isUnverified(event.player)) {
            event.isCancelled = true
            event.player.sendActionBar(
                plugin.mm.deserialize("<red>You must be sponsored by a trusted player to break blocks!")
            )
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        if (isUnverified(event.player)) {
            event.isCancelled = true
            event.player.sendActionBar(
                plugin.mm.deserialize("<red>You must be sponsored by a trusted player to place blocks!")
            )
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        if (isUnverified(event.player)) {
            event.isCancelled = true
            event.player.sendActionBar(
                plugin.mm.deserialize("<red>Unverified players cannot use buckets!")
            )
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onInteract(event: PlayerInteractEvent) {
        val type = event.item?.type ?: return
        if (type in setOf(Material.FLINT_AND_STEEL, Material.FIRE_CHARGE, Material.TNT) && isUnverified(event.player)) {
            event.isCancelled = true
            event.player.sendActionBar(
                plugin.mm.deserialize("<red>Unverified players cannot use fire or explosives!")
            )
        }
    }
}
