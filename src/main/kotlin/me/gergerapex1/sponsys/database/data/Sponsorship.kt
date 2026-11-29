package me.gergerapex1.sponsys.database.data

import java.util.UUID

data class Sponsorship(
    val id: Int,
    val sponsorUuid: UUID,
    val sponseeUuid: UUID,
    val status: String,
    val createdAt: String? = null
)

/** A sponsee as seen from their sponsor (used by the GUI). */
data class SponseeEntry(
    val sponsorship: Sponsorship,
    val profile: TrustProfile
)

/** Flattened row used by the web API player list. */
data class PlayerOverview(
    val profile: TrustProfile,
    val sponsorUuid: UUID?,
    val sponsorName: String?,
    val sponsorshipStatus: String?,
    val sponseeCount: Int
)

data class PendingReferral(
    val id: Int,
    val minecraftUsername: String,
    val minecraftUuid: UUID?,
    val sponsorUuid: UUID,
    val sponsorName: String?,
    val referralCode: String,
    val discordTag: String?,
    val status: String,
    val createdAt: String
)

data class AuditLog(
    val id: Int,
    val actor: String,
    val action: String,
    val target: String?,
    val details: String?,
    val createdAt: String
)

data class WhitelistEntry(
    val uuid: UUID,
    val username: String,
    val addedBy: String,
    val createdAt: String
)
