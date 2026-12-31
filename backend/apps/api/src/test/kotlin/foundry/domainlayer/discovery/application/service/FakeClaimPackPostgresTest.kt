package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.search.application.port.out.ReadPages
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.support.FakeClaimPack
import foundry.support.PostgresApiTest
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

@PostgresApiTest
class FakeClaimPackPostgresTest @Autowired constructor(
    beans: BeanFactory,
    private val jdbc: JdbcClient,
    passwords: PasswordHasher,
    private val topics: TopicStore,
    private val research: TopicResearchService,
    private val pages: ReadPages,
) {
    private val fixture = FakeClaimPack(beans)
    private val user = jdbc.addUser(passwords)
    private val actor = Actor(user.id, user.loginId, admin = false)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, user, "OWNER") }

    private fun topic() = topics.insert(
        UUID.randomUUID(), channel, NewTopic("별빛 관측 일지", brief = null), TopicStatus.RESEARCHING,
    ).id

    @Test
    fun `a topic retains both claims and the exact passages of their synthetic sources`() {
        val topic = topic()
        val saved = fixture.seed(channel, topic)
        assertEquals(ResearchRevision(channel, topic, 1), saved.revision)

        val found = research.get(actor, topic, revisionNo = null)
        assertEquals(topic, found.topicId)
        assertEquals(1, found.latestRevision)
        val checked = checkNotNull(found.research)
        assertEquals(saved.claims.map { it.subject }, checked.claims.map { it.subject })
        assertEquals(2, checked.claims.size)
        val (count, duration) = checked.claims
        val (log, sky) = count.evidence
        assertNotEquals(log.item.sourceVersionId, sky.item.sourceVersionId)
        assertEquals(log.item.sourceVersionId, duration.evidence.single().item.sourceVersionId)
        assertNotEquals(log.item.locator, duration.evidence.single().item.locator)
        assertEquals(EvidenceRelation.CONTEXT, sky.item.relation)

        for ((expected, claim) in saved.claims.zip(checked.claims)) {
            assertEquals(VerificationStatus.UNAVAILABLE, claim.status)
            assertEquals(expected.evidence.size, claim.evidence.size)
            for ((citation, evidence) in expected.evidence.zip(claim.evidence)) {
                assertEquals(citation.sourceVersionId, evidence.item.sourceVersionId)
                assertEquals(citation.url, evidence.item.url)
                assertEquals(citation.url, evidence.page.url)
                assertEquals(PageProvider.FAKE, evidence.page.provider)
                assertEquals(citation.relation, evidence.item.relation)
                assertEquals(citation.locator, evidence.item.locator)
                assertTrue(evidence.item.locator in pages.body(channel, evidence.item.sourceVersionId))
                assertNull(evidence.review)
            }
        }
    }

    @Test
    fun `seeding is scoped to one channel and never replaces existing research`() {
        val first = topic()
        val second = topic()
        assertThrows(IllegalArgumentException::class.java) { fixture.seed(jdbc.addChannel(), first) }
        val saved = fixture.seed(channel, first)
        assertThrows(IllegalStateException::class.java) { fixture.seed(channel, first) }
        assertNull(research.get(actor, second, null).research)
        val another = fixture.seed(channel, second)
        assertNotEquals(saved.claims.first().subject.claimId, another.claims.first().subject.claimId)
        val original = research.get(actor, first, null)
        assertEquals(1, original.latestRevision)
        assertEquals(saved.claims.first().subject, original.research?.claims?.first()?.subject)
    }
}
