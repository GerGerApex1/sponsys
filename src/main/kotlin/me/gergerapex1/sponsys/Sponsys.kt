package me.gergerapex1.sponsys

import me.gergerapex1.sponsys.commands.TrustCommand
import me.gergerapex1.sponsys.database.DatabaseConfig
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.gui.TrustGui
import me.gergerapex1.sponsys.hook.LibertyBansHook
import me.gergerapex1.sponsys.hook.geyser.GeyserHook
import me.gergerapex1.sponsys.hook.luckperms.LuckPermsHook
import me.gergerapex1.sponsys.hook.placeholder.PlaceholderApiHook
import me.gergerapex1.sponsys.hook.velocity.VelocityHook
import me.gergerapex1.sponsys.listeners.TrustListener
import me.gergerapex1.sponsys.service.TrustService
import me.gergerapex1.sponsys.web.PaperWebHost
import me.gergerapex1.sponsys.web.WebHostTarget
import me.gergerapex1.sponsys.web.WebServerManager
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.Bukkit
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class Sponsys : JavaPlugin() {
    lateinit var db: DatabaseManager
        private set
    lateinit var service: TrustService
        private set
    lateinit var gui: TrustGui
        private set
    lateinit var libertyBansHook: LibertyBansHook
        private set
    lateinit var placeholderHook: PlaceholderApiHook
        private set
    lateinit var luckPermsHook: LuckPermsHook
        private set
    lateinit var velocityHook: VelocityHook
        private set
    lateinit var geyserHook: GeyserHook
        private set
    var web: WebServerManager? = null
        private set
    val mm: MiniMessage = MiniMessage.miniMessage()

    /** Thread-safe snapshot of online player UUIDs, readable from web server threads. */
    val onlinePlayers: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun onEnable() {
        saveDefaultConfig()
        ensureAdminToken()
        exportWebAssets()

        db = DatabaseManager(buildDatabaseConfig()).apply { initialize() }
        geyserHook = GeyserHook(this).apply { initialize() }
        service = TrustService(this, db)
        gui = TrustGui(this, db, service)

        server.messenger.registerOutgoingPluginChannel(this, "BungeeCord")
        velocityHook = VelocityHook(this).apply { initialize() }
        libertyBansHook = LibertyBansHook(this).apply { initialize() }
        placeholderHook = PlaceholderApiHook(this).apply { initialize() }
        luckPermsHook = LuckPermsHook(this).apply { initialize() }

        val commandExecutor = TrustCommand(this, db, service, gui)
        getCommand("sponsor")?.apply {
            setExecutor(commandExecutor)
            tabCompleter = commandExecutor
        }

        Bukkit.getPluginManager().registerEvents(TrustListener(this, db, service), this)
        Bukkit.getPluginManager().registerEvents(gui, this)

        // Handle /reload or late enable: register profiles of players who are already online.
        for (player in Bukkit.getOnlinePlayers()) {
            onlinePlayers += player.uniqueId
            db.ensureProfile(player.uniqueId, player.name)
        }

        // Every 60 seconds (1200 ticks), increment playtime & check for graduations
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, Runnable {
            val gradMinutes = config.getInt("settings.graduation-playtime-minutes", 1200)
            for (player in Bukkit.getOnlinePlayers()) {
                val uuid = player.uniqueId
                val newPlaytime = db.incrementPlaytime(uuid)

                // Promote clean players to Sponsor tier after reaching playtime milestone
                val profile = db.getProfile(uuid)
                if (profile != null && profile.trustScore in 20..49 && newPlaytime >= gradMinutes) {
                    db.adjustTrustScore(uuid, 30)
                    placeholderHook.invalidateCache(uuid)
                    luckPermsHook.onTrustChanged(uuid)
                    player.sendMessage(
                        mm.deserialize("<gold><bold>[TRUST]</bold> <green>You reached 50 Trust Score and unlocked Sponsor privileges!")
                    )
                }

                // Check if they are an active sponsee ready to graduate
                val sponsorUuid = db.checkAndGraduate(uuid, newPlaytime, gradMinutes)
                if (sponsorUuid != null) {
                    placeholderHook.invalidateCache(uuid)
                    placeholderHook.invalidateCache(sponsorUuid)
                    luckPermsHook.onTrustChanged(uuid)
                    luckPermsHook.onTrustChanged(sponsorUuid)
                    db.logAudit("SYSTEM", "GRADUATE", player.name, "Reached $gradMinutes minutes")
                    service.announceGraduation(uuid, player.name, sponsorUuid)
                }
            }
        }, 1200L, 1200L)

        // Every 10 minutes, expire web referrals nobody redeemed (frees the sponsor's reserved slot).
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, Runnable {
            val expired = db.expireOldReferrals(service.referralExpiryDays)
            if (expired > 0) logger.info("Expired $expired unredeemed web referral(s).")
        }, 200L, 12_000L)

        web = WebServerManager(PaperWebHost(this, db, service)).also { it.start() }

        logger.info("TrustSponsor System (Kotlin) enabled successfully.")
    }

    override fun onDisable() {
        if (::luckPermsHook.isInitialized) {
            luckPermsHook.shutdown()
        }
        if (::placeholderHook.isInitialized) {
            placeholderHook.shutdown()
        }
        if (::libertyBansHook.isInitialized) {
            libertyBansHook.shutdown()
        }
        if (::velocityHook.isInitialized) {
            velocityHook.shutdown()
        }
        if (::geyserHook.isInitialized) {
            geyserHook.shutdown()
        }
        server.messenger.unregisterOutgoingPluginChannel(this, "BungeeCord")
        web?.stop()
        web = null
        if (::db.isInitialized) {
            db.close()
        }
    }

    /** Reloads config.yml and restarts the web server so port/token changes apply. */
    fun reloadEverything() {
        reloadConfig()
        ensureAdminToken()
        if (::db.isInitialized) {
            db.reconfigureAndReconnect(buildDatabaseConfig())
        }
        if (::luckPermsHook.isInitialized) {
            luckPermsHook.shutdown()
        }
        luckPermsHook = LuckPermsHook(this).apply { initialize() }
        if (::placeholderHook.isInitialized) {
            placeholderHook.shutdown()
        }
        placeholderHook = PlaceholderApiHook(this).apply { initialize() }
        if (::libertyBansHook.isInitialized) {
            libertyBansHook.shutdown()
        }
        libertyBansHook = LibertyBansHook(this).apply { initialize() }
        if (::velocityHook.isInitialized) {
            velocityHook.shutdown()
        }
        velocityHook = VelocityHook(this).apply { initialize() }
        if (::geyserHook.isInitialized) {
            geyserHook.shutdown()
        }
        geyserHook = GeyserHook(this).apply { initialize() }
        web?.stop()
        web = WebServerManager(PaperWebHost(this, db, service)).also { it.start() }
    }

    private fun buildDatabaseConfig(): DatabaseConfig = DatabaseConfig(
        dataFolder = dataFolder,
        sqliteFileOverride = null,
        mysqlUrl = config.getString("settings.database.url").orEmpty().trim(),
        mysqlUsername = config.getString("settings.database.username").orEmpty(),
        mysqlPassword = config.getString("settings.database.password").orEmpty(),
        logInfo = { logger.info(it) },
        logError = { logger.severe(it) }
    )

    /** Generates strong random tokens on first run instead of shipping a guessable default. */
    private fun ensureAdminToken() {
        val hostTarget = WebHostTarget.parse(config.getString("web.host-on", "PAPER"))
        if (hostTarget == WebHostTarget.VELOCITY) {
            return
        }
        var changed = false
        val token = config.getString("web.admin-token").orEmpty()
        if (token.isBlank() || token == WebServerManager.DEFAULT_TOKEN_PLACEHOLDER) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            config.set("web.admin-token", generated)
            changed = true
            logger.warning("Generated a new web admin token and saved it to config.yml (web.admin-token). Keep it secret!")
        }

        val velocityToken = config.getString("velocity.api-token").orEmpty()
        if (velocityToken.isBlank() || velocityToken == WebServerManager.DEFAULT_TOKEN_PLACEHOLDER) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            config.set("velocity.api-token", generated)
            changed = true
            logger.warning("Generated a new Velocity API token and saved it to config.yml (velocity.api-token). Copy this token to your Velocity proxy's config.yml!")
        }

        if (changed) {
            saveConfig()
        }
    }

    /**
     * Optionally copies the bundled web UI to plugins/sponsys/web/ so server owners can customise it.
     * Off by default so plugin updates ship UI fixes; once exported, the on-disk copy takes precedence.
     */
    private fun exportWebAssets() {
        if (!config.getBoolean("web.export-index-html", false)) return
        if (!File(dataFolder, "web/index.html").exists()) {
            saveResource("web/index.html", false)
        }
    }
}
