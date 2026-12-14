package me.gergerapex1.sponsys.hook.geyser

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BedrockUtilTest {

    @Test
    fun `floodgate uuid round trips unsigned xuid`() {
        val xuid = 2535432196048835L
        val uuid = BedrockUtil.floodgateUuidFromXuid(xuid)
        assertTrue(BedrockUtil.isFloodgateUuid(uuid))
        assertEquals(0L, uuid.mostSignificantBits)
        assertEquals(xuid, BedrockUtil.xuidFromFloodgateUuid(uuid))
        assertEquals("2535432196048835", BedrockUtil.xuidStringFromFloodgateUuid(uuid))
        assertEquals(xuid, BedrockUtil.parseXuid("2535432196048835"))
    }

    @Test
    fun `java uuid is not detected as floodgate uuid`() {
        val javaUuid = UUID.fromString("d34eb447-6e90-4c78-9281-600df88aef1d")
        assertFalse(BedrockUtil.isFloodgateUuid(javaUuid))
        assertNull(BedrockUtil.xuidFromFloodgateUuid(javaUuid))
        assertNull(BedrockUtil.xuidStringFromFloodgateUuid(javaUuid))
    }

    @Test
    fun `formats bedrock usernames with prefix space replacement and 16 char cap`() {
        assertEquals(".Cool_Gamer", BedrockUtil.formatBedrockJavaUsername("Cool Gamer", ".", true))
        assertEquals(".Cool_Gamer", BedrockUtil.formatBedrockJavaUsername(".Cool Gamer", ".", true))
        assertEquals(".Cool_Gamer", BedrockUtil.formatBedrockJavaUsername("bedrock:Cool Gamer", ".", true))
        assertEquals(".Cool Gamer", BedrockUtil.formatBedrockJavaUsername("Cool Gamer", ".", false))
        assertEquals(".VeryLongBedrock", BedrockUtil.formatBedrockJavaUsername("VeryLongBedrockTag", ".", true))
        assertEquals(16, BedrockUtil.formatBedrockJavaUsername("VeryLongBedrockTag", ".", true).length)
    }

    @Test
    fun `validates java and bedrock usernames properly`() {
        assertTrue(BedrockUtil.isValidJavaUsername("Steve_123"))
        assertFalse(BedrockUtil.isValidJavaUsername(".Steve_123"))
        assertFalse(BedrockUtil.isValidJavaUsername("Cool Gamer"))

        assertTrue(BedrockUtil.isValidBedrockGamertag(".Steve_123", "."))
        assertTrue(BedrockUtil.isValidBedrockGamertag("Cool Gamer", "."))
        assertTrue(BedrockUtil.isValidBedrockGamertag("bedrock:Cool-Gamer 9", "."))
        assertFalse(BedrockUtil.isValidBedrockGamertag("ab", "."))
        assertFalse(BedrockUtil.isValidBedrockGamertag("...", "."))
    }

    @Test
    fun `detects bedrock inputs via prefix tags spaces or explicit platform`() {
        assertTrue(BedrockUtil.isLikelyBedrockInput(".Steve", "."))
        assertTrue(BedrockUtil.isLikelyBedrockInput("bedrock:Steve", "."))
        assertTrue(BedrockUtil.isLikelyBedrockInput("be:Steve", "."))
        assertTrue(BedrockUtil.isLikelyBedrockInput("Cool Gamer", "."))
        assertTrue(BedrockUtil.isLikelyBedrockInput("Steve", ".", explicitPlatform = "bedrock"))

        assertFalse(BedrockUtil.isLikelyBedrockInput("Steve", "."))
        assertFalse(BedrockUtil.isLikelyBedrockInput(".Steve", ".", explicitPlatform = "java"))
        assertFalse(BedrockUtil.isLikelyBedrockInput("00000000-0000-0000-0009-01f64f65c7c3", "."))
    }

    @Test
    fun `generates matching candidate names for prefixed and spaced gamertags`() {
        val candidates = BedrockUtil.candidateUsernames(".Cool_Gamer", ".", true)
        assertTrue(".Cool_Gamer" in candidates)
        assertTrue("Cool_Gamer" in candidates)
        assertTrue("Cool Gamer" in candidates)
        assertTrue(".Cool Gamer" in candidates)
    }
}
