package me.gergerapex1.sponsys.web

import me.gergerapex1.sponsys.database.DatabaseConfig
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.hook.geyser.BedrockResolution
import me.gergerapex1.sponsys.service.ActionResult
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.velocity.VelocityConfig
import org.slf4j.LoggerFactory
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WebHostPlatformTest {

    private val logger = LoggerFactory.getLogger(WebHostPlatformTest::class.java)

    @Test
    fun `parses web host target variants cleanly`() {
        assertEquals(WebHostTarget.PAPER, WebHostTarget.parse(null))
        assertEquals(WebHostTarget.PAPER, WebHostTarget.parse(""))
        assertEquals(WebHostTarget.PAPER, WebHostTarget.parse("paper"))
        assertEquals(WebHostTarget.PAPER, WebHostTarget.parse("BACKEND"))
        assertEquals(WebHostTarget.VELOCITY, WebHostTarget.parse("velocity"))
        assertEquals(WebHostTarget.VELOCITY, WebHostTarget.parse("PROXY"))
        assertEquals(WebHostTarget.BOTH, WebHostTarget.parse("both"))
    }

    @Test
    fun `velocity config respects web host-on and auto generates tokens when hosted on velocity`() {
        val tempDir = Files.createTempDirectory("sponsys-vel-cfg")
        try {
            // 1. Default config.yml has web.host-on: "PAPER" -> Velocity must NOT run the web server
            val cfgDefault = VelocityConfig(tempDir, logger)
            cfgDefault.load()
            assertEquals("PAPER", cfgDefault.webHostOn)
            assertFalse(cfgDefault.shouldRunWebServerOnVelocity)

            // 2. Switch web.host-on to "VELOCITY" -> Velocity runs web server & generates tokens
            val configFile = tempDir.resolve("config.yml")
            val updated = Files.readString(configFile, StandardCharsets.UTF_8)
                .replace("host-on: \"PAPER\"", "host-on: \"VELOCITY\"")
            Files.writeString(configFile, updated, StandardCharsets.UTF_8)

            val cfgVelocity = VelocityConfig(tempDir, logger)
            cfgVelocity.load()
            assertEquals("VELOCITY", cfgVelocity.webHostOn)
            assertTrue(cfgVelocity.shouldRunWebServerOnVelocity)
            assertTrue(cfgVelocity.webAdminToken.isNotBlank())
            assertNotEquals("CHANGE_ME", cfgVelocity.webAdminToken)
            assertTrue(cfgVelocity.apiToken.isNotBlank())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `database manager and web server start and serve endpoints without bukkit runtime`() {
        val tempDir = Files.createTempDirectory("sponsys-vel-web").toFile()
        val port = ServerSocket(0).use { it.localPort }
        val db = DatabaseManager(
            DatabaseConfig(
                dataFolder = tempDir,
                logInfo = {},
                logError = { throw AssertionError("DB error: $it") }
            )
        )
        var manager: WebServerManager? = null
        try {
            db.initialize()
            assertTrue(db.isConnected)

            val host = object : WebHost {
                override val platformName = "Velocity"
                override val dataFolder: File = tempDir
                override val pluginClassLoader: ClassLoader = javaClass.classLoader
                override val db: DatabaseManager = db
                override val webEnabled = true
                override val webHostOnRaw = "VELOCITY"
                override val shouldStartWebServer = true
                override val webBindHost = "127.0.0.1"
                override val webPort = port
                override val publicUrl = "http://127.0.0.1:$port"
                override val serverName = "Velocity Test Network"
                override val serverAddress = "play.test.net"
                override val adminToken = "secret-admin-token"
                override val referralExpiryDays = 7
                override val mojangLookup = false
                override val trustProxyHeaders = false
                override fun queryServerOnlineMode() = false
                override val whitelistEnabled = true
                override val requireReferral = false
                override val memberThreshold = 20
                override val sponsorThreshold = 50
                override val graduationMinutes = 1200
                override val velocityMainServer = "main"
                override val velocityLimboServer = "limbo"
                override val velocityApiToken = "secret-vel-token"
                override val velocityRequireApiToken = true
                override val velocityAllowedIps = emptyList<String>()
                override val geyserEnabled = true
                override val bedrockPrefix = "."
                override val bedrockReplaceSpaces = true
                override val bedrockAddress = "play.test.net"
                override val bedrockPort = 19132
                override fun isBedrockPlayer(uuid: UUID?) = false
                override fun isBedrockInput(raw: String, explicitPlatform: String?) = false
                override fun getXuid(uuid: UUID?): String? = null
                override fun candidateNames(raw: String) = listOf(raw)
                override fun resolveBedrockAccount(rawInput: String) = BedrockResolution.NotFound(rawInput)
                override val onlinePlayerUuids = emptySet<UUID>()
                override fun isOperatorOrBypass(uuid: UUID) = false
                override fun logInfo(message: String) {}
                override fun logWarn(message: String) {}
                override fun logError(message: String) {}
                override fun runAsync(task: Runnable) = task.run() // run synchronously in test
                override fun onPlayerRegistered(uuid: UUID, resolvedName: String, sponsorUuid: UUID?, syncWhitelist: Boolean) {}
                override fun cancelReferral(referralId: Int, actor: String) = ActionResult.ok("ok")
                override fun addWhitelistResolved(uuid: UUID, javaUsername: String, actor: String, detail: String): ActionResult {
                    db.addWhitelist(uuid, javaUsername, actor)
                    return ActionResult.ok("Added $javaUsername")
                }
                override fun addWhitelist(targetNameOrUuid: String, actor: String): ActionResult {
                    val u = UUID.nameUUIDFromBytes("OfflinePlayer:$targetNameOrUuid".toByteArray(StandardCharsets.UTF_8))
                    return addWhitelistResolved(u, targetNameOrUuid, actor, "test")
                }
                override fun removeWhitelist(targetNameOrUuid: String, actor: String) = ActionResult.ok("ok")
                override fun penalize(targetUuid: UUID, severity: PenaltySeverity, actor: String, reason: String?) = ActionResult.ok("ok")
                override fun setScore(targetUuid: UUID, score: Int, actor: String) = ActionResult.ok("ok")
                override fun adminRevoke(targetUuid: UUID, actor: String) = ActionResult.ok("ok")
                override fun forceGraduate(targetUuid: UUID, actor: String) = ActionResult.ok("ok")
                override fun adminChangeSponsor(targetUuid: UUID, newSponsorRaw: String, actor: String) = ActionResult.ok("ok")
            }

            manager = WebServerManager(host)
            manager.start()
            assertTrue(manager.isRunning)

            val client = HttpClient.newHttpClient()

            // 1. Verify /api/config reports hostedOn = Velocity
            val cfgResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/config")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            )
            assertEquals(200, cfgResp.statusCode())
            assertTrue(cfgResp.body().contains("\"hostedOn\":\"Velocity\""))

            // 2. Register a player via POST /api/register and verify DB whitelist state
            val regResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/register"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"minecraftUsername":"TestPlayer"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            )
            assertEquals(201, regResp.statusCode())
            assertTrue(db.isWhitelisted(null, "TestPlayer"))
        } finally {
            manager?.stop()
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
