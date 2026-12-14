package me.gergerapex1.sponsys.database

import java.io.File
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types

/**
 * Result of migrating data from a SQLite `trustData.db` file into a MySQL / MariaDB database.
 */
sealed interface MigrationResult {
    data class Success(
        val profiles: Int,
        val sponsorships: Int,
        val referralCodes: Int,
        val pendingReferrals: Int,
        val auditLogs: Int,
        val whitelistEntries: Int,
        val durationMs: Long,
        val overwrite: Boolean
    ) : MigrationResult {
        val totalRows: Int
            get() = profiles + sponsorships + referralCodes + pendingReferrals + auditLogs + whitelistEntries
    }

    data class Failure(val reason: String) : MigrationResult
}

/**
 * Migrates all Sponsys tables (`player_trust`, `sponsorships`, `referral_codes`,
 * `pending_referrals`, `audit_logs`, `whitelist`) from a local SQLite database file to MySQL/MariaDB.
 *
 * Runs inside a single target transaction so any failure rolls back cleanly without leaving partial data.
 */
object DatabaseMigrator {

    private const val BATCH_SIZE = 500

    fun migrateSqliteToMysql(
        sqliteFile: File,
        mysqlUrl: String,
        mysqlUsername: String,
        mysqlPassword: String,
        actor: String = "CONSOLE",
        overwrite: Boolean = false,
        logInfo: (String) -> Unit = {},
        logError: (String) -> Unit = {}
    ): MigrationResult {
        if (!sqliteFile.isFile) {
            return MigrationResult.Failure("SQLite database file not found at '${sqliteFile.absolutePath}'.")
        }

        val trimmedUrl = mysqlUrl.trim()
        if (trimmedUrl.isEmpty()) {
            return MigrationResult.Failure(
                "MySQL JDBC URL is not configured! Set 'settings.database.url' (e.g. jdbc:mysql://localhost:3306/sponsys) in config.yml first."
            )
        }
        val lowerUrl = trimmedUrl.lowercase()
        if (!lowerUrl.startsWith("jdbc:mysql:") && !lowerUrl.startsWith("jdbc:mariadb:")) {
            return MigrationResult.Failure(
                "Invalid target JDBC URL '$trimmedUrl'. Must start with 'jdbc:mysql:' or 'jdbc:mariadb:'."
            )
        }

        val startTime = System.currentTimeMillis()

        val sqliteConnector = DatabaseConnector(
            DatabaseConfig(
                dataFolder = sqliteFile.parentFile ?: File("."),
                sqliteFileOverride = sqliteFile,
                logInfo = {},
                logError = logError
            )
        )
        val mysqlConnector = DatabaseConnector(
            DatabaseConfig(
                dataFolder = sqliteFile.parentFile ?: File("."),
                mysqlUrl = trimmedUrl,
                mysqlUsername = mysqlUsername,
                mysqlPassword = mysqlPassword,
                logInfo = {},
                logError = logError
            )
        )

        val sourceConn = sqliteConnector.connect(DatabaseMethod.SQLITE)
            ?: return MigrationResult.Failure("Could not open source SQLite database at '${sqliteFile.absolutePath}'.")

        val targetConn = try {
            mysqlConnector.connect(DatabaseMethod.MYSQL)
        } catch (t: Throwable) {
            sourceConn.closeQuietly()
            return MigrationResult.Failure("Failed to connect to MySQL: ${t.message}")
        }
        if (targetConn == null) {
            sourceConn.closeQuietly()
            return MigrationResult.Failure("Could not connect to target MySQL database. Check URL, username, and password in config.yml.")
        }

        return try {
            sourceConn.use { src ->
                targetConn.use { dst ->
                    // Use UTC session time zone on MySQL so SQLite UTC timestamps never hit local DST gaps
                    try {
                        dst.createStatement().use { it.execute("SET time_zone = '+00:00';") }
                    } catch (_: SQLException) {
                    }

                    ensureTargetSchema(dst, isMysql = true)
                    val result = copyAllTables(
                        src = src,
                        dst = dst,
                        overwrite = overwrite,
                        isMysqlTarget = true,
                        actor = actor,
                        sqliteSourceName = sqliteFile.name,
                        startTime = startTime
                    )
                    if (result is MigrationResult.Success) {
                        logInfo(
                            "Migrated ${result.totalRows} total row(s) from SQLite (${sqliteFile.name}) to MySQL in ${result.durationMs}ms " +
                                    "(overwrite=$overwrite)."
                        )
                    }
                    result
                }
            }
        } catch (e: Throwable) {
            logError("SQLite -> MySQL migration failed: ${e.message}")
            MigrationResult.Failure("Migration failed and was rolled back: ${e.message}")
        }
    }

