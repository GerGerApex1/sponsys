package me.gergerapex1.sponsys.hook

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.service.PenaltySeverity
import org.bukkit.Bukkit
import space.arim.libertybans.api.ConsoleOperator
import space.arim.libertybans.api.LibertyBans
import space.arim.libertybans.api.PlayerOperator
import space.arim.libertybans.api.PlayerVictim
import space.arim.libertybans.api.PunishmentType
import space.arim.libertybans.api.event.PostPunishEvent
import space.arim.omnibus.events.EventConsumer
import space.arim.omnibus.events.ListenerPriorities
import space.arim.omnibus.events.RegisteredListener
import java.time.Duration
import java.util.UUID

class LibertyBansApiHandler(
    private val plugin: Sponsys,
    private val hook: LibertyBansHook
) {
    private var registration: RegisteredListener? = null
    private var libertyBans: LibertyBans? = null

    fun register(): Boolean {
        val reg = Bukkit.getServicesManager().getRegistration(LibertyBans::class.java)
        val lb = reg?.provider ?: return false
        this.libertyBans = lb

        val eventBus = lb.omnibus.eventBus
        this.registration = eventBus.registerListener(
            PostPunishEvent::class.java,
            ListenerPriorities.NORMAL,
            EventConsumer { event -> onPostPunish(event) }
        )
        return true
    }

    fun unregister() {
        val reg = registration
        if (reg != null) {
            libertyBans?.omnibus?.eventBus?.unregisterListener(reg)
            registration = null
        }
        libertyBans = null
    }

    private fun onPostPunish(event: PostPunishEvent) {
        val punishment = event.punishment
        val victim = punishment.victim
        if (victim !is PlayerVictim) return
        val victimUuid = victim.uuid

        // Prevent double deductions if Sponsys itself enacted this penalty
        if (hook.isSelfPenalized(victimUuid)) return

        val type = punishment.type
        val isPermanent = punishment.isPermanent

        val configKey = when (type) {
            PunishmentType.BAN -> if (isPermanent) "BAN_PERMANENT" else "BAN_TEMPORARY"
            PunishmentType.MUTE -> if (isPermanent) "MUTE_PERMANENT" else "MUTE_TEMPORARY"
            PunishmentType.WARN -> "WARN"
            PunishmentType.KICK -> "KICK"
            else -> return
        }

        val mappedSeverityStr = plugin.config.getString("libertybans.punishment-mapping.$configKey", "NONE")
        if (mappedSeverityStr.isNullOrBlank() || mappedSeverityStr.equals("NONE", ignoreCase = true)) return

        val severity = runCatching { PenaltySeverity.valueOf(mappedSeverityStr.uppercase()) }.getOrNull() ?: return
        val reason = punishment.reason?.takeIf { it.isNotBlank() } ?: "LibertyBans $type"
        val operatorName = punishment.operator.toString()

        // Sync back to main Bukkit thread
        Bukkit.getScheduler().runTask(plugin, Runnable {
            plugin.service.applyPenalty(
                offenderUuid = victimUuid,
                severity = severity,
                actor = "LibertyBans ($operatorName)",
                reason = reason,
                alreadyEnacted = true
            )
        })
    }

    fun enactPenalty(
        victimUuid: UUID,
        severity: PenaltySeverity,
        reason: String,
        actor: String
    ): Boolean {
        val lb = libertyBans ?: return false
        val drafter = lb.drafter
        val builder = drafter.draftBuilder()

        val type = when (severity) {
            PenaltySeverity.WARN -> PunishmentType.WARN
            PenaltySeverity.TEMPBAN, PenaltySeverity.PERMBAN -> PunishmentType.BAN
        }

        val operator = runCatching {
            val actorPlayer = Bukkit.getPlayerExact(actor)
            if (actorPlayer != null) {
                PlayerOperator.of(actorPlayer.uniqueId)
            } else {
                val actorUuid = runCatching { UUID.fromString(actor) }.getOrNull()
                if (actorUuid != null) PlayerOperator.of(actorUuid) else ConsoleOperator.INSTANCE
            }
        }.getOrDefault(ConsoleOperator.INSTANCE)

        builder.type(type)
            .victim(PlayerVictim.of(victimUuid))
            .operator(operator)
            .reason(reason)

        if (severity == PenaltySeverity.TEMPBAN) {
            val durationMinutes = plugin.config.getLong("settings.penalties.TEMPBAN.ban-duration-minutes", 4320L)
            builder.duration(Duration.ofMinutes(durationMinutes))
        }

        val draft = builder.build()
        draft.enactPunishment()
        return true
    }
}
