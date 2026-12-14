package me.gergerapex1.sponsys.database

import me.gergerapex1.sponsys.database.data.AuditLog
import me.gergerapex1.sponsys.database.data.PendingReferral
import me.gergerapex1.sponsys.database.data.PlayerOverview
import me.gergerapex1.sponsys.database.data.SponseeEntry
import me.gergerapex1.sponsys.database.data.Sponsorship
import me.gergerapex1.sponsys.database.data.TrustProfile
import me.gergerapex1.sponsys.database.data.WhitelistEntry
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID

/**
 * All access goes through a single JDBC connection guarded by @Synchronized, so it is safe to call
 * from the main thread, the async playtime timer and the web server worker threads alike.
 */
class DatabaseManager(private var dbConfig: DatabaseConfig) {

    private var connection: Connection? = null
    private var isMysql: Boolean = false
    private var initialized: Boolean = false
    private val random = SecureRandom()

    val isConnected: Boolean
        @Synchronized get() = connection?.let { runCatching { !it.isClosed }.getOrDefault(false) } == true

    val isUsingMysql: Boolean
        @Synchronized get() = isMysql

    @Synchronized
    fun reconfigureAndReconnect(newConfig: DatabaseConfig) {
        close()
        initialized = false
        dbConfig = newConfig
        initialize()
    }

    @Synchronized
    fun checkpointSqliteIfActive() {
        if (isMysql) return
        try {
            connection?.takeIf { !it.isClosed }?.createStatement()?.use { stmt ->
                stmt.execute("PRAGMA wal_checkpoint(PASSIVE);")
            }
        } catch (_: SQLException) {
        }
    }

    private fun sqlMax(a: String, b: String): String = if (isMysql) "GREATEST($a, $b)" else "MAX($a, $b)"
    private fun sqlMin(a: String, b: String): String = if (isMysql) "LEAST($a, $b)" else "MIN($a, $b)"

    private fun conn(): Connection? {
        val current = connection
        if (current != null) {
            val alive = runCatching { !current.isClosed && (!isMysql || current.isValid(2)) }.getOrDefault(false)
            if (alive) return current
        }
        if (initialized) {
            val mode = if (isMysql) DatabaseMethod.MYSQL else DatabaseMethod.SQLITE
            connection = DatabaseConnector(dbConfig).connect(mode)
        }
        return connection
    }

