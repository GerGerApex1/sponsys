package me.gergerapex1.sponsys.hook.geyser

import org.geysermc.geyser.api.GeyserApi
import java.util.UUID

/**
 * Isolated adapter around GeyserMC's runtime API.
 * Loaded only when `Geyser-Spigot` is enabled and `org.geysermc.geyser.api.GeyserApi` is on the classpath.
 */
internal class GeyserApiAdapter : GeyserRuntimeBridge {

    override fun isBedrockPlayer(uuid: UUID): Boolean =
        GeyserApi.api().isBedrockPlayer(uuid)

    override fun getBedrockUsername(uuid: UUID): String? =
        GeyserApi.api().connectionByUuid(uuid)?.bedrockUsername()

    override fun getXuid(uuid: UUID): String? =
        GeyserApi.api().connectionByUuid(uuid)?.xuid()

    override fun getUsernamePrefix(): String? =
        runCatching { GeyserApi.api().usernamePrefix() }.getOrNull()
}
