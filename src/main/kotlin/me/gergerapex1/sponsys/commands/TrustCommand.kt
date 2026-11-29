package me.gergerapex1.sponsys.commands

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.database.DatabaseManager
import me.gergerapex1.sponsys.gui.TrustGui
import me.gergerapex1.sponsys.service.PenaltySeverity
import me.gergerapex1.sponsys.service.TrustService
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player

class TrustCommand(
    private val plugin: Sponsys,
    private val db: DatabaseManager,
    private val service: TrustService,
    private val gui: TrustGui
) : CommandExecutor, TabCompleter {

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.isEmpty()) {
            // Bare /sponsor opens the GUI for players, help for console.
            if (sender is Player) gui.openMain(sender) else sendHelp(sender)
            return true
        }

        when (args[0].lowercase()) {
            "gui", "menu" -> handleGui(sender)
            "vouch", "invite" -> handleVouch(sender, args)
            "revoke" -> handleRevoke(sender, args)
            "status" -> handleStatus(sender, args)
            "tree" -> handleTree(sender, args)
            "code", "referral" -> handleCode(sender, args)
            "web" -> handleWeb(sender)
            "penalize" -> handlePenalize(sender, args)
            "setscore" -> handleSetScore(sender, args)
            "graduate" -> handleGraduate(sender, args)
            "changesponsor" -> handleChangeSponsor(sender, args)
            "whitelist" -> handleWhitelist(sender, args)
            "reload" -> handleReload(sender)
            "help" -> sendHelp(sender)
            else -> sendHelp(sender)
        }
        return true
    }

    private fun handleGui(sender: CommandSender) {
        val player = sender as? Player ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Only players can open the menu."))
            return
        }
        gui.openMain(player)
    }

    private fun handleVouch(sender: CommandSender, args: Array<out String>) {
        val sponsor = sender as? Player ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Only players can vouch for others."))
            return
        }
        if (args.size < 2) {
            // No target: open the interactive picker of unverified players.
            gui.openVouch(sponsor)
            return
        }

        val target = Bukkit.getPlayerExact(args[1]) ?: run {
            sponsor.sendMessage(plugin.mm.deserialize("<red>Player must be online to be sponsored."))
            return
        }
        sponsor.sendMessage(service.vouch(sponsor, target).toComponent())
    }

    private fun handleRevoke(sender: CommandSender, args: Array<out String>) {
        val sponsor = sender as? Player ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Only players can revoke their sponsorships. Staff: use the web dashboard."))
            return
        }
        if (args.size < 2) {
            sponsor.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor revoke <player>"))
            return
        }

        val sponsee = db.getProfileByName(args[1]) ?: run {
            sponsor.sendMessage(plugin.mm.deserialize("<red>Player not found."))
            return
        }
        sponsor.sendMessage(service.revoke(sponsor.uniqueId, sponsor.name, sponsee.uuid).toComponent())
    }

    private fun handleStatus(sender: CommandSender, args: Array<out String>) {
        // "/sponsor status" (own profile) opens the interactive GUI for players.
        if (args.size < 2 && sender is Player) {
            gui.openMain(sender)
            return
        }
        val targetName = if (args.size >= 2) args[1] else sender.name
        val profile = db.getProfileByName(targetName) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Profile not found for $targetName"))
            return
        }

        val sponsees = db.getSponseeNames(profile.uuid)
        val sponseeText = if (sponsees.isEmpty()) "None" else sponsees.joinToString(", ")

        sender.sendMessage(plugin.mm.deserialize("<dark_gray>--- <gold><bold>Trust Profile: ${profile.username}</bold> <dark_gray>---"))
        sender.sendMessage(plugin.mm.deserialize("<gray>Trust Score: <aqua>${profile.trustScore}/100 <dark_gray>(${service.tierOf(profile.trustScore)})"))
        sender.sendMessage(plugin.mm.deserialize("<gray>Sponsor Slots: <yellow>${profile.usedSlots}/${profile.maxSlots}"))
        sender.sendMessage(plugin.mm.deserialize("<gray>Clean Playtime: <green>${profile.playtimeMinutes / 60}h ${profile.playtimeMinutes % 60}m"))
        sender.sendMessage(plugin.mm.deserialize("<gray>Sponsored Players: <white>$sponseeText"))
    }

    private fun handleTree(sender: CommandSender, args: Array<out String>) {
        val targetName = if (args.size >= 2) args[1] else sender.name
        val profile = db.getProfileByName(targetName) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Player not found."))
            return
        }

        val chain = db.getTrustChainUpwards(profile.uuid)
        sender.sendMessage(
            plugin.mm.deserialize("<gold><bold>Chain of Trust:</bold> <yellow>${chain.joinToString(" <dark_gray>➔</dark_gray> <yellow>")}")
        )
    }

    private fun handleCode(sender: CommandSender, args: Array<out String>) {
        val player = sender as? Player ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Only players have referral codes."))
            return
        }
        val reset = args.size >= 2 && args[1].equals("reset", ignoreCase = true)
        val code = if (reset) db.regenerateReferralCode(player.uniqueId) else db.getOrCreateReferralCode(player.uniqueId)
        if (reset) db.logAudit(player.name, "RESET_CODE", player.name, null)

        val url = plugin.config.getString("web.public-url").orEmpty()
        player.sendMessage(
            Component.text("[TRUST] ", NamedTextColor.GOLD)
                .append(Component.text(if (reset) "Your NEW referral code: " else "Your referral code: ", NamedTextColor.YELLOW))
                .append(
                    Component.text(code, NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.copyToClipboard(code))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to copy", NamedTextColor.GRAY)))
                )
        )
        if (url.isNotBlank()) {
            player.sendMessage(
                Component.text("New players can register at ", NamedTextColor.GRAY)
                    .append(Component.text(url, NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl(url)))
            )
        }
        if (!reset) player.sendMessage(plugin.mm.deserialize("<dark_gray>Leaked? Use /sponsor code reset to invalidate it."))
    }

    private fun handleWeb(sender: CommandSender) {
        val url = plugin.config.getString("web.public-url").orEmpty()
        if (url.isBlank()) {
            sender.sendMessage(plugin.mm.deserialize("<red>The web dashboard URL has not been configured (web.public-url)."))
            return
        }
        sender.sendMessage(
            Component.text("Trust dashboard: ", NamedTextColor.GOLD)
                .append(Component.text(url, NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl(url)))
        )
    }

    private fun handlePenalize(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        if (args.size < 3) {
            sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor penalize <player> <WARN|TEMPBAN|PERMBAN> [reason]"))
            return
        }

        val offender = db.getProfileByName(args[1]) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Player not found."))
            return
        }
        val severity = PenaltySeverity.entries.firstOrNull { it.name.equals(args[2], ignoreCase = true) } ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Invalid severity! Use WARN, TEMPBAN, or PERMBAN."))
            return
        }
        val reason = if (args.size > 3) args.drop(3).joinToString(" ") else null
        sender.sendMessage(service.penalize(offender.uuid, severity, sender.name, reason).toComponent())
    }

    private fun handleSetScore(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        if (args.size < 3) {
            sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor setscore <player> <0-100>"))
            return
        }
        val target = db.getProfileByName(args[1]) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Player not found."))
            return
        }
        val score = args[2].toIntOrNull() ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Invalid number."))
            return
        }
        sender.sendMessage(service.setScore(target.uuid, score, sender.name).toComponent())
    }

    private fun handleGraduate(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        if (args.size < 2) {
            sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor graduate <player>"))
            return
        }
        val target = db.getProfileByName(args[1]) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Player not found."))
            return
        }
        sender.sendMessage(service.forceGraduate(target.uuid, sender.name).toComponent())
    }

    private fun handleWhitelist(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        if (args.size < 2) {
            sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor whitelist <add|remove|list|on|off|status> [player]"))
            return
        }

        when (args[1].lowercase()) {
            "add" -> {
                if (args.size < 3) {
                    sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor whitelist add <player>"))
                    return
                }
                sender.sendMessage(service.addWhitelist(args[2], sender.name).toComponent())
            }
            "remove" -> {
                if (args.size < 3) {
                    sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor whitelist remove <player>"))
                    return
                }
                sender.sendMessage(service.removeWhitelist(args[2], sender.name).toComponent())
            }
            "list" -> {
                val list = db.getRecentWhitelist(50)
                val total = db.getWhitelistCount()
                if (list.isEmpty()) {
                    sender.sendMessage(plugin.mm.deserialize("<yellow>The whitelist is currently empty."))
                    return
                }
                sender.sendMessage(plugin.mm.deserialize("<gold><bold>Whitelisted Players ($total total):</bold>"))
                val names = list.joinToString(", ") { "<aqua>${it.username}</aqua>" }
                sender.sendMessage(plugin.mm.deserialize("<gray>$names"))
            }
            "on", "enable" -> {
                plugin.config.set("whitelist.enabled", true)
                plugin.saveConfig()
                sender.sendMessage(plugin.mm.deserialize("<green>Registration whitelist enabled! Players must register on the website to join."))
            }
            "off", "disable" -> {
                plugin.config.set("whitelist.enabled", false)
                plugin.saveConfig()
                sender.sendMessage(plugin.mm.deserialize("<yellow>Registration whitelist disabled! Anyone can join now."))
            }
            "status" -> {
                val enabled = plugin.config.getBoolean("whitelist.enabled", true)
                val requireRef = plugin.config.getBoolean("whitelist.require-referral", false)
                val count = db.getWhitelistCount()
                sender.sendMessage(plugin.mm.deserialize("<gold><bold>Registration Whitelist Status:</bold>"))
                sender.sendMessage(plugin.mm.deserialize("<gray>Enabled: " + (if (enabled) "<green>YES" else "<red>NO")))
                sender.sendMessage(plugin.mm.deserialize("<gray>Require Referral Code: " + (if (requireRef) "<yellow>YES (Invite-Only)" else "<aqua>NO (Open Registration)")))
                sender.sendMessage(plugin.mm.deserialize("<gray>Total Whitelisted: <aqua>$count</aqua>"))
            }
            else -> {
                sender.sendMessage(plugin.mm.deserialize("<red>Unknown subcommand. Use /sponsor whitelist <add|remove|list|on|off|status>"))
            }
        }
    }

    private fun handleChangeSponsor(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        if (args.size < 3) {
            sender.sendMessage(plugin.mm.deserialize("<red>Usage: /sponsor changesponsor <sponsee> <newSponsor>"))
            return
        }
        val sponsee = db.findProfile(args[1]) ?: run {
            sender.sendMessage(plugin.mm.deserialize("<red>Sponsee player '${args[1]}' not found."))
            return
        }
        sender.sendMessage(service.adminChangeSponsor(sponsee.uuid, args[2], sender.name).toComponent())
    }

    private fun handleReload(sender: CommandSender) {
        if (!sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>No permission."))
            return
        }
        plugin.reloadEverything()
        sender.sendMessage(plugin.mm.deserialize("<green>TrustSponsor config reloaded and web server restarted."))
    }

    private fun sendHelp(sender: CommandSender) {
        sender.sendMessage(plugin.mm.deserialize("<gold><bold>Trust & Sponsorship Commands:</bold>"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor gui <gray>- Open the interactive trust menu"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor vouch [player] <gray>- Vouch for an unverified player"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor revoke <player> <gray>- Withdraw your sponsorship early"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor status [player] <gray>- View Trust Score and slots"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor tree [player] <gray>- View the Chain of Trust upwards"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor code [reset] <gray>- Show your web referral code"))
        sender.sendMessage(plugin.mm.deserialize("<yellow>/sponsor web <gray>- Link to the trust dashboard"))
        if (sender.hasPermission("trustsponsor.admin")) {
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor changesponsor <sponsee> <newSponsor> <gray>- Reassign a sponsee's sponsor"))
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor whitelist <add|remove|list|on|off|status> <gray>- Manage registration whitelist"))
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor penalize <player> <WARN|TEMPBAN|PERMBAN> [reason] <gray>- Trigger collateral penalty"))
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor setscore <player> <0-100> <gray>- Set a player's Trust Score"))
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor graduate <player> <gray>- Force-graduate a sponsorship"))
            sender.sendMessage(plugin.mm.deserialize("<red>/sponsor reload <gray>- Reload config & restart web server"))
        }
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ): List<String>? {
        val admin = sender.hasPermission("trustsponsor.admin")
        return when (args.size) {
            1 -> buildList {
                addAll(listOf("gui", "vouch", "revoke", "status", "tree", "code", "web", "help"))
                if (admin) addAll(listOf("changesponsor", "whitelist", "penalize", "setscore", "graduate", "reload"))
            }.filter { it.startsWith(args[0], ignoreCase = true) }

            2 -> when (args[0].lowercase()) {
                "code", "referral" -> listOf("reset").filter { it.startsWith(args[1], ignoreCase = true) }
                "whitelist" -> if (admin) {
                    listOf("add", "remove", "list", "on", "off", "status").filter { it.startsWith(args[1], ignoreCase = true) }
                } else emptyList()
                "gui", "menu", "web", "reload", "help" -> emptyList()
                else -> null // default: online player names
            }

            3 -> when (args[0].lowercase()) {
                "penalize" -> PenaltySeverity.entries.map { it.name }.filter { it.startsWith(args[2], ignoreCase = true) }
                "whitelist" -> if (admin && args[1].lowercase() in listOf("add", "remove")) null else emptyList()
                "changesponsor" -> if (admin) null else emptyList()
                else -> emptyList()
            }

            else -> emptyList()
        }
    }
}
