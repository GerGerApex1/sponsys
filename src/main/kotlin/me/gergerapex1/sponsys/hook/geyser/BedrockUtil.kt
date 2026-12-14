package me.gergerapex1.sponsys.hook.geyser

import java.util.UUID

/**
 * Platform-neutral helpers for GeyserMC / Floodgate Bedrock players.
 * Shared by both the Paper backend and Velocity proxy without pulling in any Bukkit, Velocity,
 * Geyser, or Floodgate runtime classes.
 */
object BedrockUtil {

    private val JAVA_USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")
    private val BEDROCK_GAMERTAG_REGEX = Regex("^[A-Za-z0-9_ -]{3,16}$")
    const val MAX_JAVA_USERNAME_LENGTH = 16

    /**
     * Floodgate maps Bedrock Xbox XUIDs to UUIDs of the form `00000000-0000-0000-xxxx-xxxxxxxxxxxx`
     * (mostSignificantBits == 0, leastSignificantBits == unsigned 64-bit XUID).
     */
    fun isFloodgateUuid(uuid: UUID?): Boolean =
        uuid != null && uuid.mostSignificantBits == 0L && uuid.leastSignificantBits != 0L

    fun xuidFromFloodgateUuid(uuid: UUID?): Long? =
        if (isFloodgateUuid(uuid)) uuid!!.leastSignificantBits else null

    fun xuidStringFromFloodgateUuid(uuid: UUID?): String? =
        xuidFromFloodgateUuid(uuid)?.let { java.lang.Long.toUnsignedString(it) }

    fun floodgateUuidFromXuid(xuid: Long): UUID = UUID(0L, xuid)

    fun parseXuid(raw: String?): Long? {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return runCatching { java.lang.Long.parseUnsignedLong(cleaned) }.getOrNull()
    }

    /** Strips an optional `bedrock:` or `be:` prefix used by admins in commands or forms. */
    fun stripPlatformTag(raw: String): Pair<String, Boolean> {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("bedrock:", ignoreCase = true) -> trimmed.substring(8).trim() to true
            trimmed.startsWith("be:", ignoreCase = true) -> trimmed.substring(3).trim() to true
            else -> trimmed to false
        }
    }

    /** Removes the Floodgate username prefix if present. */
    fun stripPrefix(username: String, prefix: String): String {
        val trimmed = username.trim()
        return if (prefix.isNotEmpty() && trimmed.startsWith(prefix)) {
            trimmed.substring(prefix.length)
        } else {
            trimmed
        }
    }

    /**
     * Formats an Xbox Gamertag into the exact Java-side username Floodgate assigns on login
     * (`username-prefix` + optional space-to-underscore replacement, capped at 16 characters).
     */
    fun formatBedrockJavaUsername(gamertag: String, prefix: String, replaceSpaces: Boolean): String {
        val (withoutTag, _) = stripPlatformTag(gamertag)
        val clean = stripPrefix(withoutTag, prefix).trim()
        val body = if (replaceSpaces) clean.replace(' ', '_') else clean
        return (prefix + body).take(MAX_JAVA_USERNAME_LENGTH)
    }

    fun isValidJavaUsername(raw: String): Boolean = JAVA_USERNAME_REGEX.matches(raw.trim())

    fun isValidBedrockGamertag(raw: String, prefix: String): Boolean {
        val (withoutTag, _) = stripPlatformTag(raw)
        val clean = stripPrefix(withoutTag, prefix).trim()
        if (clean.length !in 3..16) return false
        if (!BEDROCK_GAMERTAG_REGEX.matches(clean)) return false
        return clean.any { it.isLetterOrDigit() }
    }

    fun isValidAnyUsername(raw: String, prefix: String): Boolean =
        isValidJavaUsername(raw) || isValidBedrockGamertag(raw, prefix)

    /**
     * Determines whether a user-supplied identifier refers to a Bedrock Edition account.
     */
    fun isLikelyBedrockInput(raw: String, prefix: String, explicitPlatform: String? = null): Boolean {
        if (explicitPlatform.equals("bedrock", ignoreCase = true) || explicitPlatform.equals("be", ignoreCase = true)) {
            return true
        }
        if (explicitPlatform.equals("java", ignoreCase = true)) {
            return false
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (runCatching { UUID.fromString(trimmed) }.isSuccess) return false
        val (_, hadTag) = stripPlatformTag(trimmed)
        if (hadTag) return true
        if (prefix.isNotEmpty() && trimmed.startsWith(prefix)) return true
        // Java usernames cannot contain spaces or hyphens.
        if (' ' in trimmed || '-' in trimmed) return true
        return false
    }

    /**
     * Produces deduplicated username candidates (prefixed, unprefixed, space/underscore variants)
     * so whitelist, referral, and command lookups match seamlessly across Floodgate configurations.
     */
    fun candidateUsernames(raw: String, prefix: String, replaceSpaces: Boolean): List<String> {
        val (withoutTag, _) = stripPlatformTag(raw)
        if (withoutTag.isBlank()) return emptyList()

        val candidates = LinkedHashSet<String>()
        fun add(name: String) {
            val t = name.trim()
            if (t.isNotEmpty()) candidates += t
        }

        val stripped = stripPrefix(withoutTag, prefix).trim()
        add(withoutTag)
        add(stripped)

        if (stripped.isNotEmpty()) {
            add(formatBedrockJavaUsername(stripped, prefix, replaceSpaces))
            if (prefix.isNotEmpty()) {
                add((prefix + stripped).take(MAX_JAVA_USERNAME_LENGTH))
            }
            if (' ' in stripped) {
                val underscored = stripped.replace(' ', '_')
                add(underscored)
                add((prefix + underscored).take(MAX_JAVA_USERNAME_LENGTH))
            }
            if ('_' in stripped) {
                val spaced = stripped.replace('_', ' ')
                add(spaced)
                add((prefix + spaced).take(MAX_JAVA_USERNAME_LENGTH))
            }
        }

        return candidates.toList()
    }
}
