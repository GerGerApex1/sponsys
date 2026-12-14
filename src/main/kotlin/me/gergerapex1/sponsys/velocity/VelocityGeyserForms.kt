package me.gergerapex1.sponsys.velocity

import com.velocitypowered.api.proxy.Player
import org.geysermc.cumulus.form.Form
import org.geysermc.cumulus.form.SimpleForm
import org.geysermc.cumulus.util.FormImage
import org.geysermc.floodgate.api.FloodgateApi
import org.geysermc.geyser.api.GeyserApi
import java.util.UUID

/**
 * Isolated Cumulus form sender for unwhitelisted Bedrock players waiting in Velocity Limbo.
 */
internal class VelocityGeyserForms(
    private val hook: VelocityGeyserHook
) : VelocityLimboFormBridge {

    override fun sendLimboForm(
        player: Player,
        mainServer: String,
        publicUrl: String,
        gamertag: String,
        statusNote: String?,
        onCheckNow: () -> Unit
    ): Boolean {
        val content = buildString {
            if (!statusNote.isNullOrBlank()) {
                append("$statusNote\n\n")
            }
            append("§eYou are not whitelisted on §b$mainServer §eyet!\n\n")
            append("§7Register on our website to join automatically:\n")
            append("§b§l$publicUrl\n\n")
            append("§7Select §aBedrock (Geyser) §7and enter:\n")
            append("§fGamertag: §a§l$gamertag\n")
            if (!gamertag.equals(player.username, ignoreCase = true)) {
                append("§7In-game name: §f${player.username}\n")
            }
            append("\n§8You will be connected to $mainServer automatically as soon as you register!")
        }

        val form = SimpleForm.builder()
            .title("§c§lWhitelist Required")
            .content(content)
            .button("§a§lCheck Whitelist Now\n§7Tap after registering", FormImage.Type.PATH, "textures/items/emerald")
            .button("§7Close", FormImage.Type.PATH, "textures/items/barrier")
            .validResultHandler { response ->
                if (response.clickedButtonId() == 0) {
                    onCheckNow()
                }
            }
            .build()

        return sendForm(player.uniqueId, form)
    }

    private fun sendForm(uuid: UUID, form: Form): Boolean {
        if (hook.isFloodgateHooked) {
            val sent = runCatching {
                val api = FloodgateApi.getInstance()
                if (api.isFloodgatePlayer(uuid)) api.sendForm(uuid, form) else false
            }.getOrDefault(false)
            if (sent) return true
        }
        if (hook.isGeyserHooked) {
            val sent = runCatching {
                val api = GeyserApi.api()
                if (api.isBedrockPlayer(uuid)) api.sendForm(uuid, form) else false
            }.getOrDefault(false)
            if (sent) return true
        }
        return false
    }
}
