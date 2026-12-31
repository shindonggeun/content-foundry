package foundry.domainlayer.publishing.domain.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AiDisclosureSuggestionTest {
    private val synthetic = SceneAiRecord(UUID.randomUUID(), SceneAiUse.SYNTHETIC, UUID.randomUUID())
    private val original = SceneAiRecord(UUID.randomUUID(), SceneAiUse.NOT_SYNTHETIC, UUID.randomUUID())
    private val unknown = SceneAiRecord(UUID.randomUUID(), SceneAiUse.UNKNOWN, UUID.randomUUID())

    @Test
    fun `한 장면이라도 합성이 확인되면 표시를 제안하고 장면별 근거를 보존한다`() {
        val records = mutableListOf(original, synthetic)
        val result = AiDisclosureSuggestion(records)
        records.clear()

        assertEquals(DisclosureAdvice.SUGGEST_DISCLOSURE, result.advice)
        assertFalse(result.needsReview)
        assertEquals(listOf(original, synthetic), result.reasons)
    }

    @Test
    fun `출처가 불명확하면 기록 식별자가 있어도 검토가 필요하다`() {
        val result = AiDisclosureSuggestion(listOf(original, unknown))

        assertEquals(DisclosureAdvice.REVIEW_REQUIRED, result.advice)
        assertTrue(result.needsReview)
        assertEquals(listOf(unknown), result.reasons.filter { it.needsReview })
    }

    @Test
    fun `표시 제안과 함께 검토할 장면도 순서에 관계없이 남긴다`() {
        val missing = original.copy(evidenceId = null)
        val records = listOf(unknown, synthetic, missing)
        for (input in listOf(records, records.reversed())) {
            val result = AiDisclosureSuggestion(input)

            assertEquals(DisclosureAdvice.SUGGEST_DISCLOSURE, result.advice)
            assertTrue(result.needsReview)
            assertEquals(setOf(unknown, missing), result.reasons.filter { it.needsReview }.toSet())
        }
    }

    @Test
    fun `근거 없는 합성 또는 비합성 기록은 확정하지 않는다`() {
        for (record in listOf(synthetic, original)) {
            val missing = record.copy(evidenceId = null)
            val result = AiDisclosureSuggestion(listOf(missing))

            assertEquals(DisclosureAdvice.REVIEW_REQUIRED, result.advice)
            assertTrue(result.needsReview)
            assertEquals(listOf(missing), result.reasons)
        }
    }

    @Test
    fun `기록이 비어 있으면 검토가 필요하다`() {
        val result = AiDisclosureSuggestion(emptyList())

        assertEquals(DisclosureAdvice.REVIEW_REQUIRED, result.advice)
        assertTrue(result.needsReview)
        assertTrue(result.reasons.isEmpty())
    }

    @Test
    fun `모두 비합성으로 확인되면 표시를 제안하지 않는다`() {
        val result = AiDisclosureSuggestion(listOf(original))

        assertEquals(DisclosureAdvice.NO_DISCLOSURE_SUGGESTED, result.advice)
        assertFalse(result.needsReview)
        assertEquals(listOf(original), result.reasons)
    }
}
