package foundry.domainlayer.job.domain.model

import foundry.domainlayer.job.domain.model.ProductionPause.Channel
import foundry.domainlayer.job.domain.model.ProductionPause.Global
import foundry.domainlayer.job.domain.model.ProductionPause.Provider
import foundry.domainlayer.job.domain.model.ProductionPause.Publication
import foundry.domainlayer.job.domain.model.ProductionStep.FollowUp
import foundry.domainlayer.job.domain.model.ProductionStep.Publish
import foundry.domainlayer.job.domain.model.ProductionStep.Start
import foundry.domainlayer.job.domain.model.ProductionStep.Submit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ProductionPausePolicyTest {
    private val channel = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val provider = Provider("FAKE")
    private val another = Provider("OTHER_2")
    private val ordered = listOf(Global, Channel(channel), provider, Publication)

    @Test
    fun `all sixteen combinations preserve every blocker in priority order regardless of insertion order`() {
        for (mask in 0 until 16) {
            val active = ordered.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            val policy = ProductionPausePolicy(active.reversed().toSet())
            fun check(step: ProductionStep, expected: List<ProductionPause>) {
                assertEquals(expected, policy.blockers(channel, step), "active=$active step=$step")
            }
            check(Start(), active.filter { it == Global || it == Channel(channel) })
            check(Start(publication = true), active - provider)
            check(Start(provider), active - Publication)
            check(Start(provider, publication = true), active)
            check(Submit(provider), active - Publication)
            check(Publish(provider), active)
            check(FollowUp, emptyList())
        }
    }

    @Test
    fun `channel and provider pauses are independent and publication is not a private upload`() {
        val policy = ProductionPausePolicy(setOf(Channel(channel), provider, Publication))
        assertEquals(listOf(Channel(channel)), policy.blockers(channel, Submit(another)))
        assertEquals(listOf(provider), policy.blockers(other, Submit(provider)))
        assertEquals(emptyList<ProductionPause>(), policy.blockers(other, Submit(another)))
        assertEquals(listOf(Publication), policy.blockers(other, Publish(another)))
        assertEquals(listOf(Publication), policy.blockers(other, Start(publication = true)))
    }

    @Test
    fun `a pause after acceptance prevents a new submission but preserves result collection`() {
        val active = mutableSetOf<ProductionPause>()
        val atStart = ProductionPausePolicy(active)
        assertEquals(emptyList<ProductionPause>(), atStart.blockers(channel, Start()))
        active += Global
        val atSubmission = ProductionPausePolicy(active)
        active.clear()
        assertEquals(listOf(Global), atSubmission.blockers(channel, Submit(provider)))
        assertEquals(emptyList<ProductionPause>(), atSubmission.blockers(channel, FollowUp))
        assertEquals(listOf(Global), atSubmission.blockers(channel, Publish(provider)))
        assertEquals(emptyList<ProductionPause>(), ProductionPausePolicy(active).blockers(channel, Submit(provider)))
    }

    @Test
    fun `resuming one scope never cancels another pause`() {
        val active = ordered.toMutableSet()
        ordered.forEach { scope ->
            assertEquals(scope, ProductionPausePolicy(active).blockers(channel, Publish(provider)).first())
            active.remove(scope)
        }
        assertEquals(emptyList<ProductionPause>(), ProductionPausePolicy(active).blockers(channel, Publish(provider)))
    }

    @Test
    fun `invalid provider identifiers cannot silently bypass a pause`() {
        listOf("", "fake", "FAKE ", "2FAKE", "A".repeat(41)).forEach {
            assertThrows(IllegalArgumentException::class.java) { Provider(it) }
        }
        assertEquals("A".repeat(40), Provider("A".repeat(40)).code)
    }
}
