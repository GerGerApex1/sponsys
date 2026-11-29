package me.gergerapex1.sponsys.hook

import me.gergerapex1.sponsys.Sponsys
import me.gergerapex1.sponsys.service.PenaltySeverity
import org.bukkit.Bukkit
import org.bukkit.scheduler.BukkitTask
import java.nio.ByteBuffer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID

class LibertyBansDbSync(
    private val plugin: Sponsys,
    private val hook: LibertyBansHook
) {
    private var task: BukkitTask? = null
    private var lastCheckedId: Long = -1L

    private val tablePrefix: String
        get() = plugin.config.getString("libertybans.database-sync.table-prefix", "libertybans_") ?: "libertybans_"

    fun start() {
        val intervalSeconds = plugin.config.getLong("libertybans.database-sync.interval-seconds", 30L).coerceAtLeast(5L)
        val ticks = intervalSeconds * 20L

        // Initialize lastCheckedId asynchronously
        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            initializeLastCheckedId()
        })

        task = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, Runnable {
            pollNewPunishments()
        }, ticks, ticks)
    }

    fun stop() {
        task?.cancel()
        task = null
    }

    private fun getConnection(): Connection? {
        val customUrl = plugin.config.getString("libertybans.database-sync.url").orEmpty()
        val customUser = plugin.config.getString("libertybans.database-sync.username").orEmpty()
        val customPass = plugin.config.getString("libertybans.database-sync.password").orEmpty()

        if (customUrl.isNotBlank()) {
            return runCatching {
                DriverManager.getConnection(customUrl, customUser, customPass)
            }.getOrElse {
                plugin.logger.warning("Failed to connect to LibertyBans custom database: ${it.message}")
                null
            }
        }

        // Fall back to main Sponsys MySQL database if configured
        val defaultUrl = plugin.config.getString("settings.database.url").orEmpty()
        val defaultUser = plugin.config.getString("settings.database.username").orEmpty()
        val defaultPass = plugin.config.getString("settings.database.password").orEmpty()

        if (defaultUrl.isNotBlank() && (defaultUrl.startsWith("jdbc:mysql:") || defaultUrl.startsWith("jdbc:mariadb:"))) {
            return runCatching {
                DriverManager.getConnection(defaultUrl, defaultUser, defaultPass)
            }.getOrElse {
                plugin.logger.warning("Failed to connect to LibertyBans default database: ${it.message}")
                null
            }
        }

        return null
    }

    private fun initializeLastCheckedId() {
        val conn = getConnection() ?: return
        conn.use { c ->
            val sql = "SELECT MAX(id) FROM ${tablePrefix}punishments"
            try {
                c.createStatement().use { stmt ->
                    val rs = stmt.executeQuery(sql)
                    if (rs.next()) {
                        lastCheckedId = rs.getLong(1)
                        plugin.logger.info("LibertyBans DB Sync initialized at punishment ID: $lastCheckedId")
                    }
                }
            } catch (t: Throwable) {
                plugin.logger.warning("Could not initialize LibertyBans DB Sync table check: ${t.message}")
            }
        }
    }

    fun pollNewPunishments() {
        if (lastCheckedId < 0) return
        val conn = getConnection() ?: return
        conn.use { c ->
            val sql = "SELECT id, victim_uuid, type, end, reason FROM ${tablePrefix}punishments WHERE id > ? ORDER BY id ASC LIMIT 50"
            try {
                c.prepareStatement(sql).use { stmt ->
                    stmt.setLong(1, lastCheckedId)
                    val rs = stmt.executeQuery()
                    while (rs.next()) {
                        val id = rs.getLong("id")
                        if (id > lastCheckedId) {
                            lastCheckedId = id
                        }
                        processPunishmentRow(rs)
                    }
                }
            } catch (t: Throwable) {
                plugin.logger.warning("Error polling LibertyBans punishments: ${t.message}")
            }
        }
    }

    fun checkPlayerPunishmentAsync(uuid: UUID) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            val conn = getConnection() ?: return@Runnable
            conn.use { c ->
                val sql = "SELECT id, victim_uuid, type, end, reason FROM ${tablePrefix}punishments WHERE victim_uuid = ? ORDER BY id DESC LIMIT 1"
                try {
                    c.prepareStatement(sql).use { stmt ->
                        stmt.setBytes(1, uuidToBytes(uuid))
                        val rs = stmt.executeQuery()
                        if (rs.next()) {
                            val id = rs.getLong("id")
                            if (id > lastCheckedId) {
                                lastCheckedId = id
                                processPunishmentRow(rs)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    plugin.logger.warning("Error checking player punishment for $uuid: ${t.message}")
                }
            }
        })
    }

    private fun processPunishmentRow(rs: ResultSet) {
        val victimUuid = readUuid(rs, "victim_uuid") ?: return
        if (hook.isSelfPenalized(victimUuid)) return

        val typeInt = rs.getInt("type")
        val endTime = rs.getLong("end")
        val isPermanent = rs.wasNull() || endTime <= 0L
        val reason = rs.getString("reason") ?: "LibertyBans Punishment"

        // Type: 0 = BAN, 1 = MUTE, 2 = WARN, 3 = KICK
        val configKey = when (typeInt) {
            0 -> if (isPermanent) "BAN_PERMANENT" else "BAN_TEMPORARY"
            1 -> if (isPermanent) "MUTE_PERMANENT" else "MUTE_TEMPORARY"
            2 -> "WARN"
            3 -> "KICK"
            else -> return
        }

        val mappedSeverityStr = plugin.config.getString("libertybans.punishment-mapping.$configKey", "NONE")
        if (mappedSeverityStr.equals("NONE", ignoreCase = true)) return

        val severity = runCatching { PenaltySeverity.valueOf(mappedSeverityStr!!.uppercase()) }.getOrNull() ?: return

        // Dispatch penalty on server thread
        Bukkit.getScheduler().runTask(plugin, Runnable {
            plugin.service.applyPenalty(
                offenderUuid = victimUuid,
                severity = severity,
                actor = "LibertyBans (Proxy DB)",
                reason = reason,
                alreadyEnacted = true
            )
        })
    }

    private fun readUuid(rs: ResultSet, column: String): UUID? {
        val raw = rs.getObject(column) ?: return null
        return when (raw) {
            is ByteArray -> bytesToUuid(raw)
            is String -> runCatching { UUID.fromString(raw) }.getOrNull()
            else -> null
        }
    }

    private fun bytesToUuid(bytes: ByteArray): UUID {
        if (bytes.size != 16) throw IllegalArgumentException("Invalid UUID byte array length: ${bytes.size}")
        val bb = ByteBuffer.wrap(bytes)
        return UUID(bb.long, bb.long)
    }

    private fun uuidToBytes(uuid: UUID): ByteArray {
        val bb = ByteBuffer.allocate(16)
        bb.putLong(uuid.mostSignificantBits)
        bb.putLong(uuid.leastSignificantBits)
        return bb.array()
    }
}
