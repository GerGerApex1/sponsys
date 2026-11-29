package me.gergerapex1.sponsys.hook.luckperms

import me.gergerapex1.sponsys.Sponsys
import net.luckperms.api.LuckPerms
import net.luckperms.api.LuckPermsProvider
import net.luckperms.api.node.NodeType
import net.luckperms.api.node.types.InheritanceNode
import net.luckperms.api.node.types.PermissionNode
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.CompletableFuture

class LuckPermsHook(private val plugin: Sponsys) {

    private var luckPerms: LuckPerms? = null
    private var contextCalculator: SponsysContextCalculator? = null

    val isHooked: Boolean
        get() = luckPerms != null

    val api: LuckPerms?
        get() = luckPerms

    fun initialize() {
        if (!plugin.config.getBoolean("luckperms.enabled", true)) {
            plugin.logger.info("LuckPerms integration is disabled in config.yml.")
            return
        }

        if (!isLuckPermsInstalled()) {
            plugin.logger.info("LuckPerms not found. LuckPerms integration will not be loaded.")
            return
        }

        try {
            val lp = LuckPermsProvider.get()
            luckPerms = lp

            if (plugin.config.getBoolean("luckperms.register-contexts", true)) {
                val calc = SponsysContextCalculator(plugin)
                contextCalculator = calc
                lp.contextManager.registerCalculator(calc)
                plugin.logger.info("LuckPerms context calculator registered successfully (sponsys:tier, etc.).")
            }

            plugin.logger.info("Successfully hooked into LuckPerms!")
        } catch (t: Throwable) {
            plugin.logger.warning("Failed to initialize LuckPerms hook: ${t.message}")
        }
    }

    fun shutdown() {
        val lp = luckPerms
        val calc = contextCalculator
        if (lp != null && calc != null) {
            try {
                lp.contextManager.unregisterCalculator(calc)
            } catch (t: Throwable) {
                plugin.logger.warning("Error unregistering LuckPerms context calculator: ${t.message}")
            }
        }
        contextCalculator = null
        luckPerms = null
    }

    /**
     * Called whenever a player's trust profile, score, or sponsorship status changes.
     */
    fun onTrustChanged(uuid: UUID) {
        val lp = luckPerms ?: return

        // Signal context recalculation if player is online
        try {
            val player = Bukkit.getPlayer(uuid)
            if (player != null) {
                lp.contextManager.signalContextUpdate(player)
            }
        } catch (t: Throwable) {
            // Signal update failed, ignore
        }

        // Sync group if group-sync is enabled
        if (plugin.config.getBoolean("luckperms.group-sync.enabled", false)) {
            syncPlayerTier(uuid)
        }
    }

    /**
     * Synchronizes the LuckPerms parent group corresponding to the player's current trust tier.
     */
    fun syncPlayerTier(uuid: UUID): CompletableFuture<Boolean> {
        val lp = luckPerms ?: return CompletableFuture.completedFuture(false)
        if (!plugin.config.getBoolean("luckperms.group-sync.enabled", false)) {
            return CompletableFuture.completedFuture(false)
        }

        val profile = plugin.db.getProfile(uuid) ?: return CompletableFuture.completedFuture(false)
        val currentTier = plugin.service.tierOf(profile.trustScore).uppercase()

        val groupMap = getTierGroupMap()
        val targetGroup = groupMap[currentTier]?.takeIf { it.isNotBlank() }
        val allManagedGroups = groupMap.values.filter { it.isNotBlank() }.toSet()

        return lp.userManager.modifyUser(uuid) { user ->
            // Remove any managed tier groups that are not the target group
            val nodesToRemove = user.getNodes(NodeType.INHERITANCE).filter { node ->
                allManagedGroups.contains(node.groupName) && node.groupName != targetGroup
            }
            nodesToRemove.forEach { user.data().remove(it) }

            // Add the new target group if configured and not already inherited
            if (targetGroup != null) {
                val hasGroup = user.getNodes(NodeType.INHERITANCE).any { it.groupName == targetGroup }
                if (!hasGroup) {
                    val groupNode = InheritanceNode.builder(targetGroup).build()
                    user.data().add(groupNode)
                }
            }
        }.thenApply { true }.exceptionally { ex ->
            plugin.logger.warning("Failed to sync LuckPerms tier group for $uuid: ${ex.message}")
            false
        }
    }

    /**
     * Adds a permission node to a player.
     */
    fun addPermission(uuid: UUID, permission: String, value: Boolean = true): CompletableFuture<Boolean> {
        val lp = luckPerms ?: return CompletableFuture.completedFuture(false)
        val node = PermissionNode.builder(permission).value(value).build()
        return lp.userManager.modifyUser(uuid) { user ->
            user.data().add(node)
        }.thenApply { true }.exceptionally { false }
    }

    /**
     * Removes a permission node from a player.
     */
    fun removePermission(uuid: UUID, permission: String): CompletableFuture<Boolean> {
        val lp = luckPerms ?: return CompletableFuture.completedFuture(false)
        val node = PermissionNode.builder(permission).build()
        return lp.userManager.modifyUser(uuid) { user ->
            user.data().remove(node)
        }.thenApply { true }.exceptionally { false }
    }

    /**
     * Adds an inheritance group to a player.
     */
    fun addGroup(uuid: UUID, groupName: String): CompletableFuture<Boolean> {
        val lp = luckPerms ?: return CompletableFuture.completedFuture(false)
        val node = InheritanceNode.builder(groupName).build()
        return lp.userManager.modifyUser(uuid) { user ->
            user.data().add(node)
        }.thenApply { true }.exceptionally { false }
    }

    /**
     * Removes an inheritance group from a player.
     */
    fun removeGroup(uuid: UUID, groupName: String): CompletableFuture<Boolean> {
        val lp = luckPerms ?: return CompletableFuture.completedFuture(false)
        val node = InheritanceNode.builder(groupName).build()
        return lp.userManager.modifyUser(uuid) { user ->
            user.data().remove(node)
        }.thenApply { true }.exceptionally { false }
    }

    /**
     * Returns the player's primary LuckPerms group name, or null if unhooked/user not found.
     */
    fun getPrimaryGroup(uuid: UUID): String? {
        val lp = luckPerms ?: return null
        val user = lp.userManager.getUser(uuid) ?: return null
        return user.primaryGroup
    }

    fun getTierGroupMap(): Map<String, String> {
        val section = plugin.config.getConfigurationSection("luckperms.group-sync.tiers") ?: return emptyMap()
        return section.getKeys(false).associate { key ->
            key.uppercase() to section.getString(key).orEmpty().trim()
        }
    }

    private fun isLuckPermsInstalled(): Boolean {
        return runCatching {
            Class.forName("net.luckperms.api.LuckPermsProvider")
            Bukkit.getPluginManager().isPluginEnabled("LuckPerms")
        }.getOrDefault(false)
    }
}
