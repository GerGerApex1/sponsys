package me.gergerapex1.sponsys.hook

import com.google.common.io.ByteStreams
import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.service.PenaltySeverity
import org.bukkit.Bukkit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LibertyBansHook(private val plugin: Sponsys) {

    private var apiHandler: LibertyBansApiHandler? = null
    private var dbSync: LibertyBansDbSync? = null

    // Track recently penalized UUIDs by Sponsys to avoid double deductions when PostPunishEvent fires
    private val recentlyPenalizedBySponsys = ConcurrentHashMap<UUID, Long>()

    val isApiHooked: Boolean
        get() = apiHandler != null

    fun initialize() {
        if (!plugin.config.getBoolean("libertybans.enabled", true)) {
            plugin.logger.info("LibertyBans integration is disabled in config.yml.")
            return
        }

        // Check if LibertyBans API is present on this server
        val hookApi = plugin.config.getBoolean("libertybans.hook-api", true)
        if (hookApi && isLibertyBansLoadedOnServer()) {
            try {
                val handler = LibertyBansApiHandler(plugin, this)
                if (handler.register()) {
                    apiHandler = handler
                    plugin.logger.info("Successfully hooked into LibertyBans API on backend server!")
                }
            } catch (t: Throwable) {
                plugin.logger.warning("Failed to initialize LibertyBans API hook: ${t.message}")
            }
        } else {
            plugin.logger.info("LibertyBans API not present on backend (operating in Proxy / Standalone mode).")
        }

        // Initialize DB sync if enabled
        if (plugin.config.getBoolean("libertybans.database-sync.enabled", false)) {
            try {
                val sync = LibertyBansDbSync(plugin, this)
                sync.start()
                dbSync = sync
                plugin.logger.info("LibertyBans Database Sync started.")
            } catch (t: Throwable) {
                plugin.logger.warning("Failed to start LibertyBans Database Sync: ${t.message}")
            }
        }
    }

    fun shutdown() {
        try {
            apiHandler?.unregister()
        } catch (t: Throwable) {
            plugin.logger.warning("Error unregistering LibertyBans API handler: ${t.message}")
        }
        apiHandler = null

        try {
            dbSync?.stop()
        } catch (t: Throwable) {
            plugin.logger.warning("Error stopping LibertyBans DB sync: ${t.message}")
        }
        dbSync = null
        recentlyPenalizedBySponsys.clear()
    }

    fun markSelfPenalized(uuid: UUID) {
        recentlyPenalizedBySponsys[uuid] = System.currentTimeMillis() + 10_000L // 10s cooldown
    }

    fun isSelfPenalized(uuid: UUID): Boolean {
        val expiry = recentlyPenalizedBySponsys[uuid] ?: return false
        if (System.currentTimeMillis() > expiry) {
            recentlyPenalizedBySponsys.remove(uuid)
            return false
        }
        return true
    }

    /**
     * Enforces penalty via LibertyBans (API or Proxy mode).
     * Returns true if handled by LibertyBans, false to let standard built-in enforcement run.
     */
    fun enforce(
        offender: TrustProfile,
        severity: PenaltySeverity,
        reason: String,
        sponsorName: String?,
        actor: String
    ): Boolean {
        if (!plugin.config.getBoolean("libertybans.enabled", true)) return false

        // 1. If API is available and enforce-via-libertybans is true, draft punishment through LibertyBans API
        if (plugin.config.getBoolean("libertybans.enforce-via-libertybans", true) && apiHandler != null) {
            markSelfPenalized(offender.uuid)
            val success = apiHandler!!.enactPenalty(offender.uuid, severity, reason, actor)
            if (success) return true
        }

        // 2. Proxy-mode: execute configured commands
        val proxyCommand = plugin.config.getString("libertybans.proxy-mode.commands.${severity.name}").orEmpty()
        val durationMinutes = plugin.config.getLong("settings.penalties.${severity.name}.ban-duration-minutes", 4320L)

        var commandExecuted = false
        if (proxyCommand.isNotBlank()) {
            val cmd = proxyCommand
                .replace("%player%", offender.username)
                .replace("%reason%", reason)
                .replace("%duration_minutes%", durationMinutes.toString())
                .replace("%sponsor%", sponsorName ?: "none")
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
            commandExecuted = true
        }

        // 3. Kick via BungeeCord plugin messaging channel if configured
        if (plugin.config.getBoolean("libertybans.proxy-mode.kick-via-bungeecord", true) &&
            (severity == PenaltySeverity.TEMPBAN || severity == PenaltySeverity.PERMBAN)
        ) {
            kickViaBungeeCord(offender.username, reason)
        }

        return commandExecuted
    }

    private fun kickViaBungeeCord(playerName: String, reason: String) {
        val player = Bukkit.getPlayerExact(playerName) ?: Bukkit.getOnlinePlayers().firstOrNull() ?: return
        try {
            val out = ByteStreams.newDataOutput()
            out.writeUTF("KickPlayer")
            out.writeUTF(playerName)
            out.writeUTF(reason)
            player.sendPluginMessage(plugin, "BungeeCord", out.toByteArray())
        } catch (t: Throwable) {
            plugin.logger.warning("Failed to send BungeeCord KickPlayer packet: ${t.message}")
        }
    }

    private fun isLibertyBansLoadedOnServer(): Boolean {
        return runCatching {
            Class.forName("space.arim.libertybans.api.LibertyBans")
            Bukkit.getPluginManager().isPluginEnabled("LibertyBans")
        }.getOrDefault(false)
    }

    fun onPlayerQuit(uuid: UUID) {
        dbSync?.checkPlayerPunishmentAsync(uuid)
    }
}
