package me.gergerapex1.sponsys.web

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import io.javalin.Javalin
import io.javalin.http.Context
import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.service.ActionResult
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.service.TrustService
import org.bukkit.Bukkit
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Embedded Javalin (Jetty) web server: serves the single-page UI and the REST API.
 *
 * Threading model:
 *  - Jetty worker threads handle requests; read-only endpoints query the (synchronized) DB directly.
 *  - Anything that mutates game state (vouch, ban, messages, console commands) is executed on the main
 *    server thread through [runOnMainThread] so the Bukkit API is never touched asynchronously.
 */
class WebServerManager(
    private val plugin: Sponsys,
    private val db: DatabaseManager,
    private val service: TrustService
) {
    private var app: Javalin? = null
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
    private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private val registerLimiter = RateLimiter(maxHits = 5, windowMillis = 10 * 60_000L)
    private val lookupLimiter = RateLimiter(maxHits = 60, windowMillis = 60_000L)
    private val publicReadLimiter = RateLimiter(maxHits = 120, windowMillis = 60_000L)
    private val adminFailLimiter = RateLimiter(maxHits = 10, windowMillis = 10 * 60_000L)

    /** Captured on the main thread at startup so request threads never call into Bukkit for it. */
    @Volatile private var serverOnlineMode: Boolean = true

    private val config get() = plugin.config

    // ------------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------------

    fun start() {
        if (!config.getBoolean("web.enabled", true)) {
            plugin.logger.info("Web server disabled in config.yml (web.enabled=false).")
            return
        }
        serverOnlineMode = Bukkit.getOnlineMode()
        val host = config.getString("web.host", "0.0.0.0") ?: "0.0.0.0"
        val port = config.getInt("web.port", 8080)

        // Jetty binds a socket and spins up threads - do it off the main thread so startup never stalls.
        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            val thread = Thread.currentThread()
            val previous = thread.contextClassLoader
            // Jetty/Javalin use the context class loader for ServiceLoader lookups; point it at our shaded copy.
            thread.contextClassLoader = plugin.javaClass.classLoader
            try {
                val server = Javalin.create { cfg ->
                    cfg.showJavalinBanner = false
                    cfg.http.maxRequestSize = 64 * 1024L
                    cfg.router.ignoreTrailingSlashes = true
                }
                registerRoutes(server)
                server.start(host, port)
                app = server
                plugin.logger.info("Web dashboard listening on http://$host:$port")
            } catch (e: Exception) {
                plugin.logger.severe("Failed to start web server on $host:$port - ${e.message}")
            } finally {
                thread.contextClassLoader = previous
            }
        })
    }

    fun stop() {
        val server = app ?: return
        app = null
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = plugin.javaClass.classLoader
        try {
            server.stop()
            plugin.logger.info("Web server stopped.")
        } catch (e: Exception) {
            plugin.logger.warning("Error while stopping web server: ${e.message}")
        } finally {
            thread.contextClassLoader = previous
        }
    }

    // ------------------------------------------------------------------------------------------
    // Routes
    // ------------------------------------------------------------------------------------------

    private fun registerRoutes(server: Javalin) {
        server.before { ctx ->
            ctx.header("X-Content-Type-Options", "nosniff")
            ctx.header("Referrer-Policy", "no-referrer")
            ctx.header("X-Frame-Options", "DENY")
            ctx.header("X-XSS-Protection", "0")
            ctx.header("Permissions-Policy", "geolocation=(), microphone=(), camera=()")
            ctx.header("Cross-Origin-Opener-Policy", "same-origin")
            ctx.header("Cross-Origin-Resource-Policy", "same-origin")
            if (ctx.path().startsWith("/api/")) ctx.header("Cache-Control", "no-store")
        }

        server.exception(JsonSyntaxException::class.java) { _, ctx -> ctx.sendError(400, "Malformed JSON body.") }
        server.exception(Exception::class.java) { e, ctx ->
            plugin.logger.warning("Web request ${ctx.method()} ${ctx.path()} failed: ${e.message}")
            ctx.sendError(500, "Internal server error.")
        }
        server.error(404) { ctx ->
            if (ctx.path().startsWith("/api/")) {
                ctx.sendError(404, "Endpoint not found.")
            } else if (ctx.method().name == "GET") {
                // SPA fallback: serve index.html for frontend routes like /whitelist, /register, etc.
                ctx.html(loadIndexHtml())
            }
        }

        // Static UI
        server.get("/") { ctx -> ctx.html(loadIndexHtml()) }
        server.get("/index.html") { ctx -> ctx.html(loadIndexHtml()) }
        server.get("/whitelist") { ctx -> ctx.html(loadIndexHtml()) }
        server.get("/register") { ctx -> ctx.html(loadIndexHtml()) }
        server.get("/players") { ctx -> ctx.html(loadIndexHtml()) }
        server.get("/admin") { ctx -> ctx.html(loadIndexHtml()) }

        // Public API (rate-limited)
        server.get("/api") { ctx -> if (requirePublicRateLimit(ctx)) handleApiRoot(ctx) }
        server.get("/api/") { ctx -> if (requirePublicRateLimit(ctx)) handleApiRoot(ctx) }
        server.get("/api/config") { ctx -> if (requirePublicRateLimit(ctx)) handleConfig(ctx) }
        server.get("/api/players") { ctx -> if (requirePublicRateLimit(ctx)) handlePlayers(ctx) }
        server.get("/api/tree") { ctx -> if (requirePublicRateLimit(ctx)) handleTree(ctx) }
        server.get("/api/referral/{code}") { ctx -> handleReferralLookup(ctx) }
        server.get("/api/register") { ctx -> ctx.redirect("/#register") }
        server.post("/api/register") { ctx -> handleRegister(ctx) }
        server.post("/api/whitelist") { ctx -> handleRegister(ctx) }

        // Secured Velocity & Whitelist Verification API (requires velocity.api-token or web.admin-token)
        server.get("/api/whitelist") { ctx -> if (requireVelocityOrAdmin(ctx)) handleWhitelistInfo(ctx) }
        server.get("/api/whitelist/{target}") { ctx -> if (requireVelocityOrAdmin(ctx)) handleWhitelistCheck(ctx) }
        server.get("/api/velocity/status") { ctx -> if (requireVelocityOrAdmin(ctx)) handleWhitelistInfo(ctx) }
        server.get("/api/velocity/check/{target}") { ctx -> if (requireVelocityOrAdmin(ctx)) handleWhitelistCheck(ctx) }

        // Admin API
        server.get("/api/admin/verify") { ctx -> if (requireAdmin(ctx)) ctx.sendJson(mapOf("ok" to true)) }
        server.get("/api/admin/overview") { ctx -> if (requireAdmin(ctx)) handleAdminOverview(ctx) }
        server.post("/api/admin/action") { ctx -> if (requireAdmin(ctx)) handleAdminAction(ctx) }
    }

    /**
     * Serves plugins/sponsys/web/index.html if present (so owners can customise it), otherwise the bundled copy.
     */
    private fun loadIndexHtml(): String {
        val override = File(plugin.dataFolder, "web/index.html")
        if (override.isFile) return override.readText(StandardCharsets.UTF_8)
        return plugin.javaClass.getResourceAsStream("/web/index.html")?.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            ?: "<h1>index.html missing from plugin jar</h1>"
    }

    // ------------------------------------------------------------------------------------------
    // Public handlers
    // ------------------------------------------------------------------------------------------

    private fun handleApiRoot(ctx: Context) {
        ctx.sendJson(
            mapOf(
                "name" to "TrustSponsor Web API",
                "endpoints" to listOf(
                    "/api/config",
                    "/api/players",
                    "/api/tree",
                    "/api/whitelist",
                    "/api/whitelist/{target}",
                    "/api/referral/{code}",
                    "/api/register (POST)",
                    "/api/whitelist (POST)",
                    "/api/admin/verify",
                    "/api/admin/overview",
                    "/api/admin/action (POST)"
                )
            )
        )
    }

    private fun handleWhitelistInfo(ctx: Context) {
        ctx.sendJson(
            mapOf(
                "whitelistEnabled" to config.getBoolean("whitelist.enabled", true),
                "requireReferral" to config.getBoolean("whitelist.require-referral", false),
                "whitelistedCount" to db.getWhitelistCount(),
                "publicUrl" to plugin.velocityHook.getPublicUrl(),
                "mainServer" to plugin.velocityHook.mainServer,
                "limboServer" to plugin.velocityHook.limboServer,
                "endpoints" to mapOf(
                    "register" to "POST /api/register (or POST /api/whitelist)",
                    "check" to "GET /api/whitelist/{usernameOrUuid}"
                )
            )
        )
    }

    private fun handleWhitelistCheck(ctx: Context) {
        val target = ctx.pathParam("target").trim()
        val nameParam = ctx.queryParam("name")?.trim()?.takeIf { it.isNotEmpty() } ?: target
        val uuid = runCatching { UUID.fromString(target) }.getOrNull()
        val whitelistEnabled = config.getBoolean("whitelist.enabled", true)
        val isOp = uuid != null && runCatching { Bukkit.getOfflinePlayer(uuid).isOp }.getOrDefault(false)
        val isWhitelisted = !whitelistEnabled || isOp || db.isWhitelisted(uuid, nameParam)
        ctx.sendJson(
            mapOf(
                "target" to target,
                "username" to nameParam,
                "whitelisted" to isWhitelisted,
                "whitelistEnabled" to whitelistEnabled,
                "publicUrl" to plugin.velocityHook.getPublicUrl(),
                "mainServer" to plugin.velocityHook.mainServer,
                "limboServer" to plugin.velocityHook.limboServer
            )
        )
    }

    private fun handleConfig(ctx: Context) {
        ctx.sendJson(
            mapOf(
                "serverName" to config.getString("web.server-name", "Minecraft Server"),
                "serverAddress" to config.getString("web.server-address", ""),
                "memberThreshold" to service.memberThreshold,
                "sponsorThreshold" to service.sponsorThreshold,
                "graduationMinutes" to service.graduationMinutes,
                "referralExpiryDays" to service.referralExpiryDays,
                "whitelistEnabled" to config.getBoolean("whitelist.enabled", true),
                "requireReferral" to config.getBoolean("whitelist.require-referral", false)
            )
        )
    }

    private fun handlePlayers(ctx: Context) {
        val online = plugin.onlinePlayers
        val graduation = service.graduationMinutes
        val players = db.getAllPlayerOverviews().map { o ->
            val p = o.profile
            linkedMapOf(
                "uuid" to p.uuid.toString(),
                "username" to p.username,
                "trustScore" to p.trustScore,
                "tier" to service.tierOf(p.trustScore),
                "usedSlots" to p.usedSlots,
                "maxSlots" to p.maxSlots,
                "playtimeMinutes" to p.playtimeMinutes,
                "graduationRequired" to graduation,
                "sponsorUuid" to o.sponsorUuid?.toString(),
                "sponsorName" to o.sponsorName,
                "sponsorshipStatus" to o.sponsorshipStatus,
                "sponseeCount" to o.sponseeCount,
                "online" to (p.uuid in online)
            )
        }
        ctx.sendJson(mapOf("players" to players, "count" to players.size))
    }

    private fun handleTree(ctx: Context) {
        val includeAll = ctx.queryParam("all")?.toBoolean() ?: false
        val online = plugin.onlinePlayers
        val players = db.getAllPlayerOverviews()
        val sponsorships = db.getAllSponsorships()

        val involved = HashSet<UUID>()
        sponsorships.forEach { involved += it.sponsorUuid; involved += it.sponseeUuid }

        val nodes = players
            .filter { includeAll || it.profile.uuid in involved }
            .map { o ->
                linkedMapOf(
                    "id" to o.profile.uuid.toString(),
                    "username" to o.profile.username,
                    "trustScore" to o.profile.trustScore,
                    "tier" to service.tierOf(o.profile.trustScore),
                    // Node colour = how this player entered the tree; ROOT = has no sponsor.
                    "status" to (o.sponsorshipStatus ?: "ROOT"),
                    "online" to (o.profile.uuid in online)
                )
            }
        val nodeIds = nodes.mapTo(HashSet()) { it["id"] as String }
        val edges = sponsorships
            .filter { it.sponsorUuid.toString() in nodeIds && it.sponseeUuid.toString() in nodeIds }
            .map { s ->
                linkedMapOf(
                    "id" to "e${s.id}",
                    "source" to s.sponsorUuid.toString(),
                    "target" to s.sponseeUuid.toString(),
                    "status" to s.status,
                    "createdAt" to s.createdAt
                )
            }
        ctx.sendJson(mapOf("nodes" to nodes, "edges" to edges))
    }

    /** Live feedback for the registration form: who owns this code / username and can they sponsor? */
    private fun handleReferralLookup(ctx: Context) {
        if (!lookupLimiter.tryAcquire(clientIp(ctx))) return ctx.sendError(429, "Too many requests, slow down.")
        val raw = ctx.pathParam("code").trim()
        val sponsor = resolveReferrer(raw) ?: return ctx.sendJson(
            mapOf("valid" to false, "message" to "No player found with that referral code or username.")
        )
        val available = service.availableSlots(sponsor)
        val eligible = sponsor.trustScore >= service.sponsorThreshold
        ctx.sendJson(
            mapOf(
                "valid" to (eligible && available > 0),
                "referrer" to mapOf(
                    "uuid" to sponsor.uuid.toString(),
                    "username" to sponsor.username,
                    "trustScore" to sponsor.trustScore,
                    "tier" to service.tierOf(sponsor.trustScore),
                    "maxSlots" to sponsor.maxSlots,
                    "availableSlots" to available
                ),
                "message" to when {
                    !eligible -> "${sponsor.username} needs ${service.sponsorThreshold} Trust Score to sponsor (currently ${sponsor.trustScore})."
                    available <= 0 -> "${sponsor.username} has no free sponsor slots right now."
                    else -> "${sponsor.username} can sponsor you ($available slot${if (available == 1) "" else "s"} free)."
                }
            )
        )
    }

    private fun handleRegister(ctx: Context) {
        val ip = clientIp(ctx)
        if (!registerLimiter.tryAcquire(ip)) {
            return ctx.sendError(429, "Too many registration attempts. Please try again in a few minutes.")
        }

        val body = parseBody(ctx) ?: return
        val username = body.string("minecraftUsername")?.trim().orEmpty()
        val code = body.string("referralCode")?.trim().orEmpty()
        val discord = body.string("discordTag")?.trim()?.takeIf { it.isNotEmpty() }

        if (!USERNAME_REGEX.matches(username)) {
            return ctx.sendError(400, "Minecraft usernames are 3-16 characters: letters, numbers and underscores only.")
        }

        val requireReferral = config.getBoolean("whitelist.require-referral", false)
        if (requireReferral && code.isEmpty()) {
            return ctx.sendError(400, "A referral code (or sponsor username) is required to register.")
        }
        if (discord != null && (discord.length > 64 || !DISCORD_REGEX.matches(discord))) {
            return ctx.sendError(400, "That Discord tag doesn't look valid.")
        }

        val sponsor = if (code.isNotEmpty()) {
            val s = resolveReferrer(code) ?: return ctx.sendError(404, "That referral code or sponsor username does not exist.")
            if (s.username.equals(username, ignoreCase = true)) return ctx.sendError(400, "You cannot refer yourself.")
            if (s.trustScore < service.sponsorThreshold) {
                return ctx.sendError(403, "${s.username} needs at least ${service.sponsorThreshold} Trust Score to sponsor players.")
            }
            if (service.availableSlots(s) <= 0) {
                return ctx.sendError(409, "${s.username} has no free sponsor slots right now.")
            }
            s
        } else {
            null
        }

        // Resolve the real account UUID (online-mode only). Also rejects names that don't exist.
        var resolvedName = username
        var resolvedUuid: UUID? = null
        if (serverOnlineMode && config.getBoolean("web.mojang-lookup", true)) {
            when (val lookup = lookupMojang(username)) {
                is MojangLookup.Found -> { resolvedUuid = lookup.uuid; resolvedName = lookup.name }
                MojangLookup.NotFound -> return ctx.sendError(404, "No Minecraft account named '$username' exists.")
                MojangLookup.Unavailable -> plugin.logger.warning("Mojang API unavailable; registering '$username' by name only.")
            }
        }
        if (resolvedUuid == null) {
            resolvedUuid = UUID.nameUUIDFromBytes("OfflinePlayer:$resolvedName".toByteArray(StandardCharsets.UTF_8))
        }

        if (db.isWhitelisted(resolvedUuid, resolvedName)) {
            val sponsorProfile = db.getSponsorshipBySponsee(resolvedUuid)?.let { db.getProfile(it.sponsorUuid) }
            Bukkit.getScheduler().runTask(plugin, Runnable {
                plugin.velocityHook.onPlayerWhitelisted(resolvedUuid, resolvedName)
            })
            return ctx.sendJson(
                mapOf(
                    "success" to true,
                    "whitelisted" to true,
                    "alreadyWhitelisted" to true,
                    "minecraftUsername" to resolvedName,
                    "hasSponsor" to (sponsorProfile != null),
                    "sponsor" to sponsorProfile?.username,
                    "serverAddress" to config.getString("web.server-address", "your-server-ip:25565"),
                    "message" to "$resolvedName is already registered and whitelisted! You can connect to the server."
                )
            )
        }

        val existing = resolvedUuid.let { db.getProfile(it) } ?: db.getProfileByName(resolvedName)
        if (existing != null) {
            if (existing.trustScore >= service.memberThreshold) {
                db.addWhitelist(resolvedUuid, resolvedName, "VERIFIED_MEMBER")
                db.logAudit("WEB", "REGISTER", resolvedName, "Verified member re-whitelisted themselves")
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    if (config.getBoolean("whitelist.sync-bukkit-whitelist", true)) {
                        Bukkit.getOfflinePlayer(resolvedUuid).isWhitelisted = true
                    }
                    plugin.velocityHook.onPlayerWhitelisted(resolvedUuid, resolvedName)
                })
                return ctx.sendJson(
                    mapOf(
                        "success" to true,
                        "whitelisted" to true,
                        "minecraftUsername" to resolvedName,
                        "hasSponsor" to false,
                        "serverAddress" to config.getString("web.server-address", "your-server-ip:25565"),
                        "message" to "Welcome back, $resolvedName! You are a verified member and have been whitelisted."
                    )
                )
            }
            if (sponsor != null && db.getSponsorshipBySponsee(existing.uuid) != null) {
                db.addWhitelist(resolvedUuid, resolvedName, "EXISTING_SPONSEE")
                val activeSponsor = db.getSponsorshipBySponsee(existing.uuid)?.let { db.getProfile(it.sponsorUuid)?.username }
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    if (config.getBoolean("whitelist.sync-bukkit-whitelist", true)) {
                        Bukkit.getOfflinePlayer(resolvedUuid).isWhitelisted = true
                    }
                    plugin.velocityHook.onPlayerWhitelisted(resolvedUuid, resolvedName)
                })
                return ctx.sendJson(
                    mapOf(
                        "success" to true,
                        "whitelisted" to true,
                        "minecraftUsername" to resolvedName,
                        "hasSponsor" to true,
                        "sponsor" to activeSponsor,
                        "serverAddress" to config.getString("web.server-address", "your-server-ip:25565"),
                        "message" to "$resolvedName already has a sponsor ($activeSponsor) and has been whitelisted."
                    )
                )
            }
        }

        var id: Int? = null
        if (sponsor != null) {
            val canonicalCode = db.getOrCreateReferralCode(sponsor.uuid)
            id = db.createPendingReferral(resolvedName, resolvedUuid, sponsor.uuid, canonicalCode, discord, ip)
                ?: return ctx.sendError(409, "$resolvedName already has a pending registration.")
            db.addWhitelist(resolvedUuid, resolvedName, "REFERRAL:${sponsor.username}")
            db.logAudit("WEB", "REGISTER", resolvedName, "Referral #$id via ${sponsor.username}${discord?.let { " | discord=$it" } ?: ""}")
        } else {
            db.addWhitelist(resolvedUuid, resolvedName, "WEB")
            db.logAudit("WEB", "REGISTER", resolvedName, "Direct web whitelist registration${discord?.let { " | discord=$it" } ?: ""}")
        }

        // Notify the sponsor (if any), update Bukkit whitelist, and signal Velocity to move player from Limbo to Main
        val sponsorUuid = sponsor?.uuid
        val finalName = resolvedName
        val finalUuid = resolvedUuid
        Bukkit.getScheduler().runTask(plugin, Runnable {
            if (config.getBoolean("whitelist.sync-bukkit-whitelist", true)) {
                val op = Bukkit.getOfflinePlayer(finalUuid)
                op.isWhitelisted = true
            }
            plugin.velocityHook.onPlayerWhitelisted(finalUuid, finalName)
            if (sponsorUuid != null) {
                Bukkit.getPlayer(sponsorUuid)?.sendMessage(
                    plugin.mm.deserialize("<gold><bold>[TRUST]</bold> <yellow>$finalName registered on the website with your referral code. They'll be auto-vouched when they join.")
                )
                val joined = Bukkit.getPlayer(finalUuid) ?: Bukkit.getPlayerExact(finalName)
                if (joined != null) service.applyPendingReferral(joined)
            }
        })

        ctx.sendJson(
            mapOf(
                "success" to true,
                "whitelisted" to true,
                "referralId" to id,
                "minecraftUsername" to resolvedName,
                "sponsor" to sponsor?.username,
                "hasSponsor" to (sponsor != null),
                "serverAddress" to config.getString("web.server-address", ""),
                "expiresInDays" to if (sponsor != null) service.referralExpiryDays else null,
                "message" to if (sponsor != null) {
                    "Registered and whitelisted! Join the server as $resolvedName within ${service.referralExpiryDays} days and ${sponsor.username} will automatically vouch for you."
                } else {
                    "Registered and whitelisted! You can now join the server as $resolvedName."
                }
            ),
            201
        )
    }

    // ------------------------------------------------------------------------------------------
    // Auth & Rate Limit Guards
    // ------------------------------------------------------------------------------------------

    private fun requirePublicRateLimit(ctx: Context): Boolean {
        val ip = clientIp(ctx)
        if (!publicReadLimiter.tryAcquire(ip)) {
            ctx.sendError(429, "Too many requests, please slow down.")
            return false
        }
        return true
    }

    /**
     * Authenticates requests from the Velocity proxy (or Admin API callers).
     * Enforces optional IP allowlisting (`velocity.allowed-ips`), brute-force rate limiting,
     * and constant-time Bearer token verification (`velocity.api-token` or `web.admin-token`).
     */
    private fun requireVelocityOrAdmin(ctx: Context): Boolean {
        val ip = clientIp(ctx)

        val allowedIps = config.getStringList("velocity.allowed-ips")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (allowedIps.isNotEmpty() && ip !in allowedIps) {
            ctx.sendError(403, "Forbidden: IP $ip is not in velocity.allowed-ips.")
            return false
        }

        if (!config.getBoolean("velocity.require-api-token", true)) {
            return requirePublicRateLimit(ctx)
        }

        if (adminFailLimiter.isBlocked(ip)) {
            ctx.sendError(429, "Too many failed authentication attempts. Try again later.")
            return false
        }

        val velocityToken = config.getString("velocity.api-token").orEmpty().trim()
        val adminToken = config.getString("web.admin-token").orEmpty().trim()

        val validVelocityToken = velocityToken.isNotEmpty() && velocityToken != DEFAULT_TOKEN_PLACEHOLDER
        val validAdminToken = adminToken.isNotEmpty() && adminToken != DEFAULT_TOKEN_PLACEHOLDER

        if (!validVelocityToken && !validAdminToken) {
            ctx.sendError(503, "Velocity API token is not configured in config.yml.")
            return false
        }

        val authHeader = ctx.header("Authorization").orEmpty()
        val bearer = if (authHeader.startsWith("Bearer ", ignoreCase = true)) authHeader.substring(7).trim() else ""
        val customHeader = ctx.header("X-Sponsys-Token").orEmpty().trim()
        val provided = bearer.ifEmpty { customHeader }

        val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
        val matchesVelocity = validVelocityToken && provided.isNotEmpty() &&
                MessageDigest.isEqual(providedBytes, velocityToken.toByteArray(StandardCharsets.UTF_8))
        val matchesAdmin = validAdminToken && provided.isNotEmpty() &&
                MessageDigest.isEqual(providedBytes, adminToken.toByteArray(StandardCharsets.UTF_8))

        if (!matchesVelocity && !matchesAdmin) {
            adminFailLimiter.tryAcquire(ip)
            ctx.sendError(401, "Unauthorized: Invalid or missing Velocity API token.")
            return false
        }
        return true
    }

    private fun requireAdmin(ctx: Context): Boolean {
        val ip = clientIp(ctx)
        if (adminFailLimiter.isBlocked(ip)) {
            ctx.sendError(429, "Too many failed login attempts. Try again later.")
            return false
        }
        val configured = config.getString("web.admin-token").orEmpty()
        if (configured.isBlank() || configured == DEFAULT_TOKEN_PLACEHOLDER) {
            ctx.sendError(503, "Admin API disabled: set web.admin-token in config.yml.")
            return false
        }
        val header = ctx.header("Authorization").orEmpty()
        val provided = if (header.startsWith("Bearer ", ignoreCase = true)) header.substring(7).trim() else ""
        val ok = provided.isNotEmpty() && MessageDigest.isEqual(
            provided.toByteArray(StandardCharsets.UTF_8),
            configured.toByteArray(StandardCharsets.UTF_8)
        )
        if (!ok) {
            adminFailLimiter.tryAcquire(ip)
            ctx.sendError(401, "Invalid or missing admin token.")
            return false
        }
        return true
    }

    private fun handleAdminOverview(ctx: Context) {
        val referrals = db.getRecentReferrals(100).map {
            linkedMapOf(
                "id" to it.id,
                "minecraftUsername" to it.minecraftUsername,
                "minecraftUuid" to it.minecraftUuid?.toString(),
                "sponsorName" to it.sponsorName,
                "referralCode" to it.referralCode,
                "discordTag" to it.discordTag,
                "status" to it.status,
                "createdAt" to it.createdAt
            )
        }
        val logs = db.getRecentAuditLogs(100)
        val whitelist = db.getRecentWhitelist(100).map {
            linkedMapOf(
                "uuid" to it.uuid.toString(),
                "username" to it.username,
                "addedBy" to it.addedBy,
                "createdAt" to it.createdAt
            )
        }
        ctx.sendJson(mapOf(
            "referrals" to referrals,
            "auditLogs" to logs,
            "whitelist" to whitelist,
            "whitelistCount" to db.getWhitelistCount()
        ))
    }

    private fun handleAdminAction(ctx: Context) {
        val body = parseBody(ctx) ?: return
        val action = body.string("action")?.uppercase()?.trim().orEmpty()
        val actor = "WEB:" + (body.string("staffName")?.trim()?.takeIf { USERNAME_REGEX.matches(it) } ?: "admin")

        if (action == "CANCEL_REFERRAL") {
            val id = body.int("referralId") ?: return ctx.sendError(400, "referralId is required.")
            return respondAction(ctx, runOnMainThread { service.cancelReferral(id, actor) })
        }

        if (action == "WHITELIST_ADD") {
            val target = body.string("target")?.trim().orEmpty()
            if (target.isEmpty()) return ctx.sendError(400, "target (username or UUID) is required.")
            return respondAction(ctx, runOnMainThread { service.addWhitelist(target, actor) })
        }

        if (action == "WHITELIST_REMOVE") {
            val target = body.string("target")?.trim().orEmpty()
            if (target.isEmpty()) return ctx.sendError(400, "target (username or UUID) is required.")
            return respondAction(ctx, runOnMainThread { service.removeWhitelist(target, actor) })
        }

        val targetRaw = body.string("target")?.trim().orEmpty()
        if (targetRaw.isEmpty()) return ctx.sendError(400, "target (username or UUID) is required.")
        val target = db.findProfile(targetRaw) ?: return ctx.sendError(404, "Player '$targetRaw' not found.")

        val result: ActionResult = when (action) {
            "PENALIZE" -> {
                val severity = body.string("severity")?.uppercase()?.let { s -> PenaltySeverity.entries.firstOrNull { it.name == s } }
                    ?: return ctx.sendError(400, "severity must be one of WARN, TEMPBAN, PERMBAN.")
                val reason = body.string("reason")
                runOnMainThread { service.penalize(target.uuid, severity, actor, reason) }
            }

            "SET_SCORE" -> {
                val score = body.int("score") ?: return ctx.sendError(400, "score (0-100) is required.")
                if (score !in 0..100) return ctx.sendError(400, "score must be between 0 and 100.")
                runOnMainThread { service.setScore(target.uuid, score, actor) }
            }

            "REVOKE", "REVOKE_SPONSORSHIP" -> runOnMainThread { service.adminRevoke(target.uuid, actor) }

            "GRADUATE", "FORCE_GRADUATE" -> runOnMainThread { service.forceGraduate(target.uuid, actor) }

            "CHANGE_SPONSOR" -> {
                val newSponsor = body.string("newSponsor")?.trim().orEmpty()
                if (newSponsor.isEmpty()) return ctx.sendError(400, "newSponsor is required.")
                runOnMainThread { service.adminChangeSponsor(target.uuid, newSponsor, actor) }
            }

            else -> return ctx.sendError(400, "Unknown action '$action'. Use PENALIZE, SET_SCORE, REVOKE_SPONSORSHIP, FORCE_GRADUATE, CHANGE_SPONSOR or CANCEL_REFERRAL.")
        }
        respondAction(ctx, result)
    }

    private fun respondAction(ctx: Context, result: ActionResult) {
        ctx.sendJson(mapOf("success" to result.success, "message" to result.message), if (result.success) 200 else 409)
    }

    /** Executes [block] on the main server thread and waits (bounded) for its result. */
    private fun runOnMainThread(block: () -> ActionResult): ActionResult {
        if (!plugin.isEnabled) return ActionResult.fail("Server is shutting down.")
        return try {
            Bukkit.getScheduler().callSyncMethod(plugin) { block() }.get(10, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            ActionResult.fail("The server did not respond in time (is it lagging?). The action may still apply.")
        } catch (e: Exception) {
            plugin.logger.warning("Admin action failed: ${e.message}")
            ActionResult.fail("Action failed: ${e.cause?.message ?: e.message}")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    /** A referral may be a generated code or, as a convenience, the sponsor's username. */
    private fun resolveReferrer(raw: String): TrustProfile? {
        if (raw.isBlank() || raw.length > 32) return null
        db.getReferralCodeOwner(raw)?.let { owner -> db.getProfile(owner)?.let { return it } }
        return if (USERNAME_REGEX.matches(raw)) db.getProfileByName(raw) else null
    }

    private sealed interface MojangLookup {
        data class Found(val uuid: UUID, val name: String) : MojangLookup
        data object NotFound : MojangLookup
        data object Unavailable : MojangLookup
    }

    private fun lookupMojang(username: String): MojangLookup {
        return try {
            val request = HttpRequest.newBuilder(
                URI.create("https://api.mojang.com/users/profiles/minecraft/" + URLEncoder.encode(username, StandardCharsets.UTF_8))
            ).timeout(Duration.ofSeconds(5)).GET().build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            when (response.statusCode()) {
                200 -> {
                    val json = JsonParser.parseString(response.body()).asJsonObject
                    val id = json.get("id").asString
                    val dashed = "${id.substring(0, 8)}-${id.substring(8, 12)}-${id.substring(12, 16)}-${id.substring(16, 20)}-${id.substring(20)}"
                    MojangLookup.Found(UUID.fromString(dashed), json.get("name").asString)
                }
                204, 404 -> MojangLookup.NotFound
                else -> MojangLookup.Unavailable
            }
        } catch (e: Exception) {
            MojangLookup.Unavailable
        }
    }

    private fun clientIp(ctx: Context): String {
        if (config.getBoolean("web.trust-proxy-headers", false)) {
            ctx.header("X-Forwarded-For")?.split(',')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ctx.ip()
    }

    private fun parseBody(ctx: Context): JsonObject? {
        val element = runCatching { JsonParser.parseString(ctx.body()) }.getOrNull()
        if (element == null || !element.isJsonObject) {
            ctx.sendError(400, "Request body must be a JSON object.")
            return null
        }
        return element.asJsonObject
    }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble.toInt() }.getOrNull() }

    private fun Context.sendJson(payload: Any, status: Int = 200) {
        status(status)
        contentType("application/json; charset=utf-8")
        result(gson.toJson(payload))
    }

    private fun Context.sendError(status: Int, message: String) =
        sendJson(mapOf("success" to false, "error" to message), status)

    /** Small sliding-window limiter keyed by client IP. */
    private class RateLimiter(private val maxHits: Int, private val windowMillis: Long) {
        private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()

        fun tryAcquire(key: String): Boolean {
            val now = System.currentTimeMillis()
            val deque = hits.computeIfAbsent(key) { ArrayDeque() }
            synchronized(deque) {
                while (deque.isNotEmpty() && now - deque.first() > windowMillis) deque.removeFirst()
                if (deque.size >= maxHits) return false
                deque.addLast(now)
            }
            if (hits.size > 10_000) hits.clear() // crude memory bound against IP-spraying
            return true
        }

        fun isBlocked(key: String): Boolean {
            val deque = hits[key] ?: return false
            val now = System.currentTimeMillis()
            synchronized(deque) {
                while (deque.isNotEmpty() && now - deque.first() > windowMillis) deque.removeFirst()
                return deque.size >= maxHits
            }
        }
    }

    companion object {
        const val DEFAULT_TOKEN_PLACEHOLDER = "CHANGE_ME"
        private val USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")
        private val DISCORD_REGEX = Regex("^[A-Za-z0-9_.#\\- ]{2,64}$")
    }
}
