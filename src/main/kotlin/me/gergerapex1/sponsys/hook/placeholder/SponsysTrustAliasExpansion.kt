package me.gergerapex1.sponsys.hook.placeholder

import me.clip.placeholderapi.expansion.PlaceholderExpansion
import me.gergerapex1.sponsys.Sponsys
import org.bukkit.OfflinePlayer

class SponsysTrustAliasExpansion(
    private val plugin: Sponsys,
    private val delegate: SponsysExpansion
) : PlaceholderExpansion() {

    override fun getIdentifier(): String = "trust"

    override fun getAuthor(): String = delegate.author

    override fun getVersion(): String = delegate.version

    override fun persist(): Boolean = true

    override fun canRegister(): Boolean = true

    override fun onRequest(player: OfflinePlayer?, params: String): String? = delegate.onRequest(player, params)
}
