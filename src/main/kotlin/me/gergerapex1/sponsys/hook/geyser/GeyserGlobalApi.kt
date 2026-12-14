package me.gergerapex1.sponsys.hook.geyser

import com.google.gson.JsonParser
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight client for the official GeyserMC Global API (`https://api.geysermc.org/v2`).
 * Used for resolving Bedrock Xbox Gamertags -> XUIDs (Floodgate UUIDs), Geyser Global Links,
 * and Bedrock skin texture IDs for web avatars.
 */
object GeyserGlobalApi {

    private const val BASE_URL = "https://api.geysermc.org/v2"
    private const val SKIN_HIT_TTL_MS = 30 * 60_000L
    private const val SKIN_MISS_TTL_MS = 5 * 60_000L
    private const val MAX_SKIN_CACHE_SIZE = 2048

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private data class CachedSkin(val textureId: String?, val expiresAt: Long)
    private val skinCache = ConcurrentHashMap<Long, CachedSkin>()

    sealed interface XuidLookup {
        data class Found(val xuid: Long, val gamertag: String) : XuidLookup
        data object NotFound : XuidLookup
        data object Unavailable : XuidLookup
    }

    data class GlobalLink(
        val xuid: Long,
        val javaUuid: UUID,
        val javaUsername: String
    )

    /**
     * Resolves an Xbox Gamertag to its XUID.
     * If [gamertag] contains underscores (common when copied from Floodgate's `replace-spaces: true`
     * format) and the exact lookup returns NotFound, retries once with underscores replaced by spaces.
     */
    fun lookupXuid(gamertag: String): XuidLookup {
        val cleaned = gamertag.trim()
        if (cleaned.isEmpty()) return XuidLookup.NotFound

        val first = queryXuidExact(cleaned)
        if (first is XuidLookup.Found || first is XuidLookup.Unavailable) {
            return first
        }

        if ('_' in cleaned) {
            val spaced = cleaned.replace('_', ' ')
            if (spaced != cleaned) {
                val second = queryXuidExact(spaced)
                if (second is XuidLookup.Found) return second
            }
        }
        return XuidLookup.NotFound
    }

    private fun queryXuidExact(gamertag: String): XuidLookup {
        return try {
            val encoded = encodePathSegment(gamertag)
            val req = HttpRequest.newBuilder(URI.create("$BASE_URL/xbox/xuid/$encoded"))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("User-Agent", "SponSys-Minecraft-Plugin")
                .GET()
                .build()
            val res = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            when (res.statusCode()) {
                200 -> {
                    val body = res.body().trim()
                    if (body.isEmpty() || body == "{}") return XuidLookup.NotFound
                    val json = JsonParser.parseString(body).asJsonObject
                    val xuidEl = json.get("xuid")
                    if (xuidEl == null || xuidEl.isJsonNull) return XuidLookup.NotFound
                    val xuid = BedrockUtil.parseXuid(xuidEl.asString) ?: return XuidLookup.NotFound
                    val canonicalName = lookupGamertag(xuid) ?: gamertag
                    XuidLookup.Found(xuid, canonicalName)
                }
                204, 400, 404 -> XuidLookup.NotFound
                else -> XuidLookup.Unavailable
            }
        } catch (_: Throwable) {
            XuidLookup.Unavailable
        }
    }

    /** Best-effort lookup of canonical Xbox Gamertag capitalization for a given XUID. */
    fun lookupGamertag(xuid: Long): String? {
        return try {
            val xuidStr = java.lang.Long.toUnsignedString(xuid)
            val req = HttpRequest.newBuilder(URI.create("$BASE_URL/xbox/gamertag/$xuidStr"))
                .timeout(Duration.ofSeconds(4))
                .header("Accept", "application/json")
                .header("User-Agent", "SponSys-Minecraft-Plugin")
                .GET()
                .build()
            val res = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) return null
            val json = JsonParser.parseString(res.body()).asJsonObject
            json.get("gamertag")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Checks whether the given Bedrock XUID is linked to a Java Edition account via
     * Geyser Global Linking (`https://link.geysermc.org`).
     */
    fun lookupGlobalLink(xuid: Long): GlobalLink? {
        return try {
            val xuidStr = java.lang.Long.toUnsignedString(xuid)
            val req = HttpRequest.newBuilder(URI.create("$BASE_URL/link/bedrock/$xuidStr"))
                .timeout(Duration.ofSeconds(4))
                .header("Accept", "application/json")
                .header("User-Agent", "SponSys-Minecraft-Plugin")
                .GET()
                .build()
            val res = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) return null
            val body = res.body().trim()
            if (body.isEmpty() || body == "{}") return null
            val json = JsonParser.parseString(body).asJsonObject
            val javaIdStr = json.get("java_id")?.takeIf { !it.isJsonNull }?.asString ?: return null
            val javaName = json.get("java_name")?.takeIf { !it.isJsonNull }?.asString ?: return null
            val javaUuid = runCatching { UUID.fromString(javaIdStr) }.getOrNull() ?: return null
            GlobalLink(xuid = xuid, javaUuid = javaUuid, javaUsername = javaName)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Fetches (and caches) the Mojang-compatible skin `texture_id` uploaded by Geyser for a Bedrock XUID.
     * Can be plugged directly into `https://mc-heads.net/avatar/{texture_id}/{size}`.
     */
    fun lookupSkinTextureId(xuid: Long): String? {
        val now = System.currentTimeMillis()
        skinCache[xuid]?.let { cached ->
            if (now < cached.expiresAt) return cached.textureId
        }

        val fetched: String? = try {
            val xuidStr = java.lang.Long.toUnsignedString(xuid)
            val req = HttpRequest.newBuilder(URI.create("$BASE_URL/skin/$xuidStr"))
                .timeout(Duration.ofSeconds(4))
                .header("Accept", "application/json")
                .header("User-Agent", "SponSys-Minecraft-Plugin")
                .GET()
                .build()
            val res = httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() == 200) {
                val body = res.body().trim()
                if (body.isNotEmpty() && body != "{}") {
                    val json = JsonParser.parseString(body).asJsonObject
                    json.get("texture_id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                } else null
            } else null
        } catch (_: Throwable) {
            null
        }

        if (skinCache.size >= MAX_SKIN_CACHE_SIZE) {
            skinCache.clear()
        }
        val ttl = if (fetched != null) SKIN_HIT_TTL_MS else SKIN_MISS_TTL_MS
        skinCache[xuid] = CachedSkin(fetched, now + ttl)
        return fetched
    }

    fun cacheSkinTextureId(xuid: Long, textureId: String) {
        if (textureId.isBlank()) return
        if (skinCache.size >= MAX_SKIN_CACHE_SIZE) {
            skinCache.clear()
        }
        skinCache[xuid] = CachedSkin(textureId, System.currentTimeMillis() + SKIN_HIT_TTL_MS)
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
}
