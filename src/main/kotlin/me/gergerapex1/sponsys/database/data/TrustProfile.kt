package me.gergerapex1.sponsys.database.data

import java.util.UUID

data class TrustProfile(
    val uuid: UUID,
    val username: String,
    val trustScore: Int,
    val usedSlots: Int,
    val playtimeMinutes: Int
) {
    val maxSlots: Int
        get() = when {
            trustScore >= 80 -> 5
            trustScore >= 50 -> 2
            else -> 0
        }
}