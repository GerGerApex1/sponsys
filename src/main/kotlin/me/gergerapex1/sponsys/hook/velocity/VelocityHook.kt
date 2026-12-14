package me.gergerapex1.sponsys.hook.velocity

import com.google.common.io.ByteStreams
import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.service.PenaltySeverity
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.plugin.messaging.PluginMessageListener
import java.util.UUID

/**
 * Paper-side Velocity & Limbo integration hook.
 *
 * Coordinates with the Velocity proxy (both when Sponsys is installed on Velocity via the
 * `sponsys:velocity` channel / Web API, and via standard `BungeeCord` plugin messaging).
 */
class VelocityHook(private val plugin: Sponsys) : PluginMessageListener {

    companion object {
        const val CHANNEL = "sponsys:velocity"
        const val BUNGEECORD_CHANNEL = "BungeeCord"
    }

    val isEnabled: Boolean
        get() = plugin.config.getBoolean("velocity.enabled", true)

    val mainServer: String
        get() = plugin.config.getString("velocity.main-server", "main")?.trim()?.takeIf { it.isNotEmpty() } ?: "main"

    val limboServer: String
        get() = plugin.config.getString("velocity.limbo-server", "limbo")?.trim()?.takeIf { it.isNotEmpty() } ?: "limbo"

    fun initialize() {
        val messenger = plugin.server.messenger
        if (!messenger.isOutgoingChannelRegistered(plugin, CHANNEL)) {
            messenger.registerOutgoingPluginChannel(plugin, CHANNEL)
        }
        if (!messenger.isIncomingChannelRegistered(plugin, CHANNEL)) {
            messenger.registerIncomingPluginChannel(plugin, CHANNEL, this)
        }
        if (!messenger.isOutgoingChannelRegistered(plugin, BUNGEECORD_CHANNEL)) {
            messenger.registerOutgoingPluginChannel(plugin, BUNGEECORD_CHANNEL)
        }

        if (isEnabled) {
            plugin.logger.info("Velocity Limbo integration enabled (main='$mainServer', limbo='$limboServer').")
        }
    }

    fun shutdown() {
        val messenger = plugin.server.messenger
        if (messenger.isOutgoingChannelRegistered(plugin, CHANNEL)) {
            messenger.unregisterOutgoingPluginChannel(plugin, CHANNEL)
        }
        if (messenger.isIncomingChannelRegistered(plugin, CHANNEL)) {
            messenger.unregisterIncomingPluginChannel(plugin, CHANNEL, this)
        }
    }

    /**
     * Called when a player is added to the whitelist (via Web registration, /sponsor whitelist add,
     * or /sponsor changesponsor). Signals Velocity to move the player from Limbo to the Main server.
     */
    fun onPlayerWhitelisted(uuid: UUID?, username: String) {
        if (!isEnabled) return

        val carrier = Bukkit.getOnlinePlayers().firstOrNull() ?: return

        // 1. Send custom sponsys:velocity packet (handled by SponsysVelocity on the proxy)
        try {
            val out = ByteStreams.newDataOutput()
            out.writeUTF("WHITELISTED")
            out.writeUTF(uuid?.toString().orEmpty())
            out.writeUTF(username)
            out.writeUTF(mainServer)
            out.writeUTF(getPublicUrl())
            carrier.sendPluginMessage(plugin, CHANNEL, out.toByteArray())
        } catch (t: Throwable) {
            plugin.logger.warning("Failed to send WHITELISTED plugin message: ${t.message}")
        }

        // 2. Also send BungeeCord ConnectOther if configured (works even if Sponsys isn't on Velocity)
        if (plugin.config.getBoolean("velocity.bungeecord-connect-other", true)) {
            try {
                val out = ByteStreams.newDataOutput()
                out.writeUTF("ConnectOther")
                out.writeUTF(username)
                out.writeUTF(mainServer)
                carrier.sendPluginMessage(plugin, BUNGEECORD_CHANNEL, out.toByteArray())
            } catch (t: Throwable) {
                plugin.logger.warning("Failed to send BungeeCord ConnectOther packet: ${t.message}")
            }
        }
    }

