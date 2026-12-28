package foundry

import foundry.application.discovery.Score
import foundry.application.discovery.ScoreEvidence
import foundry.application.discovery.ScoreItem
import foundry.application.discovery.score
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** 점수 score-v1 */
class ScoreTest {
    @Test
    fun `maximum points add up to 100 and every rating stays a whole number`() {
        assertEquals(100, ScoreItem.entries.sumOf { it.maximum })
        assertEquals(emptyList<ScoreItem>(), ScoreItem.entries.filter { it.maximum % 5 != 0 })
    }

    @Test
    fun `what nobody checked is unknown and not zero`() {
        val score = score(ScoreEvidence())
        assertEquals(ScoreItem.entries.associateWith { null }, score.values)
        assertEquals(0 to 0, score.points to score.knownMaximum)
    }

    @ParameterizedTest
    @CsvSource("1, 10", "2, 20", "3, 25", "9, 25")
    fun `only interest is scored by the number of feeds`(feeds: Int, points: Int) {
        val score = score(ScoreEvidence(feedCount = feeds))
        assertEquals(ScoreItem.entries.associateWith { points.takeIf { _ -> it == ScoreItem.INTEREST } }, score.values)
        assertEquals(points to 25, score.points to score.knownMaximum)
    }

    @Test
    fun `a rating by a person wins over the feeds and zero is a known score`() {
        val score = score(ScoreEvidence(mapOf(ScoreItem.INTEREST to 0, ScoreItem.EVIDENCE_ACCESS to 4), feedCount = 3))
        assertEquals(0, score.values[ScoreItem.INTEREST])
        assertEquals(16, score.values[ScoreItem.EVIDENCE_ACCESS])
        assertEquals(16 to 45, score.points to score.knownMaximum)
        assertEquals(emptyList<ScoreItem>(), score.components.filterValues { it.reason.isBlank() }.keys.toList())
    }

    private val Score.values get() = components.mapValues { it.value.points }
}
