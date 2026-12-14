package me.gergerapex1.sponsys.database

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DatabaseMigratorTest {

    @Test
    fun `validates missing sqlite file and invalid jdbc urls cleanly`() {
        val missing = File("nonexistent-dir-12345/trustData.db")
        val r1 = DatabaseMigrator.migrateSqliteToMysql(missing, "jdbc:mysql://localhost:3306/test", "root", "")
        assertIs<MigrationResult.Failure>(r1)
        assertTrue(r1.reason.contains("not found", ignoreCase = true))

        val tempDir = Files.createTempDirectory("sponsys-mig-val").toFile()
        try {
            val dbFile = File(tempDir, "trustData.db").apply { writeText("dummy") }

            val r2 = DatabaseMigrator.migrateSqliteToMysql(dbFile, "", "root", "")
            assertIs<MigrationResult.Failure>(r2)
            assertTrue(r2.reason.contains("not configured", ignoreCase = true))

            val r3 = DatabaseMigrator.migrateSqliteToMysql(dbFile, "jdbc:postgresql://localhost:5432/test", "root", "")
            assertIs<MigrationResult.Failure>(r3)
            assertTrue(r3.reason.contains("jdbc:mysql:", ignoreCase = true))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `copies all six tables accurately in upsert and overwrite modes`() {
        val srcDir = Files.createTempDirectory("sponsys-mig-src").toFile()
        val dstDir = Files.createTempDirectory("sponsys-mig-dst").toFile()
        val srcManager = DatabaseManager(DatabaseConfig(dataFolder = srcDir, logInfo = {}, logError = {}))
        val dstManager = DatabaseManager(DatabaseConfig(dataFolder = dstDir, logInfo = {}, logError = {}))

        try {
            srcManager.initialize()
            dstManager.initialize()

            val sponsorUuid = UUID.randomUUID()
            val sponseeUuid = UUID.randomUUID()
            val extraUuid = UUID.randomUUID()

            // Populate all 6 tables in source SQLite DB
            srcManager.ensureProfile(sponsorUuid, "Alice")
            srcManager.setTrustScore(sponsorUuid, 85)
            repeat(15) { srcManager.incrementPlaytime(sponsorUuid) }

            srcManager.ensureProfile(sponseeUuid, "Bob")
            assertTrue(srcManager.createSponsorship(sponsorUuid, sponseeUuid))

            val code = srcManager.getOrCreateReferralCode(sponsorUuid)
            val pendingId = srcManager.createPendingReferral(
                username = "Charlie",
                uuid = extraUuid,
                sponsorUuid = sponsorUuid,
                code = code,
                discordTag = "charlie#0001",
                ip = "127.0.0.1"
            )
            assertNotNull(pendingId)

            srcManager.addWhitelist(sponsorUuid, "Alice", "ADMIN")
            srcManager.addWhitelist(sponseeUuid, "Bob", "REFERRAL:Alice")
            srcManager.logAudit("CONSOLE", "TEST_SETUP", "Alice", "Seeded source DB")

            // Seed a pre-existing row in target DB to test both merge (upsert) and overwrite modes
            val staleUuid = UUID.randomUUID()
            dstManager.ensureProfile(staleUuid, "StalePlayer")
            dstManager.addWhitelist(staleUuid, "StalePlayer", "OLD")

            val srcFile = File(srcDir, "trustData.db")
            val dstFile = File(dstDir, "trustData.db")

            // 1. Test MERGE / UPSERT mode: copies all source rows while keeping existing non-conflicting target rows
            DriverManager.getConnection("jdbc:sqlite:${srcFile.absolutePath}").use { srcConn ->
                DriverManager.getConnection("jdbc:sqlite:${dstFile.absolutePath}").use { dstConn ->
                    DatabaseMigrator.ensureTargetSchema(dstConn, isMysql = false)
                    val mergeRes = DatabaseMigrator.copyAllTables(
                        src = srcConn,
                        dst = dstConn,
                        overwrite = false,
                        isMysqlTarget = false,
                        actor = "AdminUser"
                    )
                    assertIs<MigrationResult.Success>(mergeRes)
                    assertEquals(2, mergeRes.profiles)
                    assertEquals(1, mergeRes.sponsorships)
                    assertEquals(1, mergeRes.referralCodes)
                    assertEquals(1, mergeRes.pendingReferrals)
                    assertEquals(2, mergeRes.whitelistEntries)
                    assertTrue(mergeRes.auditLogs >= 1)
                }
            }

            // StalePlayer is still present in merge mode, plus Alice & Bob
            assertNotNull(dstManager.getProfile(staleUuid))
            val migratedAlice = dstManager.getProfile(sponsorUuid)
            assertNotNull(migratedAlice)
            assertEquals(85, migratedAlice.trustScore)
            assertEquals(1, migratedAlice.usedSlots)
            assertEquals(15, migratedAlice.playtimeMinutes)
            assertEquals(code, dstManager.getReferralCode(sponsorUuid))
            assertNotNull(dstManager.getSponsorshipBySponsee(sponseeUuid))
            assertNotNull(dstManager.findPendingReferral(extraUuid, "Charlie"))
            assertTrue(dstManager.isWhitelisted(sponseeUuid, "Bob"))

            // 2. Test OVERWRITE mode: clears target tables so target mirrors source 1:1
            DriverManager.getConnection("jdbc:sqlite:${srcFile.absolutePath}").use { srcConn ->
                DriverManager.getConnection("jdbc:sqlite:${dstFile.absolutePath}").use { dstConn ->
                    val overwriteRes = DatabaseMigrator.copyAllTables(
                        src = srcConn,
                        dst = dstConn,
                        overwrite = true,
                        isMysqlTarget = false,
                        actor = "AdminUser"
                    )
                    assertIs<MigrationResult.Success>(overwriteRes)
                    assertTrue(overwriteRes.overwrite)
                }
            }

            assertEquals(null, dstManager.getProfile(staleUuid))
            assertEquals(2, dstManager.getWhitelistCount())
            assertEquals(85, dstManager.getProfile(sponsorUuid)?.trustScore)
        } finally {
            srcManager.close()
            dstManager.close()
            srcDir.deleteRecursively()
            dstDir.deleteRecursively()
        }
    }
}
