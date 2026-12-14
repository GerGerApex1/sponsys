package me.gergerapex1.sponsys.hook.geyser

import org.geysermc.floodgate.api.FloodgateApi
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Isolated adapter around Floodgate's runtime API.
 * Loaded only when `floodgate` is enabled and `org.geysermc.floodgate.api.FloodgateApi` is on the classpath.
 */
internal class FloodgateApiAdapter : FloodgateRuntimeBridge {

    override fun isFloodgatePlayer(uuid: UUID): Boolean =
        FloodgateApi.getInstance().isFloodgatePlayer(uuid)

    override fun getBedrockUsername(uuid: UUID): String? =
        FloodgateApi.getInstance().getPlayer(uuid)?.username

    override fun getJavaUsername(uuid: UUID): String? =
        FloodgateApi.getInstance().getPlayer(uuid)?.javaUsername

    override fun getXuid(uuid: UUID): String? =
        FloodgateApi.getInstance().getPlayer(uuid)?.xuid

    override fun getPlayerPrefix(): String? =
        runCatching { FloodgateApi.getInstance().playerPrefix }.getOrNull()

    override fun lookupUuidByGamertag(gamertag: String): UUID? =
        runCatching {
            FloodgateApi.getInstance().getUuidFor(gamertag).get(5, TimeUnit.SECONDS)
        }.getOrNull()
}
