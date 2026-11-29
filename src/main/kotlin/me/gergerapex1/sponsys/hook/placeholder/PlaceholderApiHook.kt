package me.gergerapex1.sponsys.hook.placeholder

import me.clip.placeholderapi.PlaceholderAPI
import me.gergerapex1.sponsys.Sponsys
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import java.util.UUID

class PlaceholderApiHook(private val plugin: Sponsys) {

    private var expansion: SponsysExpansion? = null
    private var trustExpansion: SponsysTrustAliasExpansion? = null

    val isHooked: Boolean
        get() = expansion != null

    fun initialize() {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            plugin.logger.info("PlaceholderAPI not found. Sponsys expansion will not be registered.")
            return
        }

        try {
            val exp = SponsysExpansion(plugin)
            if (exp.register()) {
                expansion = exp
                plugin.logger.info("Hooked into PlaceholderAPI successfully! (%sponsys_*%)")
            } else {
                plugin.logger.warning("Failed to register %sponsys_*% PlaceholderExpansion.")
            }

            val alias = SponsysTrustAliasExpansion(plugin, exp)
            if (alias.register()) {
                trustExpansion = alias
                plugin.logger.info("Registered PlaceholderAPI alias (%trust_*%).")
            }
        } catch (t: Throwable) {
            plugin.logger.warning("Error initializing PlaceholderAPI hook: ${t.message}")
        }
    }

    fun shutdown() {
        try {
            trustExpansion?.unregister()
        } catch (t: Throwable) {
            plugin.logger.warning("Error unregistering PlaceholderAPI trust alias: ${t.message}")
        }
        trustExpansion = null

        try {
            expansion?.unregister()
        } catch (t: Throwable) {
            plugin.logger.warning("Error unregistering PlaceholderAPI expansion: ${t.message}")
        }
        expansion = null
    }

    fun invalidateCache(uuid: UUID) {
        expansion?.invalidate(uuid)
    }

    fun clearCache() {
        expansion?.clearCache()
    }

    /**
     * Parses PlaceholderAPI placeholders in the given string for the specified player.
     * Returns the string unchanged if PlaceholderAPI is not installed or enabled.
     */
    fun parse(player: OfflinePlayer?, text: String): String {
        if (text.isEmpty() || !Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            return text
        }
        return try {
            PlaceholderAPI.setPlaceholders(player, text)
        } catch (t: Throwable) {
            text
        }
    }
}