    internal fun ensureTargetSchema(dst: Connection, isMysql: Boolean) {
        val autoIncPk = if (isMysql) "INT AUTO_INCREMENT PRIMARY KEY" else "INTEGER PRIMARY KEY AUTOINCREMENT"
        dst.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS player_trust (
                    uuid VARCHAR(36) PRIMARY KEY,
                    username VARCHAR(32) NOT NULL,
                    trust_score INT DEFAULT 10,
                    used_slots INT DEFAULT 0,
                    playtime_minutes INT DEFAULT 0
                );
                """.trimIndent()
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS sponsorships (
                    id $autoIncPk,
                    sponsor_uuid VARCHAR(36) NOT NULL,
                    sponsee_uuid VARCHAR(36) NOT NULL UNIQUE,
                    status VARCHAR(16) DEFAULT 'ACTIVE',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                );
                """.trimIndent()
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS referral_codes (
                    code VARCHAR(16) PRIMARY KEY,
                    owner_uuid VARCHAR(36) NOT NULL UNIQUE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                );
                """.trimIndent()
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS pending_referrals (
                    id $autoIncPk,
                    minecraft_username VARCHAR(32) NOT NULL,
                    minecraft_uuid VARCHAR(36),
                    sponsor_uuid VARCHAR(36) NOT NULL,
                    referral_code VARCHAR(16) NOT NULL,
                    discord_tag VARCHAR(64),
                    registration_ip VARCHAR(64),
                    status VARCHAR(16) DEFAULT 'PENDING',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    resolved_at TIMESTAMP NULL
                );
                """.trimIndent()
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS audit_logs (
                    id $autoIncPk,
                    actor VARCHAR(64) NOT NULL,
                    action VARCHAR(32) NOT NULL,
                    target VARCHAR(64),
                    details TEXT,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                );
                """.trimIndent()
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS whitelist (
                    uuid VARCHAR(36) PRIMARY KEY,
                    username VARCHAR(32) NOT NULL,
                    added_by VARCHAR(64) DEFAULT 'WEB',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                );
                """.trimIndent()
            )
            if (isMysql) {
                for (idxSql in listOf(
                    "CREATE INDEX idx_whitelist_username ON whitelist(username);",
                    "CREATE INDEX idx_sponsorships_sponsor ON sponsorships(sponsor_uuid);",
                    "CREATE INDEX idx_pending_name ON pending_referrals(minecraft_username);",
                    "CREATE INDEX idx_pending_sponsor ON pending_referrals(sponsor_uuid, status);"
                )) {
                    try {
                        stmt.execute(idxSql)
                    } catch (_: SQLException) {
                    }
                }
            }
        }
    }

    internal fun copyAllTables(
        src: Connection,
        dst: Connection,
        overwrite: Boolean,
        isMysqlTarget: Boolean,
        actor: String = "CONSOLE",
        sqliteSourceName: String = "trustData.db",
        startTime: Long = System.currentTimeMillis()
    ): MigrationResult {
        val prevAutoCommit = dst.autoCommit
        dst.autoCommit = false
        try {
            if (overwrite) {
                dst.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM whitelist")
                    stmt.executeUpdate("DELETE FROM pending_referrals")
                    stmt.executeUpdate("DELETE FROM referral_codes")
                    stmt.executeUpdate("DELETE FROM sponsorships")
                    stmt.executeUpdate("DELETE FROM player_trust")
                    stmt.executeUpdate("DELETE FROM audit_logs")
                }
            }

            val profilesCount = migrateProfiles(src, dst, isMysqlTarget)
            val sponsorshipsCount = migrateSponsorships(src, dst, isMysqlTarget, overwrite)
            val codesCount = migrateReferralCodes(src, dst, isMysqlTarget)
            val pendingCount = migratePendingReferrals(src, dst, isMysqlTarget)
            val auditCount = migrateAuditLogs(src, dst, isMysqlTarget)
            val whitelistCount = migrateWhitelist(src, dst, isMysqlTarget)

            // Record migration audit entry in target database
            val modeLabel = if (overwrite) "OVERWRITE" else "UPSERT"
            dst.prepareStatement(
                "INSERT INTO audit_logs (actor, action, target, details) VALUES (?, ?, ?, ?)"
            ).use { ps ->
                ps.setString(1, actor.take(64))
                ps.setString(2, "MIGRATE_DB")
                ps.setString(3, "MySQL")
                ps.setString(
                    4,
                    "SQLite ($sqliteSourceName) -> MySQL [$modeLabel]: profiles=$profilesCount, sponsorships=$sponsorshipsCount, " +
                            "whitelist=$whitelistCount, codes=$codesCount, referrals=$pendingCount, logs=$auditCount"
                )
                ps.executeUpdate()
            }

            dst.commit()
            val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
            return MigrationResult.Success(
                profiles = profilesCount,
                sponsorships = sponsorshipsCount,
                referralCodes = codesCount,
                pendingReferrals = pendingCount,
                auditLogs = auditCount,
                whitelistEntries = whitelistCount,
                durationMs = elapsed,
                overwrite = overwrite
            )
        } catch (e: Throwable) {
            try {
                dst.rollback()
            } catch (_: SQLException) {
            }
            throw e
        } finally {
            try {
                dst.autoCommit = prevAutoCommit
            } catch (_: SQLException) {
            }
        }
    }

    private fun migrateProfiles(src: Connection, dst: Connection, isMysqlTarget: Boolean): Int {
        if (!tableExists(src, "player_trust")) return 0
        val insertSql = if (isMysqlTarget) {
            """
            INSERT INTO player_trust (uuid, username, trust_score, used_slots, playtime_minutes)
            VALUES (?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                username = VALUES(username),
                trust_score = VALUES(trust_score),
                used_slots = VALUES(used_slots),
                playtime_minutes = VALUES(playtime_minutes)
            """.trimIndent()
        } else {
            """
            INSERT INTO player_trust (uuid, username, trust_score, used_slots, playtime_minutes)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(uuid) DO UPDATE SET
                username = excluded.username,
                trust_score = excluded.trust_score,
                used_slots = excluded.used_slots,
                playtime_minutes = excluded.playtime_minutes
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement("SELECT uuid, username, trust_score, used_slots, playtime_minutes FROM player_trust").use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement(insertSql).use { ins ->
                    while (rs.next()) {
                        ins.setString(1, rs.getString("uuid"))
                        ins.setString(2, rs.getString("username"))
                        ins.setInt(3, rs.getInt("trust_score"))
                        ins.setInt(4, rs.getInt("used_slots"))
                        ins.setInt(5, rs.getInt("playtime_minutes"))
                        ins.addBatch()
                        count++
                        if (count % BATCH_SIZE == 0) ins.executeBatch()
                    }
                    if (count % BATCH_SIZE != 0) ins.executeBatch()
                }
            }
        }
        return count
    }

    private fun migrateSponsorships(src: Connection, dst: Connection, isMysqlTarget: Boolean, overwrite: Boolean): Int {
        if (!tableExists(src, "sponsorships")) return 0
        // Key by sponsee_uuid (which has a UNIQUE constraint) to prevent id-vs-sponsee_uuid collisions during upsert.
        val insertSql = if (overwrite) {
            "INSERT INTO sponsorships (id, sponsor_uuid, sponsee_uuid, status, created_at) VALUES (?, ?, ?, ?, ?)"
        } else if (isMysqlTarget) {
            """
            INSERT INTO sponsorships (sponsor_uuid, sponsee_uuid, status, created_at)
            VALUES (?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON DUPLICATE KEY UPDATE
                sponsor_uuid = VALUES(sponsor_uuid),
                status = VALUES(status),
                created_at = VALUES(created_at)
            """.trimIndent()
        } else {
            """
            INSERT INTO sponsorships (sponsor_uuid, sponsee_uuid, status, created_at)
            VALUES (?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT(sponsee_uuid) DO UPDATE SET
                sponsor_uuid = excluded.sponsor_uuid,
                status = excluded.status,
                created_at = excluded.created_at
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement("SELECT id, sponsor_uuid, sponsee_uuid, status, created_at FROM sponsorships ORDER BY id ASC").use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement(insertSql).use { ins ->
                    while (rs.next()) {
                        val createdAt = rs.getString("created_at")?.takeIf { it.isNotBlank() }
                        if (overwrite) {
                            ins.setInt(1, rs.getInt("id"))
                            ins.setString(2, rs.getString("sponsor_uuid"))
                            ins.setString(3, rs.getString("sponsee_uuid"))
                            ins.setString(4, rs.getString("status") ?: "ACTIVE")
                            ins.setNullableTimestampString(5, createdAt)
                        } else {
                            ins.setString(1, rs.getString("sponsor_uuid"))
                            ins.setString(2, rs.getString("sponsee_uuid"))
                            ins.setString(3, rs.getString("status") ?: "ACTIVE")
                            ins.setNullableTimestampString(4, createdAt)
                        }
                        ins.addBatch()
                        count++
                        if (count % BATCH_SIZE == 0) ins.executeBatch()
                    }
                    if (count % BATCH_SIZE != 0) ins.executeBatch()
                }
            }
        }
        return count
    }

    private fun migrateReferralCodes(src: Connection, dst: Connection, isMysqlTarget: Boolean): Int {
        if (!tableExists(src, "referral_codes")) return 0
        val insertSql = if (isMysqlTarget) {
            """
            INSERT INTO referral_codes (code, owner_uuid, created_at)
            VALUES (?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON DUPLICATE KEY UPDATE
                owner_uuid = VALUES(owner_uuid),
                created_at = VALUES(created_at)
            """.trimIndent()
        } else {
            """
            INSERT INTO referral_codes (code, owner_uuid, created_at)
            VALUES (?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT(code) DO UPDATE SET
                owner_uuid = excluded.owner_uuid,
                created_at = excluded.created_at
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement("SELECT code, owner_uuid, created_at FROM referral_codes").use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement("DELETE FROM referral_codes WHERE owner_uuid = ? AND code != ?").use { cleanup ->
                    dst.prepareStatement(insertSql).use { ins ->
                        while (rs.next()) {
                            val code = rs.getString("code")
                            val ownerUuid = rs.getString("owner_uuid")
                            val createdAt = rs.getString("created_at")?.takeIf { it.isNotBlank() }

                            cleanup.setString(1, ownerUuid)
                            cleanup.setString(2, code)
                            cleanup.executeUpdate()

                            ins.setString(1, code)
                            ins.setString(2, ownerUuid)
                            ins.setNullableTimestampString(3, createdAt)
                            ins.executeUpdate()
                            count++
                        }
                    }
                }
            }
        }
        return count
    }

    private fun migratePendingReferrals(src: Connection, dst: Connection, isMysqlTarget: Boolean): Int {
        if (!tableExists(src, "pending_referrals")) return 0
        val insertSql = if (isMysqlTarget) {
            """
            INSERT INTO pending_referrals (
                id, minecraft_username, minecraft_uuid, sponsor_uuid, referral_code,
                discord_tag, registration_ip, status, created_at, resolved_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP), ?)
            ON DUPLICATE KEY UPDATE
                minecraft_username = VALUES(minecraft_username),
                minecraft_uuid = VALUES(minecraft_uuid),
                sponsor_uuid = VALUES(sponsor_uuid),
                referral_code = VALUES(referral_code),
                discord_tag = VALUES(discord_tag),
                registration_ip = VALUES(registration_ip),
                status = VALUES(status),
                created_at = VALUES(created_at),
                resolved_at = VALUES(resolved_at)
            """.trimIndent()
        } else {
            """
            INSERT INTO pending_referrals (
                id, minecraft_username, minecraft_uuid, sponsor_uuid, referral_code,
                discord_tag, registration_ip, status, created_at, resolved_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP), ?)
            ON CONFLICT(id) DO UPDATE SET
                minecraft_username = excluded.minecraft_username,
                minecraft_uuid = excluded.minecraft_uuid,
                sponsor_uuid = excluded.sponsor_uuid,
                referral_code = excluded.referral_code,
                discord_tag = excluded.discord_tag,
                registration_ip = excluded.registration_ip,
                status = excluded.status,
                created_at = excluded.created_at,
                resolved_at = excluded.resolved_at
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement(
            """
            SELECT id, minecraft_username, minecraft_uuid, sponsor_uuid, referral_code,
                   discord_tag, registration_ip, status, created_at, resolved_at
            FROM pending_referrals ORDER BY id ASC
            """.trimIndent()
        ).use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement(insertSql).use { ins ->
                    while (rs.next()) {
                        ins.setInt(1, rs.getInt("id"))
                        ins.setString(2, rs.getString("minecraft_username"))
                        ins.setString(3, rs.getString("minecraft_uuid"))
                        ins.setString(4, rs.getString("sponsor_uuid"))
                        ins.setString(5, rs.getString("referral_code"))
                        ins.setString(6, rs.getString("discord_tag"))
                        ins.setString(7, rs.getString("registration_ip"))
                        ins.setString(8, rs.getString("status") ?: "PENDING")
                        ins.setNullableTimestampString(9, rs.getString("created_at")?.takeIf { it.isNotBlank() })
                        ins.setNullableTimestampString(10, rs.getString("resolved_at")?.takeIf { it.isNotBlank() })
                        ins.addBatch()
                        count++
                        if (count % BATCH_SIZE == 0) ins.executeBatch()
                    }
                    if (count % BATCH_SIZE != 0) ins.executeBatch()
                }
            }
        }
        return count
    }

    private fun migrateAuditLogs(src: Connection, dst: Connection, isMysqlTarget: Boolean): Int {
        if (!tableExists(src, "audit_logs")) return 0
        val insertSql = if (isMysqlTarget) {
            """
            INSERT INTO audit_logs (id, actor, action, target, details, created_at)
            VALUES (?, ?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON DUPLICATE KEY UPDATE
                actor = VALUES(actor),
                action = VALUES(action),
                target = VALUES(target),
                details = VALUES(details),
                created_at = VALUES(created_at)
            """.trimIndent()
        } else {
            """
            INSERT INTO audit_logs (id, actor, action, target, details, created_at)
            VALUES (?, ?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT(id) DO UPDATE SET
                actor = excluded.actor,
                action = excluded.action,
                target = excluded.target,
                details = excluded.details,
                created_at = excluded.created_at
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement("SELECT id, actor, action, target, details, created_at FROM audit_logs ORDER BY id ASC").use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement(insertSql).use { ins ->
                    while (rs.next()) {
                        ins.setInt(1, rs.getInt("id"))
                        ins.setString(2, rs.getString("actor"))
                        ins.setString(3, rs.getString("action"))
                        ins.setString(4, rs.getString("target"))
                        ins.setString(5, rs.getString("details"))
                        ins.setNullableTimestampString(6, rs.getString("created_at")?.takeIf { it.isNotBlank() })
                        ins.addBatch()
                        count++
                        if (count % BATCH_SIZE == 0) ins.executeBatch()
                    }
                    if (count % BATCH_SIZE != 0) ins.executeBatch()
                }
            }
        }
        return count
    }

    private fun migrateWhitelist(src: Connection, dst: Connection, isMysqlTarget: Boolean): Int {
        if (!tableExists(src, "whitelist")) return 0
        val insertSql = if (isMysqlTarget) {
            """
            INSERT INTO whitelist (uuid, username, added_by, created_at)
            VALUES (?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON DUPLICATE KEY UPDATE
                username = VALUES(username),
                added_by = VALUES(added_by),
                created_at = VALUES(created_at)
            """.trimIndent()
        } else {
            """
            INSERT INTO whitelist (uuid, username, added_by, created_at)
            VALUES (?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT(uuid) DO UPDATE SET
                username = excluded.username,
                added_by = excluded.added_by,
                created_at = excluded.created_at
            """.trimIndent()
        }

        var count = 0
        src.prepareStatement("SELECT uuid, username, added_by, created_at FROM whitelist").use { sel ->
            sel.executeQuery().use { rs ->
                dst.prepareStatement("DELETE FROM whitelist WHERE LOWER(username) = LOWER(?) AND uuid != ?").use { cleanup ->
                    dst.prepareStatement(insertSql).use { ins ->
                        while (rs.next()) {
                            val uuid = rs.getString("uuid")
                            val username = rs.getString("username")
                            val addedBy = rs.getString("added_by") ?: "WEB"
                            val createdAt = rs.getString("created_at")?.takeIf { it.isNotBlank() }

                            cleanup.setString(1, username)
                            cleanup.setString(2, uuid)
                            cleanup.executeUpdate()

                            ins.setString(1, uuid)
                            ins.setString(2, username)
                            ins.setString(3, addedBy)
                            ins.setNullableTimestampString(4, createdAt)
                            ins.executeUpdate()
                            count++
                        }
                    }
                }
            }
        }
        return count
    }

    private fun tableExists(sqliteConn: Connection, tableName: String): Boolean {
        sqliteConn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1").use { ps ->
            ps.setString(1, tableName)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }

    private fun java.sql.PreparedStatement.setNullableTimestampString(index: Int, value: String?) {
        if (value == null) {
            setNull(index, Types.VARCHAR)
        } else {
            setString(index, value)
        }
    }

    private fun Connection.closeQuietly() {
        try {
            if (!isClosed) close()
        } catch (_: SQLException) {
        }
    }
}
