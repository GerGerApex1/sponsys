package me.gergerapex1.sponsys.velocity

import com.google.common.io.ByteArrayDataOutput
import com.google.common.io.ByteStreams
import com.google.gson.JsonParser
import com.google.inject.Inject
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.event.PostOrder
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.KickedFromServerEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier
import com.velocitypowered.api.proxy.server.RegisteredServer
import com.velocitypowered.api.scheduler.ScheduledTask
import me.gergerapex1.sponsys.database.DatabaseConfig
import me.gergerapex1.sponsys.database.DatabaseConnector
import me.gergerapex1.sponsys.database.DatabaseMethod
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.DatabaseMigrator
import me.gergerapex1.sponsys.database.MigrationResult
import me.gergerapex1.sponsys.hook.geyser.BedrockUtil
import me.gergerapex1.sponsys.hook.geyser.GeyserGlobalApi
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.web.WebServerManager
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.kyori.adventure.title.Title
import org.slf4j.Logger
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Velocity proxy entrypoint for SponSys.
 *
 * Routes unwhitelisted players to the configured Limbo server and automatically transfers
 * them to the main server as soon as they become whitelisted on the website or in-game.
 */
class SponsysVelocity @Inject constructor(
    val proxy: ProxyServer,
    val logger: Logger,
    @DataDirectory val dataDirectory: Path
) {
    companion object {
        val CHANNEL: MinecraftChannelIdentifier = MinecraftChannelIdentifier.create("sponsys", "velocity")
        private const val CACHE_TTL_MS = 2_000L
        private const val TRANSFER_COOLDOWN_MS = 5_000L
    }

    private val mm: MiniMessage = MiniMessage.miniMessage()
    private val plainSerializer = PlainTextComponentSerializer.plainText()
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build()

    val config = VelocityConfig(dataDirectory, logger)
    val geyserHook = VelocityGeyserHook(proxy, config, logger)

    var db: DatabaseManager? = null
        private set
    var web: WebServerManager? = null
        private set

    /** Players currently held in Limbo waiting to be whitelisted -> timestamp (ms) when they entered Limbo. */
    private val limboPlayers = ConcurrentHashMap<UUID, Long>()

    /** Short-lived whitelist status cache + push updates from Paper. */
    private data class CachedWhitelist(val whitelisted: Boolean, val timestamp: Long)
    private val whitelistCache = ConcurrentHashMap<UUID, CachedWhitelist>()

    /** Cooldown map to avoid firing duplicate transfer requests for the same player. */
    private val transferringPlayers = ConcurrentHashMap<UUID, Long>()

    /** Public URL auto-discovered from the Paper server's Web API or plugin messaging. */
    @Volatile
    private var discoveredPublicUrl: String = ""

    /** Tracks whether the configured SponSys Web API URL is valid and currently reachable. */
    @Volatile
    private var apiConnected: Boolean = false

    @Volatile
    private var lastApiError: String? = "Not checked yet"

    private var pollTask: ScheduledTask? = null
    private var reminderTask: ScheduledTask? = null
    private var expiryTask: ScheduledTask? = null
    private val migrationInProgress = AtomicBoolean(false)

    @Subscribe
    fun onProxyInitialize(event: ProxyInitializeEvent) {
        config.load()
        geyserHook.initialize()
        proxy.channelRegistrar.register(CHANNEL)

        val cmdMeta = proxy.commandManager.metaBuilder("sponsysvelocity")
            .aliases("vtrust", "vsponsor", "velocitywhitelist")
            .plugin(this)
            .build()
        proxy.commandManager.register(cmdMeta, VelocityAdminCommand())

        val main = resolveMainServer()?.serverInfo?.name ?: "${config.mainServer} (not found yet)"
        val limbo = resolveLimboServer()?.serverInfo?.name ?: "${config.limboServer} (not found yet)"
        logger.info("SponSys Velocity support enabled! Main server: '$main', Limbo server: '$limbo', Mode: ${effectiveCheckModeLabel()}")

        startDatabaseAndWeb()
        startTasks()
        verifyApiOnStartupAsync()
    }

    @Subscribe
    fun onProxyShutdown(event: ProxyShutdownEvent) {
        stopTasks()
        stopDatabaseAndWeb()
        geyserHook.shutdown()
        proxy.channelRegistrar.unregister(CHANNEL)
        limboPlayers.clear()
        whitelistCache.clear()
    }

    fun reload() {
        stopTasks()
        stopDatabaseAndWeb()
        whitelistCache.clear()
        config.load()
        geyserHook.initialize()
        startDatabaseAndWeb()
        startTasks()
        verifyApiOnStartupAsync()
    }

    private fun startDatabaseAndWeb() {
        if (config.shouldRunWebServerOnVelocity) {
            val manager = DatabaseManager(buildVelocityDatabaseConfig(requireWritable = true)).apply { initialize() }
            db = manager
            web = WebServerManager(VelocityWebHost(this, manager)).also { it.start() }
            apiConnected = manager.isConnected
            lastApiError = if (manager.isConnected) null else "Database connection failed"

            expiryTask = proxy.scheduler.buildTask(this, Runnable {
                val expired = runCatching { manager.expireOldReferrals(config.referralExpiryDays) }.getOrDefault(0)
                if (expired > 0) logger.info("Expired $expired unredeemed web referral(s).")
            }).delay(10L, TimeUnit.MINUTES)
                .repeat(10L, TimeUnit.MINUTES)
                .schedule()
        } else {
            if (config.webEnabled) {
                logger.info(
                    "Web server is configured to run on '${config.webHostOn}' (web.host-on=${config.webHostOn}); " +
                            "skipping web server startup on Velocity."
                )
            }
            if (config.checkMode == "DATABASE" || config.checkMode == "DB") {
                val dbCfg = buildVelocityDatabaseConfig(requireWritable = false)
                if (dbCfg.mysqlUrl.isNotBlank() || dbCfg.sqliteFileOverride?.isFile == true) {
                    db = DatabaseManager(dbCfg).apply { initialize() }
                }
            }
        }
    }

    private fun stopDatabaseAndWeb() {
        expiryTask?.cancel()
        expiryTask = null
        web?.stop()
        web = null
        db?.close()
        db = null
    }

    private fun buildVelocityDatabaseConfig(requireWritable: Boolean): DatabaseConfig {
        val mysqlUrl = config.dbUrl.trim()
        val sqliteOverride: File? = if (mysqlUrl.isBlank()) {
            resolveVelocitySqliteFile(requireWritable)
        } else {
            null
        }
        return DatabaseConfig(
            dataFolder = dataDirectory.toFile(),
            sqliteFileOverride = sqliteOverride,
            mysqlUrl = mysqlUrl,
            mysqlUsername = config.dbUsername,
            mysqlPassword = config.dbPassword,
            logInfo = { logger.info(it) },
            logError = { logger.error(it) }
        )
    }

    private fun resolveVelocitySqliteFile(requireWritable: Boolean): File? {
        val raw = config.sqliteFile.trim()
        if (raw.isNotEmpty()) {
            val rawFile = File(raw)
            val candidate = (if (rawFile.isAbsolute) rawFile else dataDirectory.resolve(raw).toFile())
                .let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }

            if (candidate.isFile) return candidate
            if (requireWritable && (candidate.parentFile?.isDirectory == true || candidate.parentFile?.parentFile?.isDirectory == true)) {
                return candidate
            }
        }

        if (!requireWritable) return null

        val localFallback = dataDirectory.resolve("trustData.db").toFile()
        if (raw.isNotEmpty()) {
            logger.warn(
                "Shared SQLite path '$raw' was not found; using '${localFallback.absolutePath}'. " +
                        "Make sure Paper and Velocity share a MySQL database (settings.database.url) or point velocity.database.sqlite-file to Paper's trustData.db!"
            )
        }
        return localFallback
    }

    private fun effectiveCheckModeLabel(): String =
        if (config.shouldRunWebServerOnVelocity) "LOCAL_WEB_DB" else config.checkMode

    private fun startTasks() {
        if (!config.enabled) return

        // Task 1: Periodically poll whitelist status for players currently in Limbo (and retry API connection if offline)
        pollTask = proxy.scheduler.buildTask(this, Runnable {
            try {
                if (!config.shouldRunWebServerOnVelocity && !apiConnected && config.checkMode != "DATABASE" && config.checkMode != "DB") {
                    verifyApiConnection(isStartup = false)
                }
                checkLimboPlayersAndTransfer()
            } catch (t: Throwable) {
                logger.warn("Error while polling Limbo players for whitelist status: ${t.message}")
            }
        }).delay(config.checkIntervalSeconds, TimeUnit.SECONDS)
            .repeat(config.checkIntervalSeconds, TimeUnit.SECONDS)
            .schedule()

        // Task 2: ActionBar & periodic chat reminder for players waiting in Limbo
        reminderTask = proxy.scheduler.buildTask(this, Runnable {
            try {
                tickLimboNotifications()
            } catch (t: Throwable) {
                logger.warn("Error while sending Limbo notifications: ${t.message}")
            }
        }).delay(1L, TimeUnit.SECONDS)
            .repeat(1L, TimeUnit.SECONDS)
            .schedule()
    }

    private fun stopTasks() {
        pollTask?.cancel()
        pollTask = null
        reminderTask?.cancel()
        reminderTask = null
    }

    // ------------------------------------------------------------------------------------------
    // Event Listeners
    // ------------------------------------------------------------------------------------------

    @Subscribe(order = PostOrder.FIRST)
    fun onServerPreConnect(event: ServerPreConnectEvent) {
        if (!config.enabled) return
        val player = event.player
        val targetServer = event.result.server.orElse(event.originalServer) ?: return

        if (hasBypassPermission(player)) {
            limboPlayers.remove(player.uniqueId)
            return
        }

        // Case 1: Player is trying to connect to the Main (or a protected) server
        if (isProtectedServer(targetServer)) {
            val whitelisted = isWhitelisted(player.uniqueId, player.username)
            if (whitelisted) {
                limboPlayers.remove(player.uniqueId)
                return
            }

            val limbo = resolveLimboServer()
            val currentServer = player.currentServer.orElse(null)?.server

            // If player is ALREADY in Limbo and tried to run `/server main`, block the switch
            if (currentServer != null && isLimboServer(currentServer)) {
                event.result = ServerPreConnectEvent.ServerResult.denied()
                if (config.blockedServerSwitchMessage.isNotBlank()) {
                    player.sendMessage(formatMessage(config.blockedServerSwitchMessage, player.username))
                }
                return
            }

            if (limbo != null) {
                limboPlayers[player.uniqueId] = System.currentTimeMillis()
                event.result = ServerPreConnectEvent.ServerResult.allowed(limbo)
                logger.info("Player ${player.username} is not whitelisted on '${targetServer.serverInfo.name}'; routing to Limbo ('${limbo.serverInfo.name}').")
            } else {
                logger.warn("Player ${player.username} is not whitelisted, but Limbo server '${config.limboServer}' was not found in velocity.toml!")
            }
            return
        }

        // Case 2: Player is connecting directly to Limbo on initial join (e.g. velocity.toml `try = ["limbo"]`)
        if (isLimboServer(targetServer) && player.currentServer.isEmpty) {
            val whitelisted = isWhitelisted(player.uniqueId, player.username)
            if (whitelisted && config.autoForwardFromLimbo) {
                val main = resolveMainServer()
                if (main != null && !isLimboServer(main)) {
                    limboPlayers.remove(player.uniqueId)
                    event.result = ServerPreConnectEvent.ServerResult.allowed(main)
                    logger.info("Player ${player.username} is already whitelisted; forwarding from Limbo directly to '${main.serverInfo.name}'.")
                    return
                }
            } else if (!whitelisted) {
                limboPlayers[player.uniqueId] = System.currentTimeMillis()
            }
        }
    }

    @Subscribe(order = PostOrder.FIRST)
    fun onKickedFromServer(event: KickedFromServerEvent) {
        if (!config.enabled) return
        val player = event.player
        val kickedFrom = event.server

        // Never loop if kicked from Limbo itself
        if (isLimboServer(kickedFrom)) return

        if (!isProtectedServer(kickedFrom)) return

        val kickReasonPlain = event.serverKickReason.orElse(null)?.let { plainSerializer.serialize(it) }.orEmpty()
        val looksLikeWhitelistKick = kickReasonPlain.contains("whitelist", ignoreCase = true) ||
                kickReasonPlain.contains("register", ignoreCase = true)

        val whitelisted = if (looksLikeWhitelistKick) false else isWhitelisted(player.uniqueId, player.username, bypassCache = true)
        if (!whitelisted) {
            val limbo = resolveLimboServer() ?: return
            limboPlayers[player.uniqueId] = System.currentTimeMillis()
            whitelistCache[player.uniqueId] = CachedWhitelist(false, System.currentTimeMillis())

            val currentServer = player.currentServer.orElse(null)?.server
            if (currentServer == null || !isLimboServer(currentServer)) {
                val welcomeMsg = formatMessage(config.limboWelcomeMessage, player.username)
                event.result = KickedFromServerEvent.RedirectPlayer.create(limbo, welcomeMsg)
                logger.info("Redirected ${player.username} to Limbo ('${limbo.serverInfo.name}') after whitelist kick from '${kickedFrom.serverInfo.name}'.")
            }
        }
    }

    @Subscribe
    fun onServerPostConnect(event: ServerPostConnectEvent) {
        if (!config.enabled) return
        val player = event.player
        val current = player.currentServer.orElse(null)?.server ?: return

        if (isLimboServer(current)) {
            if (hasBypassPermission(player)) return

            val inLimboMap = limboPlayers.containsKey(player.uniqueId)
            val whitelisted = if (inLimboMap) false else isWhitelisted(player.uniqueId, player.username)
            if (!whitelisted) {
                limboPlayers.putIfAbsent(player.uniqueId, System.currentTimeMillis())
                sendLimboWelcome(player)
            } else if (config.autoForwardFromLimbo) {
                transferFromLimboToMain(player)
            }
        } else if (isProtectedServer(current)) {
            if (limboPlayers.remove(player.uniqueId) != null) {
                player.clearTitle()
            }
        }
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        val uuid = event.player.uniqueId
        limboPlayers.remove(uuid)
        whitelistCache.remove(uuid)
        transferringPlayers.remove(uuid)
    }

    @Subscribe
    fun onPluginMessage(event: PluginMessageEvent) {
        if (event.identifier != CHANNEL) return
        // Security: Only accept sponsys:velocity messages sent from a backend server, never from a client
        if (event.source !is ServerConnection) return
        event.result = PluginMessageEvent.ForwardResult.handled()

        try {
            val input = ByteStreams.newDataInput(event.data)
            when (input.readUTF()) {
                "WHITELISTED" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val targetMain = input.readUTF()
                    val pubUrl = runCatching { input.readUTF() }.getOrDefault("")
                    if (pubUrl.isNotBlank()) discoveredPublicUrl = pubUrl

                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    if (uuid != null) {
                        whitelistCache[uuid] = CachedWhitelist(true, System.currentTimeMillis())
                    }

                    val player = findOnlinePlayer(uuid, username) ?: return
                    whitelistCache[player.uniqueId] = CachedWhitelist(true, System.currentTimeMillis())
                    transferFromLimboToMain(player, targetMain.takeIf { it.isNotBlank() })
                }

                "UNWHITELISTED" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val targetLimbo = input.readUTF()
                    val pubUrl = runCatching { input.readUTF() }.getOrDefault("")
                    if (pubUrl.isNotBlank()) discoveredPublicUrl = pubUrl

                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    if (uuid != null) {
                        whitelistCache[uuid] = CachedWhitelist(false, System.currentTimeMillis())
                    }

                    val player = findOnlinePlayer(uuid, username) ?: return
                    whitelistCache[player.uniqueId] = CachedWhitelist(false, System.currentTimeMillis())
                    movePlayerToLimbo(player, targetLimbo.takeIf { it.isNotBlank() })
                }

                "WHITELIST_STATUS" -> {
                    val uuidStr = input.readUTF()
                    val username = input.readUTF()
                    val whitelisted = input.readBoolean()
                    val pubUrl = runCatching { input.readUTF() }.getOrDefault("")
                    if (pubUrl.isNotBlank()) discoveredPublicUrl = pubUrl

                    val uuid = runCatching { UUID.fromString(uuidStr) }.getOrNull()
                    if (uuid != null) {
                        whitelistCache[uuid] = CachedWhitelist(whitelisted, System.currentTimeMillis())
                    }
                    if (whitelisted) {
                        val player = findOnlinePlayer(uuid, username) ?: return
                        transferFromLimboToMain(player)
                    }
                }
            }
        } catch (t: Throwable) {
            logger.warn("Failed to process sponsys:velocity plugin message: ${t.message}")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Limbo Monitoring & Automatic Transfer to Main Server
    // ------------------------------------------------------------------------------------------

    private fun checkLimboPlayersAndTransfer() {
        val limbo = resolveLimboServer() ?: return
        val playersInLimbo = limbo.playersConnected
        if (playersInLimbo.isEmpty()) return

        for (player in playersInLimbo) {
            if (hasBypassPermission(player)) {
                if (limboPlayers.containsKey(player.uniqueId)) {
                    transferFromLimboToMain(player)
                }
                continue
            }

            // Ensure any unwhitelisted player currently in Limbo is tracked
            val whitelisted = isWhitelisted(player.uniqueId, player.username, bypassCache = true)
            if (whitelisted) {
                if (limboPlayers.containsKey(player.uniqueId) || config.autoForwardFromLimbo) {
                    transferFromLimboToMain(player)
                }
            } else {
                if (limboPlayers.putIfAbsent(player.uniqueId, System.currentTimeMillis()) == null) {
                    sendLimboWelcome(player)
                }
            }
        }
    }

    private fun tickLimboNotifications() {
        val limbo = resolveLimboServer() ?: return
        val now = System.currentTimeMillis()

        for (player in limbo.playersConnected) {
            val enteredAt = limboPlayers[player.uniqueId] ?: continue

            if (config.limboActionbar.isNotBlank()) {
                player.sendActionBar(formatMessage(config.limboActionbar, player.username))
            }

            val remInterval = config.reminderIntervalSeconds
            if (remInterval > 0) {
                val elapsedSeconds = ((now - enteredAt) / 1000L).coerceAtLeast(0L)
                if (elapsedSeconds > 0 && elapsedSeconds % remInterval == 0L) {
                    if (config.limboReminderMessage.isNotBlank()) {
                        player.sendMessage(formatMessage(config.limboReminderMessage, player.username))
                    }
                    showLimboTitle(player)
                }
            }
        }
    }

    private fun sendLimboWelcome(player: Player) {
        if (config.limboWelcomeMessage.isNotBlank()) {
            player.sendMessage(formatMessage(config.limboWelcomeMessage, player.username))
        }
        showLimboTitle(player)
        if (config.limboActionbar.isNotBlank()) {
            player.sendActionBar(formatMessage(config.limboActionbar, player.username))
        }
        if (geyserHook.shouldShowLimboForm(player)) {
            val uuid = player.uniqueId
            // Delay slightly so the Bedrock client finishes loading into the Limbo dimension before showing the form.
            proxy.scheduler.buildTask(this, Runnable {
                val online = proxy.getPlayer(uuid).orElse(null) ?: return@Runnable
                if (!online.isActive || !limboPlayers.containsKey(uuid)) return@Runnable
                showBedrockLimboForm(online, statusNote = null)
            }).delay(1L, TimeUnit.SECONDS).schedule()
        }
    }

    private fun showBedrockLimboForm(player: Player, statusNote: String?) {
        val mainName = resolveMainServer()?.serverInfo?.name ?: config.mainServer
        val url = effectivePublicUrl()
        val uuid = player.uniqueId
        geyserHook.sendLimboForm(player, mainName, url, statusNote) {
            proxy.scheduler.buildTask(this, Runnable {
                val online = proxy.getPlayer(uuid).orElse(null) ?: return@Runnable
                if (!online.isActive) return@Runnable
                val whitelisted = isWhitelisted(online.uniqueId, online.username, bypassCache = true)
                if (whitelisted) {
                    transferFromLimboToMain(online)
                } else {
                    showBedrockLimboForm(
                        online,
                        statusNote = "§cNot whitelisted yet! §7Please finish registering on the website and tap again."
                    )
                }
            }).schedule()
        }
    }

    private fun showLimboTitle(player: Player) {
        if (config.limboTitle.isBlank() && config.limboSubtitle.isBlank()) return
        val title = formatMessage(config.limboTitle, player.username)
        val subtitle = formatMessage(config.limboSubtitle, player.username)
        val times = Title.Times.times(
            Duration.ofMillis(250),
            Duration.ofSeconds(4),
            Duration.ofMillis(500)
        )
        player.showTitle(Title.title(title, subtitle, times))
    }

    fun transferFromLimboToMain(player: Player, overrideMainName: String? = null) {
        val current = player.currentServer.orElse(null)?.server
        if (current != null && !isLimboServer(current)) {
            limboPlayers.remove(player.uniqueId)
            return
        }

        val now = System.currentTimeMillis()
        val lastAttempt = transferringPlayers[player.uniqueId]
        if (lastAttempt != null && now - lastAttempt < TRANSFER_COOLDOWN_MS) {
            return
        }
        transferringPlayers[player.uniqueId] = now

        val main = (overrideMainName?.let { findServer(it) }) ?: resolveMainServer()
        if (main == null) {
            logger.warn("Cannot transfer whitelisted player ${player.username} out of Limbo: main server '${config.mainServer}' not found in velocity.toml!")
            return
        }

        limboPlayers.remove(player.uniqueId)

        if (config.whitelistedTransferMessage.isNotBlank()) {
            player.sendMessage(formatMessage(config.whitelistedTransferMessage, player.username, main.serverInfo.name))
        }
        if (config.whitelistedTitle.isNotBlank() || config.whitelistedSubtitle.isNotBlank()) {
            val title = formatMessage(config.whitelistedTitle, player.username, main.serverInfo.name)
            val subtitle = formatMessage(config.whitelistedSubtitle, player.username, main.serverInfo.name)
            val times = Title.Times.times(Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofMillis(500))
            player.showTitle(Title.title(title, subtitle, times))
        }

        logger.info("Player ${player.username} is now whitelisted! Transferring from Limbo to '${main.serverInfo.name}'...")
        player.createConnectionRequest(main).connect().whenComplete { result, ex ->
            if (ex != null || result == null || !result.isSuccessful) {
                val reason = ex?.message ?: result?.status?.name ?: "unknown"
                logger.warn("Failed to connect whitelisted player ${player.username} to '${main.serverInfo.name}': $reason")
                // Put back in limboPlayers so the next poll retries automatically
                if (player.currentServer.orElse(null)?.server?.let { isLimboServer(it) } == true) {
                    limboPlayers[player.uniqueId] = System.currentTimeMillis()
                }
            }
        }
    }

    fun movePlayerToLimbo(player: Player, overrideLimboName: String? = null) {
        val limbo = (overrideLimboName?.let { findServer(it) }) ?: resolveLimboServer() ?: return
        val current = player.currentServer.orElse(null)?.server
        limboPlayers[player.uniqueId] = System.currentTimeMillis()

        if (current != null && isLimboServer(current)) {
            sendLimboWelcome(player)
            return
        }

        if (config.removedToLimboMessage.isNotBlank()) {
            player.sendMessage(formatMessage(config.removedToLimboMessage, player.username))
        }
        player.createConnectionRequest(limbo).fireAndForget()
    }

    // ------------------------------------------------------------------------------------------
    // API Validation & Whitelist Checking (API & Database)
    // ------------------------------------------------------------------------------------------

    private fun validateApiUrlSyntax(rawUrl: String): URI? {
        if (rawUrl.isBlank()) return null
        return try {
            val uri = URI.create(rawUrl)
            val scheme = uri.scheme?.lowercase()
            if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) uri else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun verifyApiOnStartupAsync() {
        if (!config.enabled || config.shouldRunWebServerOnVelocity || config.checkMode == "DATABASE" || config.checkMode == "DB") return
        val parsedUri = validateApiUrlSyntax(config.apiUrl)
        if (parsedUri == null) {
            apiConnected = false
            lastApiError = "Invalid URL format (${config.apiUrl})"
            logger.error("Invalid velocity.api-url '${config.apiUrl}' in config.yml! Must be a valid http:// or https:// URL (e.g. http://127.0.0.1:8080).")
            return
        }

        proxy.scheduler.buildTask(this, Runnable {
            verifyApiConnection(isStartup = true)
        }).schedule()
    }

    /**
     * Tests the connection to `{apiUrl}/api/whitelist` and logs whether the API is valid and connected.
     */
    fun verifyApiConnection(isStartup: Boolean): Boolean {
        val baseUrl = config.apiUrl.trim()
        val parsedUri = validateApiUrlSyntax(baseUrl)
        if (parsedUri == null) {
            apiConnected = false
            lastApiError = "Invalid URL format"
            if (isStartup) {
                logger.error("Invalid velocity.api-url '$baseUrl'! Must start with http:// or https:// and include a host.")
            }
            return false
        }

        return try {
            val endpoint = URI.create("$baseUrl/api/whitelist")
            val builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(3))
                .header("Accept", "application/json")
            if (config.apiToken.isNotBlank()) {
                builder.header("Authorization", "Bearer ${config.apiToken}")
                builder.header("X-Sponsys-Token", config.apiToken)
            }
            val request = builder.GET().build()

            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                val err = if (config.apiToken.isBlank()) {
                    "HTTP ${response.statusCode()} (velocity.api-token is not set in Velocity config.yml!)"
                } else {
                    "HTTP ${response.statusCode()} (velocity.api-token does not match Paper server or IP is not allowed)"
                }
                if (isStartup || apiConnected) {
                    logger.error(
                        "SponSys Web API authentication failed at '$baseUrl': $err. " +
                                "Copy 'velocity.api-token' from your main Paper server's plugins/sponsys/config.yml into Velocity's plugins/sponsys/config.yml!"
                    )
                }
                apiConnected = false
                lastApiError = err
                return false
            }
            if (response.statusCode() != 200) {
                val err = "HTTP ${response.statusCode()}"
                if (isStartup || apiConnected) {
                    logger.warn("SponSys Web API at '$baseUrl' returned $err. Check that web.enabled=true and web.port matches on your main server.")
                }
                apiConnected = false
                lastApiError = err
                return false
            }

            val json = JsonParser.parseString(response.body()).asJsonObject
            if (!json.has("whitelistEnabled")) {
                val err = "Unexpected JSON response (not a SponSys server)"
                if (isStartup || apiConnected) {
                    logger.warn("URL '$baseUrl' responded, but is not a valid SponSys Web API ($err).")
                }
                apiConnected = false
                lastApiError = err
                return false
            }

            val whitelistEnabled = json.get("whitelistEnabled")?.takeIf { !it.isJsonNull }?.asBoolean ?: true
            val count = json.get("whitelistedCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val pubUrl = json.get("publicUrl")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            if (pubUrl.isNotBlank()) {
                discoveredPublicUrl = pubUrl
            }

            val wasConnected = apiConnected
            apiConnected = true
            lastApiError = null

            if (isStartup || !wasConnected) {
                logger.info(
                    "Successfully connected to SponSys Web API at $baseUrl! " +
                            "(Whitelist: ${if (whitelistEnabled) "ENABLED" else "DISABLED"}, " +
                            "Whitelisted Players: $count, Public URL: ${effectivePublicUrl()})"
                )
            }
            true
        } catch (t: Throwable) {
            val reason = "${t.javaClass.simpleName}: ${t.message ?: "Connection refused"}"
            if (isStartup) {
                logger.warn(
                    "Could not connect to SponSys Web API at '$baseUrl' ($reason). " +
                            "If your main Paper server is still starting up, Velocity will automatically connect once it is online."
                )
            } else if (apiConnected) {
                logger.warn("Lost connection to SponSys Web API at '$baseUrl' ($reason). Will retry automatically...")
            }
            apiConnected = false
            lastApiError = reason
            false
        }
    }

    fun isWhitelisted(uuid: UUID, username: String, bypassCache: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            val cached = whitelistCache[uuid]
            if (cached != null && now - cached.timestamp < CACHE_TTL_MS) {
                return cached.whitelisted
            }
        }

        val result: Boolean = if (config.shouldRunWebServerOnVelocity) {
            if (!config.whitelistEnabled) {
                true
            } else {
                checkViaDatabase(uuid, username) ?: false
            }
        } else {
            when (config.checkMode) {
                "DATABASE", "DB" -> checkViaDatabase(uuid, username) ?: checkViaApi(uuid, username) ?: false
                else -> checkViaApi(uuid, username) ?: checkViaDatabase(uuid, username) ?: false
            }
        }

        whitelistCache[uuid] = CachedWhitelist(result, now)
        return result
    }

    private fun checkViaApi(uuid: UUID, username: String): Boolean? {
        val baseUrl = config.apiUrl.takeIf { it.isNotBlank() } ?: return null
        if (validateApiUrlSyntax(baseUrl) == null) return null
        return try {
            val encodedUuid = URLEncoder.encode(uuid.toString(), StandardCharsets.UTF_8)
            val encodedName = URLEncoder.encode(username, StandardCharsets.UTF_8)
            val uri = URI.create("$baseUrl/api/whitelist/$encodedUuid?name=$encodedName")
            val builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(2))
                .header("Accept", "application/json")
            if (config.apiToken.isNotBlank()) {
                builder.header("Authorization", "Bearer ${config.apiToken}")
                builder.header("X-Sponsys-Token", config.apiToken)
            }
            val request = builder.GET().build()

            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                apiConnected = false
                lastApiError = "HTTP ${response.statusCode()} Unauthorized (check velocity.api-token)"
                return null
            }
            if (response.statusCode() != 200) {
                apiConnected = false
                lastApiError = "HTTP ${response.statusCode()}"
                return null
            }

            val json = JsonParser.parseString(response.body()).asJsonObject
            val pubUrl = json.get("publicUrl")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            if (pubUrl.isNotBlank()) {
                discoveredPublicUrl = pubUrl
            }
            if (!apiConnected) {
                apiConnected = true
                lastApiError = null
                logger.info("Connected to SponSys Web API at $baseUrl!")
            }
            val whitelistEnabled = json.get("whitelistEnabled")?.takeIf { !it.isJsonNull }?.asBoolean ?: true
            if (!whitelistEnabled) return true

            json.get("whitelisted")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        } catch (t: Throwable) {
            if (apiConnected) {
                logger.warn("Lost connection to SponSys Web API at '$baseUrl' (${t.javaClass.simpleName}: ${t.message}).")
            }
            apiConnected = false
            lastApiError = t.message ?: t.javaClass.simpleName
            null
        }
    }

    private fun checkViaDatabase(uuid: UUID, username: String): Boolean? {
        val managedDb = db
        if (managedDb != null && managedDb.isConnected) {
            return runCatching {
                managedDb.isWhitelisted(uuid, username, geyserHook.candidateNames(username))
            }.getOrNull()
        }

        val isMysql = config.dbUrl.isNotBlank()
        val sqliteFile = if (!isMysql) resolveSqliteFile() ?: return null else null
        val connector = DatabaseConnector(
            DatabaseConfig(
                dataFolder = dataDirectory.toFile(),
                sqliteFileOverride = sqliteFile,
                mysqlUrl = config.dbUrl,
                mysqlUsername = config.dbUsername,
                mysqlPassword = config.dbPassword,
                logInfo = {},
                logError = {}
            )
        )

        return try {
            val conn = connector.connect(if (isMysql) DatabaseMethod.MYSQL else DatabaseMethod.SQLITE) ?: return null
            conn.use { c ->
                val uuidStr = uuid.toString()
                val candidates = geyserHook.candidateNames(username)
                    .ifEmpty { listOf(username) }
                val placeholders = candidates.joinToString(", ") {
                    if (isMysql) "LOWER(?)" else "?"
                }
                val nameClause = if (isMysql) {
                    "LOWER(username) IN ($placeholders)"
                } else {
                    "username COLLATE NOCASE IN ($placeholders)"
                }

                c.prepareStatement("SELECT 1 FROM whitelist WHERE uuid = ? OR $nameClause LIMIT 1").use { ps ->
                    ps.setString(1, uuidStr)
                    candidates.forEachIndexed { idx, name -> ps.setString(idx + 2, name) }
                    ps.executeQuery().use { rs -> if (rs.next()) return true }
                }

                false
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveSqliteFile(): File? {
        val raw = config.sqliteFile.trim()
        if (raw.isEmpty()) return null
        val candidate = dataDirectory.resolve(raw).normalize().toFile()
        if (candidate.isFile) return candidate
        val direct = File(raw)
        if (direct.isFile) return direct
        return null
    }

    // ------------------------------------------------------------------------------------------
    // Server & Formatting Helpers
    // ------------------------------------------------------------------------------------------

    private fun hasBypassPermission(player: Player): Boolean =
        player.hasPermission("trustsponsor.whitelist.bypass") || player.hasPermission("trustsponsor.admin")

    private fun findOnlinePlayer(uuid: UUID?, username: String): Player? {
        if (uuid != null) {
            proxy.getPlayer(uuid).orElse(null)?.let { return it }
        }
        if (username.isNotBlank()) {
            proxy.getPlayer(username).orElse(null)?.let { return it }
            val candidates = geyserHook.candidateNames(username).mapTo(HashSet()) { it.lowercase() }
            proxy.allPlayers.firstOrNull { p ->
                p.username.lowercase() in candidates ||
                        geyserHook.getBedrockGamertag(p.uniqueId, p.username).lowercase() in candidates
            }?.let { return it }
        }
        return null
    }

    private fun findServer(name: String): RegisteredServer? {
        proxy.getServer(name).orElse(null)?.let { return it }
        return proxy.allServers.firstOrNull { it.serverInfo.name.equals(name, ignoreCase = true) }
    }

    fun resolveLimboServer(): RegisteredServer? = findServer(config.limboServer)

    fun resolveMainServer(): RegisteredServer? {
        findServer(config.mainServer)?.let { return it }
        if (config.autoDetectMainServer) {
            return proxy.allServers.firstOrNull { !isLimboServer(it) }
        }
        return null
    }

    private fun isLimboServer(server: RegisteredServer): Boolean =
        server.serverInfo.name.equals(config.limboServer, ignoreCase = true)

    private fun isProtectedServer(server: RegisteredServer): Boolean {
        if (isLimboServer(server)) return false
        val name = server.serverInfo.name
        if (name.equals(config.mainServer, ignoreCase = true)) return true
        if (config.protectedServers.any { it.equals(name, ignoreCase = true) }) return true
        val resolvedMain = resolveMainServer()
        return resolvedMain != null && resolvedMain.serverInfo.name.equals(name, ignoreCase = true)
    }

    internal fun findPlayerOnProxy(uuid: UUID?, username: String): Player? = findOnlinePlayer(uuid, username)

    internal fun effectivePublicUrlForWeb(): String {
        if (config.publicUrl.isNotBlank()) return config.publicUrl
        if (config.webPublicUrl.isNotBlank()) return config.webPublicUrl
        val host = config.webHost.takeIf { it != "0.0.0.0" } ?: "localhost"
        return "http://$host:${config.webPort}"
    }

    internal fun onWebWhitelistAdded(
        uuid: UUID,
        resolvedName: String,
        sponsorUuid: UUID?,
        syncNativeWhitelist: Boolean
    ) {
        val now = System.currentTimeMillis()
        whitelistCache[uuid] = CachedWhitelist(true, now)
        sendBackendSync("WEB_SYNC_WHITELIST_ADD") { out ->
            out.writeUTF(uuid.toString())
            out.writeUTF(resolvedName)
            out.writeUTF(sponsorUuid?.toString().orEmpty())
            out.writeBoolean(syncNativeWhitelist)
        }
        val online = findOnlinePlayer(uuid, resolvedName) ?: return
        whitelistCache[online.uniqueId] = CachedWhitelist(true, now)
        transferFromLimboToMain(online)
    }

    internal fun onWebWhitelistRemoved(uuid: UUID, username: String) {
        val now = System.currentTimeMillis()
        whitelistCache[uuid] = CachedWhitelist(false, now)
        sendBackendSync("WEB_SYNC_WHITELIST_REMOVE") { out ->
            out.writeUTF(uuid.toString())
            out.writeUTF(username)
        }
        val online = findOnlinePlayer(uuid, username) ?: return
        whitelistCache[online.uniqueId] = CachedWhitelist(false, now)
        if (resolveLimboServer() != null) {
            movePlayerToLimbo(online)
        } else {
            online.disconnect(mm.deserialize("<red>You have been removed from the whitelist.</red>"))
        }
    }

    internal fun syncBackendTrustChanged(
        uuids: List<UUID>,
        cmdKey: String = "",
        targetName: String = ""
    ): Boolean = sendBackendSync("WEB_SYNC_TRUST_CHANGED") { out ->
        out.writeInt(uuids.size)
        uuids.forEach { out.writeUTF(it.toString()) }
        out.writeUTF(cmdKey)
        out.writeUTF(targetName)
    }

    internal fun syncBackendEnforcePenalty(
        offenderUuid: UUID,
        severity: PenaltySeverity,
        reason: String,
        sponsorName: String?,
        sponsorUuid: UUID?,
        actor: String
    ): Boolean = sendBackendSync("WEB_SYNC_ENFORCE_PENALTY") { out ->
        out.writeUTF(offenderUuid.toString())
        out.writeUTF(severity.name)
        out.writeUTF(reason)
        out.writeUTF(sponsorName.orEmpty())
        out.writeUTF(sponsorUuid?.toString().orEmpty())
        out.writeUTF(actor)
    }

    private fun sendBackendSync(subChannelAction: String, writer: (ByteArrayDataOutput) -> Unit): Boolean {
        val backendServer = resolveMainServer()?.takeIf { it.playersConnected.isNotEmpty() }
            ?: proxy.allServers.firstOrNull { isProtectedServer(it) && it.playersConnected.isNotEmpty() }
            ?: return false

        return try {
            val out = ByteStreams.newDataOutput()
            out.writeUTF(subChannelAction)
            writer(out)
            backendServer.sendPluginMessage(CHANNEL, out.toByteArray())
        } catch (t: Throwable) {
            logger.warn("Failed to send $subChannelAction sync packet to '${backendServer.serverInfo.name}': ${t.message}")
            false
        }
    }

    private fun effectivePublicUrl(): String {
        if (config.shouldRunWebServerOnVelocity) return effectivePublicUrlForWeb()
        if (discoveredPublicUrl.isNotBlank()) return discoveredPublicUrl
        if (config.publicUrl.isNotBlank()) return config.publicUrl
        return config.apiUrl
    }

    private fun formatMessage(template: String, playerName: String, mainServerOverride: String? = null): Component {
        val mainName = mainServerOverride ?: resolveMainServer()?.serverInfo?.name ?: config.mainServer
        val limboName = resolveLimboServer()?.serverInfo?.name ?: config.limboServer
        val url = effectivePublicUrl()
        val withUrl = template.replace("<url>", url)
        return mm.deserialize(
            withUrl,
            Placeholder.unparsed("url", url),
            Placeholder.unparsed("player", playerName),
            Placeholder.unparsed("main_server", mainName),
            Placeholder.unparsed("limbo_server", limboName)
        )
    }

    // ------------------------------------------------------------------------------------------
    // Velocity Command (/sponsysvelocity | /vtrust)
    // ------------------------------------------------------------------------------------------

    private inner class VelocityAdminCommand : SimpleCommand {
        override fun hasPermission(invocation: SimpleCommand.Invocation): Boolean =
            invocation.source().hasPermission("trustsponsor.admin")

        override fun execute(invocation: SimpleCommand.Invocation) {
            val source = invocation.source()
            val args = invocation.arguments()

            if (args.isEmpty()) {
                sendStatus(source)
                return
            }

            when (args[0].lowercase()) {
                "reload" -> {
                    reload()
                    source.sendMessage(mm.deserialize("<green>[SponSys Velocity] Configuration reloaded!</green>"))
                }

                "status" -> sendStatus(source)

                "check" -> {
                    if (args.size < 2) {
                        source.sendMessage(mm.deserialize("<red>Usage: /vtrust check <player></red>"))
                        return
                    }
                    val targetName = args.drop(1).joinToString(" ")
                    val online = findOnlinePlayer(null, targetName)
                    proxy.scheduler.buildTask(this@SponsysVelocity, Runnable {
                        val (uuid, name) = if (online != null) {
                            online.uniqueId to online.username
                        } else if (geyserHook.isBedrockInput(targetName) && config.geyserXboxLookup) {
                            val (withoutTag, _) = BedrockUtil.stripPlatformTag(targetName)
                            val cleanGt = BedrockUtil.stripPrefix(withoutTag, geyserHook.usernamePrefix)
                            when (val xuidLookup = GeyserGlobalApi.lookupXuid(cleanGt)) {
                                is GeyserGlobalApi.XuidLookup.Found -> {
                                    BedrockUtil.floodgateUuidFromXuid(xuidLookup.xuid) to
                                            BedrockUtil.formatBedrockJavaUsername(
                                                xuidLookup.gamertag,
                                                geyserHook.usernamePrefix,
                                                geyserHook.replaceSpaces
                                            )
                                }
                                else -> UUID.nameUUIDFromBytes("OfflinePlayer:$targetName".toByteArray(StandardCharsets.UTF_8)) to targetName
                            }
                        } else {
                            UUID.nameUUIDFromBytes("OfflinePlayer:$targetName".toByteArray(StandardCharsets.UTF_8)) to targetName
                        }
                        val whitelisted = isWhitelisted(uuid, name, bypassCache = true)
                        val state = if (whitelisted) "<green>WHITELISTED</green>" else "<red>NOT WHITELISTED</red>"
                        source.sendMessage(mm.deserialize("<gold>[SponSys Velocity]</gold> <yellow>$name</yellow>: $state"))
                    }).schedule()
                }

                "sendmain" -> {
                    if (args.size < 2) {
                        source.sendMessage(mm.deserialize("<red>Usage: /vtrust sendmain <player></red>"))
                        return
                    }
                    val target = proxy.getPlayer(args[1]).orElse(null)
                    if (target == null) {
                        source.sendMessage(mm.deserialize("<red>Player '${args[1]}' is not online on Velocity.</red>"))
                        return
                    }
                    transferFromLimboToMain(target)
                    source.sendMessage(mm.deserialize("<green>Sent ${target.username} to the main server.</green>"))
                }

                "sendlimbo" -> {
                    if (args.size < 2) {
                        source.sendMessage(mm.deserialize("<red>Usage: /vtrust sendlimbo <player></red>"))
                        return
                    }
                    val target = proxy.getPlayer(args[1]).orElse(null)
                    if (target == null) {
                        source.sendMessage(mm.deserialize("<red>Player '${args[1]}' is not online on Velocity.</red>"))
                        return
                    }
                    movePlayerToLimbo(target)
                    source.sendMessage(mm.deserialize("<yellow>Moved ${target.username} to Limbo.</yellow>"))
                }

                "migrate", "migratedb" -> handleVelocityMigrate(source, args)

                else -> {
                    source.sendMessage(mm.deserialize("<gold><bold>SponSys Velocity Commands:</bold></gold>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust status</yellow> <gray>- View Velocity & Limbo status</gray>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust check <player></yellow> <gray>- Check if a player is whitelisted</gray>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust sendmain <player></yellow> <gray>- Move a player to the main server</gray>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust sendlimbo <player></yellow> <gray>- Move a player to Limbo</gray>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust migrate [overwrite]</yellow> <gray>- Migrate SQLite trustData.db to MySQL</gray>"))
                    source.sendMessage(mm.deserialize("<yellow>/vtrust reload</yellow> <gray>- Reload Velocity config.yml</gray>"))
                }
            }
        }

        private fun handleVelocityMigrate(source: com.velocitypowered.api.command.CommandSource, args: Array<String>) {
            val modeArg = args.getOrNull(1)?.lowercase()
            val overwrite = when (modeArg) {
                null, "merge", "upsert" -> false
                "overwrite", "--overwrite", "replace" -> true
                else -> {
                    source.sendMessage(mm.deserialize("<red>Usage: /vtrust migrate [overwrite]</red>"))
                    return
                }
            }

            config.load()
            val mysqlUrl = config.dbUrl.trim()
            if (mysqlUrl.isBlank()) {
                source.sendMessage(mm.deserialize("<red><bold>[SponSys Velocity]</bold> MySQL is not configured in Velocity's <yellow>plugins/sponsys/config.yml</yellow>!</red>"))
                source.sendMessage(mm.deserialize("<gray>1. Set <aqua>settings.database.url</aqua> (or <aqua>velocity.database.url</aqua>), <aqua>username</aqua>, and <aqua>password</aqua>.</gray>"))
                source.sendMessage(mm.deserialize("<gray>2. Run <yellow>/vtrust migrate</yellow> (or <yellow>/vtrust migrate overwrite</yellow>).</gray>"))
                return
            }

            val sqliteFile = resolveVelocitySqliteFile(requireWritable = false)
                ?: dataDirectory.resolve("trustData.db").toFile().takeIf { it.isFile }
            if (sqliteFile == null || !sqliteFile.isFile) {
                source.sendMessage(
                    mm.deserialize(
                        "<red><bold>[SponSys Velocity]</bold> SQLite file not found! Checked <yellow>${config.sqliteFile}</yellow> and <yellow>${dataDirectory.resolve("trustData.db").toAbsolutePath()}</yellow>.</red>"
                    )
                )
                return
            }

            if (!migrationInProgress.compareAndSet(false, true)) {
                source.sendMessage(mm.deserialize("<yellow>A database migration is already in progress. Please wait...</yellow>"))
                return
            }

            val actor = (source as? Player)?.username ?: "VELOCITY_CONSOLE"
            val modeLabel = if (overwrite) "OVERWRITE" else "MERGE / UPSERT"
            source.sendMessage(mm.deserialize("<gold><bold>[SponSys Velocity]</bold></gold> <yellow>Starting SQLite -> MySQL migration <gray>[$modeLabel]</gray> from <aqua>${sqliteFile.absolutePath}</aqua>...</yellow>"))

            proxy.scheduler.buildTask(this@SponsysVelocity, Runnable {
                val result = try {
                    db?.checkpointSqliteIfActive()
                    DatabaseMigrator.migrateSqliteToMysql(
                        sqliteFile = sqliteFile,
                        mysqlUrl = mysqlUrl,
                        mysqlUsername = config.dbUsername,
                        mysqlPassword = config.dbPassword,
                        actor = actor,
                        overwrite = overwrite,
                        logInfo = { logger.info(it) },
                        logError = { logger.error(it) }
                    )
                } finally {
                    migrationInProgress.set(false)
                }

                when (result) {
                    is MigrationResult.Success -> {
                        reload()
                        source.sendMessage(
                            mm.deserialize(
                                "<gold><bold>[SponSys Velocity]</bold></gold> <green>SQLite -> MySQL migration completed in <aqua>${result.durationMs}ms</aqua>! <gray>(${result.totalRows} total rows)</gray></green>"
                            )
                        )
                        source.sendMessage(
                            mm.deserialize(
                                "<gray>Migrated: <aqua>${result.profiles}</aqua> profiles, " +
                                        "<aqua>${result.sponsorships}</aqua> sponsorships, " +
                                        "<aqua>${result.whitelistEntries}</aqua> whitelist entries, " +
                                        "<aqua>${result.referralCodes}</aqua> referral codes, " +
                                        "<aqua>${result.pendingReferrals}</aqua> web referrals, " +
                                        "<aqua>${result.auditLogs}</aqua> audit logs.</gray>"
                            )
                        )
                    }

                    is MigrationResult.Failure -> {
                        source.sendMessage(mm.deserialize("<red><bold>[SponSys Velocity]</bold> Migration failed: ${result.reason}</red>"))
                    }
                }
            }).schedule()
        }

        private fun sendStatus(source: com.velocitypowered.api.command.CommandSource) {
            proxy.scheduler.buildTask(this@SponsysVelocity, Runnable {
                val hostingWebLocally = config.shouldRunWebServerOnVelocity
                if (!hostingWebLocally && config.checkMode != "DATABASE" && config.checkMode != "DB") {
                    verifyApiConnection(isStartup = false)
                }
                val main = resolveMainServer()?.serverInfo?.name ?: "<red>NOT FOUND (${config.mainServer})</red>"
                val limbo = resolveLimboServer()?.serverInfo?.name ?: "<red>NOT FOUND (${config.limboServer})</red>"
                val waitingCount = limboPlayers.size
                val webServerState = when {
                    !config.webEnabled -> "<red>DISABLED</red>"
                    hostingWebLocally && web?.isRunning == true ->
                        "<green><bold>RUNNING ON VELOCITY</bold></green> <dark_gray>(http://${config.webHost}:${config.webPort})</dark_gray>"
                    hostingWebLocally ->
                        "<red><bold>FAILED TO START ON VELOCITY</bold></red> <dark_gray>(${config.webHost}:${config.webPort})</dark_gray>"
                    else ->
                        "<yellow>HOSTED ON ${config.webHostOn}</yellow>"
                }
                val apiState = when {
                    hostingWebLocally -> if (db?.isConnected == true) {
                        "<green><bold>LOCAL DB CONNECTED</bold></green>"
                    } else {
                        "<red><bold>LOCAL DB ERROR</bold></red>"
                    }
                    apiConnected -> "<green><bold>CONNECTED</bold></green>"
                    else -> "<red><bold>DISCONNECTED</bold> (${lastApiError ?: "Unreachable"})</red>"
                }
                source.sendMessage(mm.deserialize("<gold><bold>SponSys Velocity Status:</bold></gold>"))
                source.sendMessage(mm.deserialize("<gray>Enabled:</gray> " + if (config.enabled) "<green>YES</green>" else "<red>NO</red>"))
                source.sendMessage(mm.deserialize("<gray>Main Server:</gray> <aqua>$main</aqua>"))
                source.sendMessage(mm.deserialize("<gray>Limbo Server:</gray> <aqua>$limbo</aqua>"))
                source.sendMessage(mm.deserialize("<gray>Web Server:</gray> $webServerState"))
                source.sendMessage(mm.deserialize("<gray>Check Mode:</gray> <yellow>${effectiveCheckModeLabel()}</yellow>" + if (!hostingWebLocally) " <dark_gray>(${config.apiUrl})</dark_gray>" else ""))
                source.sendMessage(mm.deserialize("<gray>Data / API Source:</gray> $apiState"))
                source.sendMessage(mm.deserialize("<gray>Public URL:</gray> <aqua>${effectivePublicUrl()}</aqua>"))
                val geyserState = when {
                    !geyserHook.isEnabled -> "<red>DISABLED</red>"
                    geyserHook.isFloodgateHooked && geyserHook.isGeyserHooked -> "<green>Geyser + Floodgate</green> <dark_gray>(prefix='${geyserHook.usernamePrefix}')</dark_gray>"
                    geyserHook.isFloodgateHooked -> "<green>Floodgate</green> <dark_gray>(prefix='${geyserHook.usernamePrefix}')</dark_gray>"
                    geyserHook.isGeyserHooked -> "<green>Geyser</green> <dark_gray>(prefix='${geyserHook.usernamePrefix}')</dark_gray>"
                    else -> "<yellow>Prefix/API Mode</yellow> <dark_gray>(prefix='${geyserHook.usernamePrefix}')</dark_gray>"
                }
                source.sendMessage(mm.deserialize("<gray>GeyserMC / Bedrock:</gray> $geyserState"))
                source.sendMessage(mm.deserialize("<gray>Players Waiting in Limbo:</gray> <yellow>$waitingCount</yellow>"))
            }).schedule()
        }

        override fun suggest(invocation: SimpleCommand.Invocation): List<String> {
            val args = invocation.arguments()
            return when (args.size) {
                0, 1 -> {
                    val prefix = args.firstOrNull().orEmpty()
                    listOf("status", "check", "sendmain", "sendlimbo", "migrate", "reload")
                        .filter { it.startsWith(prefix, ignoreCase = true) }
                }
                2 -> {
                    when (args[0].lowercase()) {
                        "check", "sendmain", "sendlimbo" -> proxy.allPlayers.map { it.username }
                            .filter { it.startsWith(args[1], ignoreCase = true) }
                        "migrate", "migratedb" -> listOf("overwrite")
                            .filter { it.startsWith(args[1], ignoreCase = true) }
                        else -> emptyList()
                    }
                }
                else -> emptyList()
            }
        }
    }
}