    @Synchronized
    fun initialize() {
        val dbUrl = dbConfig.mysqlUrl.trim()
        val mode = if (dbUrl.isNotBlank()) DatabaseMethod.MYSQL else DatabaseMethod.SQLITE
        isMysql = (mode == DatabaseMethod.MYSQL)
        connection = DatabaseConnector(dbConfig).connect(mode)
        if (connection == null) {
            dbConfig.logError("Database connection could not be established! The plugin will not function correctly.")
            return
        }
        initialized = true

        val autoIncPk = if (isMysql) "INT AUTO_INCREMENT PRIMARY KEY" else "INTEGER PRIMARY KEY AUTOINCREMENT"
        val insertIgnore = if (isMysql) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"

        connection?.createStatement()?.use { stmt ->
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
            } else {
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_whitelist_username ON whitelist(username COLLATE NOCASE);")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_sponsorships_sponsor ON sponsorships(sponsor_uuid);")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_pending_name ON pending_referrals(minecraft_username COLLATE NOCASE);")
                stmt.execute("CREATE INDEX IF NOT EXISTS idx_pending_sponsor ON pending_referrals(sponsor_uuid, status);")
            }
            // Seed whitelist once on initial migration if whitelist is empty and no whitelist actions have been logged yet
            stmt.execute(
                """
                $insertIgnore whitelist (uuid, username, added_by)
                SELECT uuid, username, 'LEGACY' FROM player_trust
                WHERE NOT EXISTS (SELECT 1 FROM whitelist)
                  AND NOT EXISTS (SELECT 1 FROM audit_logs WHERE action LIKE 'WHITELIST_%');
                """.trimIndent()
            )
        }
    }

    // ------------------------------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------------------------------

    @Synchronized
    fun ensureProfile(uuid: UUID, username: String) {
        val sql = if (isMysql) {
            """
            INSERT INTO player_trust (uuid, username, trust_score, used_slots, playtime_minutes)
            VALUES (?, ?, 10, 0, 0)
            ON DUPLICATE KEY UPDATE username = VALUES(username);
            """.trimIndent()
        } else {
            """
            INSERT INTO player_trust (uuid, username, trust_score, used_slots, playtime_minutes)
            VALUES (?, ?, 10, 0, 0)
            ON CONFLICT(uuid) DO UPDATE SET username = excluded.username;
            """.trimIndent()
        }
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, uuid.toString())
                ps.setString(2, username)
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun getProfile(uuid: UUID): TrustProfile? {
        val sql = "SELECT * FROM player_trust WHERE uuid = ?"
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, uuid.toString())
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        return readProfile(rs)
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    @Synchronized
    fun getProfileByName(name: String, altNames: Collection<String> = emptyList()): TrustProfile? {
        val candidates = buildNameCandidates(name, altNames)
        if (candidates.isEmpty()) return null
        val sql = "SELECT * FROM player_trust WHERE LOWER(username) = LOWER(?)"
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                for (candidate in candidates) {
                    ps.setString(1, candidate)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            return readProfile(rs)
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    /** Resolves either a dashed UUID string or a username (including Floodgate prefix variants). */
    fun findProfile(uuidOrName: String, altNames: Collection<String> = emptyList()): TrustProfile? {
        val asUuid = runCatching { UUID.fromString(uuidOrName) }.getOrNull()
        return if (asUuid != null) getProfile(asUuid) else getProfileByName(uuidOrName, altNames)
    }

    /** Every player joined with their sponsor (if any) and number of sponsees. Used by the web API. */
    @Synchronized
    fun getAllPlayerOverviews(): List<PlayerOverview> {
        val list = mutableListOf<PlayerOverview>()
        val sql = """
            SELECT p.*, s.sponsor_uuid AS sponsor_uuid, s.status AS sponsorship_status, sp.username AS sponsor_name,
                   (SELECT COUNT(*) FROM sponsorships c WHERE c.sponsor_uuid = p.uuid) AS sponsee_count
            FROM player_trust p
            LEFT JOIN sponsorships s ON s.sponsee_uuid = p.uuid
            LEFT JOIN player_trust sp ON sp.uuid = s.sponsor_uuid
            ORDER BY p.trust_score DESC, LOWER(p.username) ASC
        """.trimIndent()
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            PlayerOverview(
                                profile = readProfile(rs),
                                sponsorUuid = rs.getString("sponsor_uuid")?.let(UUID::fromString),
                                sponsorName = rs.getString("sponsor_name"),
                                sponsorshipStatus = rs.getString("sponsorship_status"),
                                sponseeCount = rs.getInt("sponsee_count")
                            )
                        )
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    // ------------------------------------------------------------------------------------------
    // Sponsorships
    // ------------------------------------------------------------------------------------------

    @Synchronized
    fun createSponsorship(sponsorUuid: UUID, sponseeUuid: UUID): Boolean {
        if (getSponsorshipBySponsee(sponseeUuid) != null) return false
        val conn = conn() ?: return false

        return try {
            conn.autoCommit = false
            try {
                conn.prepareStatement("INSERT INTO sponsorships (sponsor_uuid, sponsee_uuid, status) VALUES (?, ?, 'ACTIVE')").use { ps1 ->
                    ps1.setString(1, sponsorUuid.toString())
                    ps1.setString(2, sponseeUuid.toString())
                    ps1.executeUpdate()
                }
                conn.prepareStatement("UPDATE player_trust SET used_slots = used_slots + 1 WHERE uuid = ?").use { ps2 ->
                    ps2.setString(1, sponsorUuid.toString())
                    ps2.executeUpdate()
                }
                conn.prepareStatement("UPDATE player_trust SET trust_score = ${sqlMax("trust_score", "25")} WHERE uuid = ?").use { ps3 ->
                    ps3.setString(1, sponseeUuid.toString())
                    ps3.executeUpdate()
                }
                conn.commit()
                true
            } catch (ex: SQLException) {
                conn.rollback()
                false
            } finally {
                conn.autoCommit = true
            }
        } catch (e: SQLException) {
            e.printStackTrace()
            false
        }
    }

    @Synchronized
    fun revokeSponsorship(sponsorUuid: UUID, sponseeUuid: UUID): Boolean {
        val s = getSponsorshipBySponsee(sponseeUuid) ?: return false
        if (s.sponsorUuid != sponsorUuid || s.status != "ACTIVE") return false

        return try {
            conn()?.prepareStatement("DELETE FROM sponsorships WHERE id = ?")?.use { ps1 ->
                ps1.setInt(1, s.id)
                ps1.executeUpdate()
            }
            conn()?.prepareStatement("UPDATE player_trust SET used_slots = ${sqlMax("0", "used_slots - 1")} WHERE uuid = ?")?.use { ps2 ->
                ps2.setString(1, sponsorUuid.toString())
                ps2.executeUpdate()
            }
            conn()?.prepareStatement("UPDATE player_trust SET trust_score = 10 WHERE uuid = ?")?.use { ps3 ->
                ps3.setString(1, sponseeUuid.toString())
                ps3.executeUpdate()
            }
            true
        } catch (e: SQLException) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Staff-initiated removal of a sponsorship regardless of who the sponsor is.
     * - ACTIVE / PENALIZED rows still occupy a sponsor slot, so the slot is refunded.
     * - ACTIVE sponsees are placed back on probation (score capped at 10).
     * - GRADUATED rows are simply unlinked (slot was already refunded on graduation).
     * Returns the removed sponsorship, or null if none existed.
     */
    @Synchronized
    fun forceRevokeSponsorship(sponseeUuid: UUID): Sponsorship? {
        val s = getSponsorshipBySponsee(sponseeUuid) ?: return null
        return try {
            conn()?.prepareStatement("DELETE FROM sponsorships WHERE id = ?")?.use { ps ->
                ps.setInt(1, s.id)
                ps.executeUpdate()
            }
            if (s.status == "ACTIVE" || s.status == "PENALIZED") {
                conn()?.prepareStatement("UPDATE player_trust SET used_slots = ${sqlMax("0", "used_slots - 1")} WHERE uuid = ?")?.use { ps ->
                    ps.setString(1, s.sponsorUuid.toString())
                    ps.executeUpdate()
                }
            }
            if (s.status == "ACTIVE") {
                conn()?.prepareStatement("UPDATE player_trust SET trust_score = ${sqlMin("trust_score", "10")} WHERE uuid = ?")?.use { ps ->
                    ps.setString(1, sponseeUuid.toString())
                    ps.executeUpdate()
                }
            }
            s
        } catch (e: SQLException) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Changes or assigns a sponsee's sponsor to [newSponsorUuid].
     * Refunds the old sponsor's slot (if ACTIVE or PENALIZED) and increments the new sponsor's slot.
     */
    @Synchronized
    fun changeSponsor(sponseeUuid: UUID, newSponsorUuid: UUID): Sponsorship? {
        val conn = conn() ?: return null
        val current = getSponsorshipBySponsee(sponseeUuid)
        return try {
            conn.autoCommit = false
            try {
                if (current != null) {
                    if (current.status == "ACTIVE" || current.status == "PENALIZED") {
                        conn.prepareStatement("UPDATE player_trust SET used_slots = ${sqlMax("0", "used_slots - 1")} WHERE uuid = ?").use { ps ->
                            ps.setString(1, current.sponsorUuid.toString())
                            ps.executeUpdate()
                        }
                    }
                    conn.prepareStatement("UPDATE sponsorships SET sponsor_uuid = ?, status = 'ACTIVE' WHERE id = ?").use { ps ->
                        ps.setString(1, newSponsorUuid.toString())
                        ps.setInt(2, current.id)
                        ps.executeUpdate()
                    }
                } else {
                    conn.prepareStatement("INSERT INTO sponsorships (sponsor_uuid, sponsee_uuid, status) VALUES (?, ?, 'ACTIVE')").use { ps ->
                        ps.setString(1, newSponsorUuid.toString())
                        ps.setString(2, sponseeUuid.toString())
                        ps.executeUpdate()
                    }
                }

                conn.prepareStatement("UPDATE player_trust SET used_slots = used_slots + 1 WHERE uuid = ?").use { ps ->
                    ps.setString(1, newSponsorUuid.toString())
                    ps.executeUpdate()
                }

                conn.prepareStatement("UPDATE player_trust SET trust_score = ${sqlMax("trust_score", "25")} WHERE uuid = ?").use { ps ->
                    ps.setString(1, sponseeUuid.toString())
                    ps.executeUpdate()
                }

                conn.commit()
                current ?: getSponsorshipBySponsee(sponseeUuid)
            } catch (ex: SQLException) {
                conn.rollback()
                ex.printStackTrace()
                null
            } finally {
                conn.autoCommit = true
            }
        } catch (e: SQLException) {
            e.printStackTrace()
            null
        }
    }

    @Synchronized
    fun getSponsorshipBySponsee(sponseeUuid: UUID): Sponsorship? {
        val sql = "SELECT * FROM sponsorships WHERE sponsee_uuid = ?"
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, sponseeUuid.toString())
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        return readSponsorship(rs)
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    @Synchronized
    fun getAllSponsorships(): List<Sponsorship> {
        val list = mutableListOf<Sponsorship>()
        try {
            conn()?.prepareStatement("SELECT * FROM sponsorships ORDER BY created_at ASC")?.use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readSponsorship(rs))
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    /** All sponsees of a sponsor with their profiles, ACTIVE first, then PENALIZED, then GRADUATED. */
    @Synchronized
    fun getSponsees(sponsorUuid: UUID): List<SponseeEntry> {
        val list = mutableListOf<SponseeEntry>()
        val sql = """
            SELECT s.id, s.sponsor_uuid, s.sponsee_uuid, s.status, s.created_at,
                   p.uuid, p.username, p.trust_score, p.used_slots, p.playtime_minutes
            FROM sponsorships s
            JOIN player_trust p ON s.sponsee_uuid = p.uuid
            WHERE s.sponsor_uuid = ?
            ORDER BY CASE s.status WHEN 'ACTIVE' THEN 0 WHEN 'PENALIZED' THEN 1 ELSE 2 END, s.created_at DESC
        """.trimIndent()
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, sponsorUuid.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(SponseeEntry(readSponsorship(rs), readProfile(rs)))
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    @Synchronized
    fun getSponseeNames(sponsorUuid: UUID): List<String> {
        val list = mutableListOf<String>()
        val sql = """
            SELECT p.username, s.status FROM sponsorships s
            JOIN player_trust p ON s.sponsee_uuid = p.uuid
            WHERE s.sponsor_uuid = ?
        """.trimIndent()
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, sponsorUuid.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add("${rs.getString("username")} (${rs.getString("status")})")
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    @Synchronized
    fun getTrustChainUpwards(targetUuid: UUID): List<String> {
        val chain = mutableListOf<String>()
        var current: UUID? = targetUuid
        var depth = 0
        while (current != null && depth < 10) {
            val profile = getProfile(current) ?: break
            chain.add(0, "${profile.username} [${profile.trustScore}]")
            val s = getSponsorshipBySponsee(current)
            current = s?.sponsorUuid
            depth++
        }
        return chain
    }

    @Synchronized
    fun adjustTrustScore(uuid: UUID, delta: Int) {
        val clampedExpr = sqlMax("0", sqlMin("100", "trust_score + ?"))
        val sql = "UPDATE player_trust SET trust_score = $clampedExpr WHERE uuid = ?"
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setInt(1, delta)
                ps.setString(2, uuid.toString())
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun setTrustScore(uuid: UUID, score: Int) {
        val clampedExpr = sqlMax("0", sqlMin("100", "?"))
        val sql = "UPDATE player_trust SET trust_score = $clampedExpr WHERE uuid = ?"
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setInt(1, score)
                ps.setString(2, uuid.toString())
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun incrementPlaytime(uuid: UUID): Int {
        try {
            conn()?.prepareStatement("UPDATE player_trust SET playtime_minutes = playtime_minutes + 1 WHERE uuid = ?")?.use { ps ->
                ps.setString(1, uuid.toString())
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return getProfile(uuid)?.playtimeMinutes ?: 0
    }

    @Synchronized
    fun checkAndGraduate(sponseeUuid: UUID, currentPlaytime: Int, requiredPlaytime: Int): UUID? {
        if (currentPlaytime < requiredPlaytime) return null
        val s = getSponsorshipBySponsee(sponseeUuid) ?: return null
        if (s.status != "ACTIVE") return null
        return graduate(s)
    }

    /** Staff-forced graduation, skipping the playtime requirement. Returns the sponsor UUID on success. */
    @Synchronized
    fun forceGraduate(sponseeUuid: UUID): UUID? {
        val s = getSponsorshipBySponsee(sponseeUuid) ?: return null
        if (s.status != "ACTIVE") return null
        return graduate(s)
    }

    private fun graduate(s: Sponsorship): UUID? {
        return try {
            conn()?.prepareStatement("UPDATE sponsorships SET status = 'GRADUATED' WHERE id = ?")?.use { ps1 ->
                ps1.setInt(1, s.id)
                ps1.executeUpdate()
            }
            val slotsExpr = sqlMax("0", "used_slots - 1")
            val scoreExpr = sqlMin("100", "trust_score + 10")
            conn()?.prepareStatement("UPDATE player_trust SET used_slots = $slotsExpr, trust_score = $scoreExpr WHERE uuid = ?")?.use { ps2 ->
                ps2.setString(1, s.sponsorUuid.toString())
                ps2.executeUpdate()
            }
            s.sponsorUuid
        } catch (e: SQLException) {
            e.printStackTrace()
            null
        }
    }

    @Synchronized
    fun markSponsorshipPenalized(id: Int) {
        try {
            conn()?.prepareStatement("UPDATE sponsorships SET status = 'PENALIZED' WHERE id = ?")?.use { ps ->
                ps.setInt(1, id)
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    // ------------------------------------------------------------------------------------------
    // Referral codes
    // ------------------------------------------------------------------------------------------

    /** Returns the player's existing referral code if one was already issued, or null. */
    @Synchronized
    fun getReferralCode(ownerUuid: UUID): String? {
        try {
            conn()?.prepareStatement("SELECT code FROM referral_codes WHERE owner_uuid = ?")?.use { ps ->
                ps.setString(1, ownerUuid.toString())
                ps.executeQuery().use { rs -> if (rs.next()) return rs.getString("code") }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    /** Returns the player's referral code, generating a fresh unique one on first use. */
    @Synchronized
    fun getOrCreateReferralCode(ownerUuid: UUID): String {
        try {
            conn()?.prepareStatement("SELECT code FROM referral_codes WHERE owner_uuid = ?")?.use { ps ->
                ps.setString(1, ownerUuid.toString())
                ps.executeQuery().use { rs -> if (rs.next()) return rs.getString("code") }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return insertNewReferralCode(ownerUuid)
    }

    /** Invalidates the old code (e.g. it was leaked) and issues a new one. */
    @Synchronized
    fun regenerateReferralCode(ownerUuid: UUID): String {
        try {
            conn()?.prepareStatement("DELETE FROM referral_codes WHERE owner_uuid = ?")?.use { ps ->
                ps.setString(1, ownerUuid.toString())
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return insertNewReferralCode(ownerUuid)
    }

    @Synchronized
    fun getReferralCodeOwner(code: String): UUID? {
        try {
            conn()?.prepareStatement("SELECT owner_uuid FROM referral_codes WHERE code = ?")?.use { ps ->
                ps.setString(1, normalizeCode(code))
                ps.executeQuery().use { rs -> if (rs.next()) return UUID.fromString(rs.getString("owner_uuid")) }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    private fun insertNewReferralCode(ownerUuid: UUID): String {
        repeat(20) {
            val code = buildString { repeat(REFERRAL_CODE_LENGTH) { append(REFERRAL_ALPHABET[random.nextInt(REFERRAL_ALPHABET.length)]) } }
            try {
                conn()?.prepareStatement("INSERT INTO referral_codes (code, owner_uuid) VALUES (?, ?)")?.use { ps ->
                    ps.setString(1, code)
                    ps.setString(2, ownerUuid.toString())
                    ps.executeUpdate()
                }
                return code
            } catch (_: SQLException) {
                // Code collision (astronomically unlikely) - try again.
            }
        }
        throw IllegalStateException("Unable to generate a unique referral code")
    }

    fun normalizeCode(code: String): String = code.trim().uppercase().replace("-", "").replace(" ", "")

    // ------------------------------------------------------------------------------------------
    // Pending web referrals
    // ------------------------------------------------------------------------------------------

    /** Marks PENDING referrals older than [expiryDays] as EXPIRED. Returns how many rows changed. */
    @Synchronized
    fun expireOldReferrals(expiryDays: Int): Int {
        return try {
            if (isMysql) {
                conn()?.prepareStatement(
                    "UPDATE pending_referrals SET status = 'EXPIRED', resolved_at = CURRENT_TIMESTAMP " +
                            "WHERE status = 'PENDING' AND created_at < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL ? DAY)"
                )?.use { ps ->
                    ps.setInt(1, expiryDays)
                    ps.executeUpdate()
                } ?: 0
            } else {
                conn()?.prepareStatement(
                    "UPDATE pending_referrals SET status = 'EXPIRED', resolved_at = CURRENT_TIMESTAMP " +
                            "WHERE status = 'PENDING' AND created_at < datetime('now', ?)"
                )?.use { ps ->
                    ps.setString(1, "-$expiryDays days")
                    ps.executeUpdate()
                } ?: 0
            }
        } catch (e: SQLException) {
            e.printStackTrace()
            0
        }
    }

    @Synchronized
    fun countPendingReferrals(sponsorUuid: UUID): Int {
        try {
            conn()?.prepareStatement("SELECT COUNT(*) FROM pending_referrals WHERE sponsor_uuid = ? AND status = 'PENDING'")?.use { ps ->
                ps.setString(1, sponsorUuid.toString())
                ps.executeQuery().use { rs -> if (rs.next()) return rs.getInt(1) }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return 0
    }

    /** Finds an open referral for a joining player, preferring an exact UUID match over name matches. */
    @Synchronized
    fun findPendingReferral(uuid: UUID?, username: String, altNames: Collection<String> = emptyList()): PendingReferral? {
        val candidates = buildNameCandidates(username, altNames)
        if (uuid == null && candidates.isEmpty()) return null

        val namePlaceholders = candidates.joinToString(", ") { "LOWER(?)" }
        val nameClause = if (candidates.isNotEmpty()) "LOWER(r.minecraft_username) IN ($namePlaceholders)" else "0 = 1"
        val sql = """
            SELECT r.*, p.username AS sponsor_name FROM pending_referrals r
            LEFT JOIN player_trust p ON p.uuid = r.sponsor_uuid
            WHERE r.status = 'PENDING' AND (r.minecraft_uuid = ? OR $nameClause)
            ORDER BY CASE WHEN r.minecraft_uuid = ? THEN 0 ELSE 1 END, r.created_at ASC
            LIMIT 1
        """.trimIndent()
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                var idx = 1
                ps.setString(idx++, uuid?.toString())
                for (candidate in candidates) {
                    ps.setString(idx++, candidate)
                }
                ps.setString(idx, uuid?.toString())
                ps.executeQuery().use { rs -> if (rs.next()) return readPendingReferral(rs) }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    /** Inserts a PENDING referral. Returns the new row id, or null if one already exists for that player. */
    @Synchronized
    fun createPendingReferral(
        username: String,
        uuid: UUID?,
        sponsorUuid: UUID,
        code: String,
        discordTag: String?,
        ip: String?,
        altNames: Collection<String> = emptyList()
    ): Int? {
        if (findPendingReferral(uuid, username, altNames) != null) return null
        return try {
            conn()?.prepareStatement(
                "INSERT INTO pending_referrals (minecraft_username, minecraft_uuid, sponsor_uuid, referral_code, discord_tag, registration_ip) VALUES (?, ?, ?, ?, ?, ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS
            )?.use { ps ->
                ps.setString(1, username)
                ps.setString(2, uuid?.toString())
                ps.setString(3, sponsorUuid.toString())
                ps.setString(4, code)
                ps.setString(5, discordTag)
                ps.setString(6, ip)
                ps.executeUpdate()
                ps.generatedKeys.use { keys -> if (keys.next()) keys.getInt(1) else null }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
            null
        }
    }

    @Synchronized
    fun resolvePendingReferral(id: Int, status: String) {
        try {
            conn()?.prepareStatement("UPDATE pending_referrals SET status = ?, resolved_at = CURRENT_TIMESTAMP WHERE id = ?")?.use { ps ->
                ps.setString(1, status)
                ps.setInt(2, id)
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun getPendingReferralById(id: Int): PendingReferral? {
        try {
            conn()?.prepareStatement(
                "SELECT r.*, p.username AS sponsor_name FROM pending_referrals r LEFT JOIN player_trust p ON p.uuid = r.sponsor_uuid WHERE r.id = ?"
            )?.use { ps ->
                ps.setInt(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) return readPendingReferral(rs) }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return null
    }

    @Synchronized
    fun getRecentReferrals(limit: Int): List<PendingReferral> {
        val list = mutableListOf<PendingReferral>()
        try {
            conn()?.prepareStatement(
                """
                SELECT r.*, p.username AS sponsor_name FROM pending_referrals r
                LEFT JOIN player_trust p ON p.uuid = r.sponsor_uuid
                ORDER BY CASE r.status WHEN 'PENDING' THEN 0 ELSE 1 END, r.created_at DESC
                LIMIT ?
                """.trimIndent()
            )?.use { ps ->
                ps.setInt(1, limit)
                ps.executeQuery().use { rs -> while (rs.next()) list.add(readPendingReferral(rs)) }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    // ------------------------------------------------------------------------------------------
    // Audit log
    // ------------------------------------------------------------------------------------------

    @Synchronized
    fun logAudit(actor: String, action: String, target: String?, details: String?) {
        try {
            conn()?.prepareStatement("INSERT INTO audit_logs (actor, action, target, details) VALUES (?, ?, ?, ?)")?.use { ps ->
                ps.setString(1, actor.take(64))
                ps.setString(2, action.take(32))
                ps.setString(3, target?.take(64))
                ps.setString(4, details)
                ps.executeUpdate()
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    @Synchronized
    fun getRecentAuditLogs(limit: Int): List<AuditLog> {
        val list = mutableListOf<AuditLog>()
        try {
            conn()?.prepareStatement("SELECT * FROM audit_logs ORDER BY id DESC LIMIT ?")?.use { ps ->
                ps.setInt(1, limit)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            AuditLog(
                                id = rs.getInt("id"),
                                actor = rs.getString("actor"),
                                action = rs.getString("action"),
                                target = rs.getString("target"),
                                details = rs.getString("details"),
                                createdAt = rs.getString("created_at")
                            )
                        )
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    // ------------------------------------------------------------------------------------------
    // Whitelist
    // ------------------------------------------------------------------------------------------

    @Synchronized
    fun isWhitelisted(uuid: UUID?, username: String, altNames: Collection<String> = emptyList()): Boolean {
        val uuidStr = uuid?.toString().orEmpty()
        val candidates = buildNameCandidates(username, altNames)
        if (uuidStr.isEmpty() && candidates.isEmpty()) return false

        val nameClause = if (candidates.isNotEmpty()) {
            "LOWER(username) IN (${candidates.joinToString(", ") { "LOWER(?)" }})"
        } else {
            "0 = 1"
        }

        val sqlWhitelist = """
            SELECT 1 FROM whitelist 
            WHERE (uuid = ? AND ? != '') OR $nameClause
            LIMIT 1;
        """.trimIndent()
        try {
            conn()?.prepareStatement(sqlWhitelist)?.use { ps ->
                var idx = 1
                ps.setString(idx++, uuidStr)
                ps.setString(idx++, uuidStr)
                for (candidate in candidates) {
                    ps.setString(idx++, candidate)
                }
                ps.executeQuery().use { rs ->
                    if (rs.next()) return true
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }

        return false
    }

    /**
     * If a joining player matched the whitelist by username (for example, registered while Mojang or
     * Geyser Global API was temporarily unreachable, or with a different Floodgate prefix format),
     * migrates their whitelist row to their real [realUuid] and [realUsername].
     * Returns true if a row was updated.
     */
    @Synchronized
    fun syncWhitelistUuid(realUuid: UUID, realUsername: String, altNames: Collection<String> = emptyList()): Boolean {
        val candidates = buildNameCandidates(realUsername, altNames)
        if (candidates.isEmpty()) return false
        val conn = conn() ?: return false

        return try {
            // Check if an exact UUID row already exists with the current username
            var hasExactUuid = false
            var exactUsernameMatches = false
            conn.prepareStatement("SELECT username FROM whitelist WHERE uuid = ?").use { ps ->
                ps.setString(1, realUuid.toString())
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        hasExactUuid = true
                        exactUsernameMatches = rs.getString("username") == realUsername
                    }
                }
            }

            if (hasExactUuid) {
                if (!exactUsernameMatches) {
                    conn.prepareStatement("UPDATE whitelist SET username = ? WHERE uuid = ?").use { ps ->
                        ps.setString(1, realUsername)
                        ps.setString(2, realUuid.toString())
                        ps.executeUpdate()
                    }
                }
                // Remove any stale duplicate name-only/offline-UUID rows
                val placeholders = candidates.joinToString(", ") { "LOWER(?)" }
                conn.prepareStatement("DELETE FROM whitelist WHERE uuid != ? AND LOWER(username) IN ($placeholders)").use { ps ->
                    ps.setString(1, realUuid.toString())
                    candidates.forEachIndexed { i, c -> ps.setString(i + 2, c) }
                    ps.executeUpdate()
                }
                return !exactUsernameMatches
            }

            // Look for an existing row under one of the candidate usernames
            val placeholders = candidates.joinToString(", ") { "LOWER(?)" }
            var foundAddedBy: String? = null
            conn.prepareStatement("SELECT added_by FROM whitelist WHERE LOWER(username) IN ($placeholders) LIMIT 1").use { ps ->
                candidates.forEachIndexed { i, c -> ps.setString(i + 1, c) }
                ps.executeQuery().use { rs ->
                    if (rs.next()) foundAddedBy = rs.getString("added_by")
                }
            }
            if (foundAddedBy == null) return false

            conn.prepareStatement("DELETE FROM whitelist WHERE LOWER(username) IN ($placeholders)").use { ps ->
                candidates.forEachIndexed { i, c -> ps.setString(i + 1, c) }
                ps.executeUpdate()
            }
            addWhitelist(realUuid, realUsername, foundAddedBy)
            true
        } catch (e: SQLException) {
            e.printStackTrace()
            false
        }
    }

    @Synchronized
    fun addWhitelist(uuid: UUID, username: String, addedBy: String): Boolean {
        return try {
            // Remove any stale entry with the same username under a different (e.g. offline vs online) UUID
            conn()?.prepareStatement("DELETE FROM whitelist WHERE LOWER(username) = LOWER(?) AND uuid != ?")?.use { del ->
                del.setString(1, username)
                del.setString(2, uuid.toString())
                del.executeUpdate()
            }
            val sql = if (isMysql) {
                """
                INSERT INTO whitelist (uuid, username, added_by)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE username = VALUES(username), added_by = VALUES(added_by);
                """.trimIndent()
            } else {
                """
                INSERT INTO whitelist (uuid, username, added_by)
                VALUES (?, ?, ?)
                ON CONFLICT(uuid) DO UPDATE SET username = excluded.username, added_by = excluded.added_by;
                """.trimIndent()
            }
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setString(1, uuid.toString())
                ps.setString(2, username)
                ps.setString(3, addedBy)
                ps.executeUpdate() > 0
            } ?: false
        } catch (e: SQLException) {
            e.printStackTrace()
            false
        }
    }

    @Synchronized
    fun removeWhitelist(uuidOrName: String, removedBy: String, altNames: Collection<String> = emptyList()): Boolean {
        val candidates = buildNameCandidates(uuidOrName, altNames)
        val nameClause = if (candidates.isNotEmpty()) {
            "LOWER(username) IN (${candidates.joinToString(", ") { "LOWER(?)" }})"
        } else {
            "LOWER(username) = LOWER(?)"
        }
        val sql = """
            DELETE FROM whitelist 
            WHERE uuid = ? OR $nameClause;
        """.trimIndent()
        return try {
            val count = conn()?.prepareStatement(sql)?.use { ps ->
                var idx = 1
                ps.setString(idx++, uuidOrName)
                if (candidates.isNotEmpty()) {
                    for (c in candidates) ps.setString(idx++, c)
                } else {
                    ps.setString(idx, uuidOrName)
                }
                ps.executeUpdate()
            } ?: 0

            // Also cancel any unredeemed PENDING web referral for this player so they can re-register if needed
            val refClause = if (candidates.isNotEmpty()) {
                "LOWER(minecraft_username) IN (${candidates.joinToString(", ") { "LOWER(?)" }})"
            } else {
                "LOWER(minecraft_username) = LOWER(?)"
            }
            conn()?.prepareStatement(
                """
                UPDATE pending_referrals 
                SET status = 'CANCELLED', resolved_at = CURRENT_TIMESTAMP 
                WHERE status = 'PENDING' AND (minecraft_uuid = ? OR $refClause);
                """.trimIndent()
            )?.use { ps ->
                var idx = 1
                ps.setString(idx++, uuidOrName)
                if (candidates.isNotEmpty()) {
                    for (c in candidates) ps.setString(idx++, c)
                } else {
                    ps.setString(idx, uuidOrName)
                }
                ps.executeUpdate()
            }

            if (count > 0) {
                logAudit(removedBy, "WHITELIST_REMOVE", uuidOrName, null)
            }
            count > 0
        } catch (e: SQLException) {
            e.printStackTrace()
            false
        }
    }

    private fun buildNameCandidates(primary: String, altNames: Collection<String>): List<String> {
        val seen = LinkedHashMap<String, String>()
        fun add(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                seen.putIfAbsent(trimmed.lowercase(), trimmed)
            }
        }
        add(primary)
        altNames.forEach(::add)
        return seen.values.toList()
    }

    @Synchronized
    fun getWhitelistCount(): Int {
        val sql = "SELECT COUNT(*) FROM whitelist;"
        return try {
            conn()?.createStatement()?.use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    if (rs.next()) rs.getInt(1) else 0
                }
            } ?: 0
        } catch (e: SQLException) {
            e.printStackTrace()
            0
        }
    }

    @Synchronized
    fun getRecentWhitelist(limit: Int = 100): List<WhitelistEntry> {
        val sql = "SELECT uuid, username, added_by, created_at FROM whitelist ORDER BY created_at DESC LIMIT ?;"
        val list = mutableListOf<WhitelistEntry>()
        try {
            conn()?.prepareStatement(sql)?.use { ps ->
                ps.setInt(1, limit)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list += readWhitelist(rs)
                    }
                }
            }
        } catch (e: SQLException) {
            e.printStackTrace()
        }
        return list
    }

    // ------------------------------------------------------------------------------------------
    // Mapping helpers
    // ------------------------------------------------------------------------------------------

    private fun readProfile(rs: ResultSet) = TrustProfile(
        uuid = UUID.fromString(rs.getString("uuid")),
        username = rs.getString("username"),
        trustScore = rs.getInt("trust_score"),
        usedSlots = rs.getInt("used_slots"),
        playtimeMinutes = rs.getInt("playtime_minutes")
    )

    private fun readSponsorship(rs: ResultSet) = Sponsorship(
        id = rs.getInt("id"),
        sponsorUuid = UUID.fromString(rs.getString("sponsor_uuid")),
        sponseeUuid = UUID.fromString(rs.getString("sponsee_uuid")),
        status = rs.getString("status"),
        createdAt = rs.getString("created_at")
    )

    private fun readPendingReferral(rs: ResultSet) = PendingReferral(
        id = rs.getInt("id"),
        minecraftUsername = rs.getString("minecraft_username"),
        minecraftUuid = rs.getString("minecraft_uuid")?.let(UUID::fromString),
        sponsorUuid = UUID.fromString(rs.getString("sponsor_uuid")),
        sponsorName = rs.getString("sponsor_name"),
        referralCode = rs.getString("referral_code"),
        discordTag = rs.getString("discord_tag"),
        status = rs.getString("status"),
        createdAt = rs.getString("created_at")
    )

    private fun readWhitelist(rs: ResultSet) = WhitelistEntry(
        uuid = UUID.fromString(rs.getString("uuid")),
        username = rs.getString("username"),
        addedBy = rs.getString("added_by"),
        createdAt = rs.getString("created_at")
    )

    fun close() {
        try {
            connection?.takeIf { !it.isClosed }?.close()
        } catch (e: SQLException) {
            e.printStackTrace()
        }
    }

    companion object {
        /** No 0/O/1/I/L to avoid confusion when codes are read aloud or typed from a screenshot. */
        private const val REFERRAL_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private const val REFERRAL_CODE_LENGTH = 8
    }
}