    /**
     * Called when a player is removed from the whitelist.
     * Instead of disconnecting them from the network, sends them to the Limbo server if configured.
     * Returns true if the online player was handled by Velocity hook.
     */
    fun onPlayerUnwhitelisted(uuid: UUID, username: String): Boolean {
        val online = Bukkit.getPlayer(uuid)
            ?: Bukkit.getPlayerExact(username)
            ?: plugin.geyserHook.candidateNames(username).firstNotNullOfOrNull { Bukkit.getPlayerExact(it) }

        if (isEnabled) {
            val carrier = online ?: Bukkit.getOnlinePlayers().firstOrNull()
            if (carrier != null) {
                try {
                    val out = ByteStreams.newDataOutput()
                    out.writeUTF("UNWHITELISTED")
                    out.writeUTF(uuid.toString())
                    out.writeUTF(username)
                    out.writeUTF(limboServer)
                    out.writeUTF(getPublicUrl())
                    carrier.sendPluginMessage(plugin, CHANNEL, out.toByteArray())
                } catch (t: Throwable) {
                    plugin.logger.warning("Failed to send UNWHITELISTED plugin message: ${t.message}")
                }
            }
        }

        if (online == null) return false

        if (isEnabled && plugin.config.getBoolean("velocity.send-to-limbo-on-unwhitelist", true)) {
            val rawMsg = plugin.config.getString(
                "velocity.messages.removed-to-limbo",
                "<red><bold>[WHITELIST]</bold> You have been removed from the whitelist and moved to Limbo.</red>"
            ).orEmpty()
            if (rawMsg.isNotBlank()) {
                online.sendMessage(
                    plugin.mm.deserialize(
                        rawMsg,
                        Placeholder.unparsed("url", getPublicUrl()),
                        Placeholder.unparsed("player", online.name),
                        Placeholder.unparsed("main_server", mainServer),
                        Placeholder.unparsed("limbo_server", limboServer)
                    )
                )
            }
            sendPlayerToServer(online, limboServer)

            // Fallback kick after 1.5s if the player is still on this backend server
            // (e.g. if not connected through Velocity or if the limbo server is offline).
            val playerUuid = online.uniqueId
            Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                val stillHere = Bukkit.getPlayer(playerUuid)
                if (stillHere != null && stillHere.isOnline) {
                    stillHere.kick(plugin.mm.deserialize("<red>You have been removed from the whitelist.</red>"))
                }
            }, 30L)
            return true
        }

        return false
    }

    /**
     * Redirects an online player to the Limbo server via BungeeCord plugin messaging,
     * with a fallback kick if the transfer does not occur.
     */
    fun sendToLimbo(player: Player, message: Component? = null) {
        if (message != null) {
            player.sendMessage(message)
        }
        sendPlayerToServer(player, limboServer)
        val playerUuid = player.uniqueId
        val fallbackKickMsg = message ?: plugin.mm.deserialize("<red>You are not whitelisted on this server!</red>")
        Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            val stillHere = Bukkit.getPlayer(playerUuid)
            if (stillHere != null && stillHere.isOnline) {
                stillHere.kick(fallbackKickMsg)
            }
        }, 30L)
    }

    private fun sendPlayerToServer(player: Player, serverName: String) {
        try {
            val out = ByteStreams.newDataOutput()
            out.writeUTF("Connect")
            out.writeUTF(serverName)
            player.sendPluginMessage(plugin, BUNGEECORD_CHANNEL, out.toByteArray())
        } catch (t: Throwable) {
            plugin.logger.warning("Failed to send BungeeCord Connect packet for ${player.name}: ${t.message}")
        }
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel != CHANNEL) return
        try {
            val input = ByteStreams.newDataInput(message)
            when (input.readUTF()) {
                "CHECK_WHITELIST" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    val whitelistEnabled = plugin.config.getBoolean("whitelist.enabled", true)
                    val isOp = uuid != null && Bukkit.getOfflinePlayer(uuid).isOp
                    val candidates = plugin.geyserHook.candidateNames(username)
                    val whitelisted = !whitelistEnabled || isOp || plugin.db.isWhitelisted(uuid, username, candidates)

                    val out = ByteStreams.newDataOutput()
                    out.writeUTF("WHITELIST_STATUS")
                    out.writeUTF(uuidStr)
                    out.writeUTF(username)
                    out.writeBoolean(whitelisted)
                    out.writeUTF(getPublicUrl())
                    player.sendPluginMessage(plugin, CHANNEL, out.toByteArray())
                }

                "WEB_SYNC_WHITELIST_ADD" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val sponsorUuidStr = input.readUTF()
                    val syncNative = input.readBoolean()
                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    if (uuid != null) {
                        if (syncNative) {
                            plugin.geyserHook.syncBukkitWhitelist(uuid, username, true)
                        }
                        plugin.placeholderHook.invalidateCache(uuid)
                        if (sponsorUuidStr.isNotEmpty()) {
                            val candidates = plugin.geyserHook.candidateNames(username)
                            val joined = Bukkit.getPlayer(uuid)
                                ?: Bukkit.getPlayerExact(username)
                                ?: candidates.firstNotNullOfOrNull { Bukkit.getPlayerExact(it) }
                            if (joined != null) {
                                plugin.service.applyPendingReferral(joined)
                            }
                        }
                    }
                }

                "WEB_SYNC_WHITELIST_REMOVE" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    if (uuid != null) {
                        plugin.geyserHook.syncBukkitWhitelist(uuid, username, false)
                        plugin.placeholderHook.invalidateCache(uuid)
                    }
                }

                "WEB_SYNC_TRUST_CHANGED" -> {
                    val count = input.readInt().coerceIn(0, 8)
                    repeat(count) {
                        val u = runCatching { UUID.fromString(input.readUTF()) }.getOrNull()
                        if (u != null) {
                            plugin.placeholderHook.invalidateCache(u)
                            plugin.luckPermsHook.onTrustChanged(u)
                        }
                    }
                    val cmdKey = input.readUTF()
                    val targetName = input.readUTF()
                    if (cmdKey.isNotEmpty() && targetName.isNotEmpty()) {
                        plugin.service.runConfiguredCommand(cmdKey, targetName)
                    }
                }

                "WEB_SYNC_ENFORCE_PENALTY" -> {
                    val offenderUuid = runCatching { UUID.fromString(input.readUTF()) }.getOrNull()
                    val severityName = input.readUTF()
                    val reason = input.readUTF()
                    val sponsorName = input.readUTF().takeIf { it.isNotEmpty() }
                    val sponsorUuid = runCatching { UUID.fromString(input.readUTF()) }.getOrNull()
                    val actor = input.readUTF()

                    if (offenderUuid != null) {
                        plugin.placeholderHook.invalidateCache(offenderUuid)
                        plugin.luckPermsHook.onTrustChanged(offenderUuid)
                        if (sponsorUuid != null) {
                            plugin.placeholderHook.invalidateCache(sponsorUuid)
                            plugin.luckPermsHook.onTrustChanged(sponsorUuid)
                        }
                        val profile = plugin.db.getProfile(offenderUuid)
                        val severity = PenaltySeverity.entries.firstOrNull { it.name == severityName }
                        if (profile != null && severity != null) {
                            plugin.service.enforcePenalty(profile, severity, reason, sponsorName, actor)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            plugin.logger.warning("Failed to handle incoming sponsys:velocity message: ${t.message}")
        }
    }

    fun getPublicUrl(): String {
        val velUrl = plugin.config.getString("velocity.public-url").orEmpty().trim()
        if (velUrl.isNotBlank()) return velUrl
        val configured = plugin.config.getString("web.public-url").orEmpty().trim()
        if (configured.isNotBlank()) return configured
        val host = plugin.config.getString("web.host", "localhost")?.takeIf { it != "0.0.0.0" } ?: "localhost"
        val port = plugin.config.getInt("web.port", 8080)
        return "http://$host:$port"
    }
}
