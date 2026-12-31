package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovalDecision.APPROVE
import foundry.domainlayer.content.domain.model.ApprovalDecision.REJECT
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.domainlayer.content.domain.model.FirstReviewSubject.PRODUCTION
import foundry.domainlayer.content.domain.model.FirstReviewSubject.TOPIC
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.randomSlug
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private val HASH = stableHash("a")

/** P3-43: 주제 승인과 제작 승인의 기록. V37 의 제약은 ProductionTablesPostgresTest 가 본다. */
@PostgresApiTest
class FirstReviewDecisionPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val decisions: FirstReviewDecisions,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val channel = newChannel()
    private val script = newScript()
    private val revision = script.edit().let { script.edit() }

    @ParameterizedTest
    @EnumSource(FirstReviewSubject::class)
    fun `decisions are numbered per subject and the last one is read back`(subject: FirstReviewSubject) {
        // 같은 대상에 내린 다른 종류의 결정과 순번을 나눠 쓰지 않는다
        script.decide(revision)
        FirstReviewSubject.entries.filter { it != subject }.forEach { decide(it, APPROVE) }
        assertNull(find(subject))
        decide(subject, REJECT, notes = "제목을 다시 확인")
        assertEquals(listOf(REJECT, "제목을 다시 확인"), find(subject)?.run { listOf(decision, notes) })
        val saved = decide(subject, APPROVE)
        val last = checkNotNull(find(subject))
        val expected = if (subject == TOPIC) script.topic to 1 else revision.id to 2
        listOf(saved, last).forEach {
            assertEquals(expected, it.subjectId to it.subjectVersion)
            assertEquals(listOf(saved.id, HASH, APPROVE, null, saved.decidedAt), it.run { listOf(id, subjectHash, decision, notes, decidedAt) })
        }
        assertEquals(listOf("1 REJECT", "2 APPROVE"), stored(subject))
        val column = if (subject == TOPIC) "approved_topic_id" else "revision_id"
        val row = "SELECT $column = subject_id AND actor_id = ? AND trace_id = 'trace' FROM approvals WHERE id = ?"
        assertEquals(true, jdbc.sql(row).params(owner.id, saved.id).query(Boolean::class.java).single())
    }

    @ParameterizedTest
    @EnumSource(FirstReviewSubject::class)
    fun `a decision belongs to the channel of its subject`(subject: FirstReviewSubject) {
        decide(subject, APPROVE)
        val other = newChannel()
        assertNull(find(subject, other))
        assertThrows(DataIntegrityViolationException::class.java) { decide(subject, APPROVE, channel = other) }
        assertEquals(1, stored(subject).size)
    }

    @ParameterizedTest
    @EnumSource(FirstReviewSubject::class)
    fun `decisions made at once are numbered one after another`(subject: FirstReviewSubject) {
        concurrently(4) { decide(subject, if (it % 2 == 0) APPROVE else REJECT) }
        assertEquals(listOf("1", "2", "3", "4"), stored(subject).map { it.substringBefore(' ') })
    }

    /** 기다린 결정이 앞선 결정을 보고 다음 순번을 매긴다. */
    @ParameterizedTest
    @EnumSource(FirstReviewSubject::class)
    fun `a decision waits for the lock on its subject`(subject: FirstReviewSubject) {
        val (table, id) = if (subject == TOPIC) "topics" to script.topic else "contents" to script.content
        val (first, second) = jdbc.whileLocked(id, table) { waiting ->
            val first = CompletableFuture.supplyAsync { decide(subject, REJECT) }
            waiting(1)
            val second = CompletableFuture.supplyAsync { decide(subject, APPROVE) }
            waiting(2)
            assertNull(find(subject), "읽는 쪽은 기다리지 않고 저장하지 않은 결정도 보지 않는다")
            first to second
        }
        first.get(20, TimeUnit.SECONDS)
        assertEquals(second.get(20, TimeUnit.SECONDS).id, find(subject)?.id)
        assertEquals(listOf("1 REJECT", "2 APPROVE"), stored(subject))
    }

    @Test
    fun `a decision is not recorded outside a transaction`() {
        assertThrows(IllegalTransactionStateException::class.java) { append(TOPIC, APPROVE) }
        assertEquals(emptyList<String>(), stored(TOPIC) + stored(PRODUCTION))
    }

    private fun decide(
        subject: FirstReviewSubject, decision: ApprovalDecision, notes: String? = null, channel: UUID = this.channel,
    ): FirstReviewDecision = checkNotNull(
        transactions.execute {
            val (table, id) = if (subject == TOPIC) "topics" to script.topic else "contents" to script.content
            jdbc.sql("SELECT 1 FROM $table WHERE id = ? FOR NO KEY UPDATE").param(id).query().singleRow()
            append(subject, decision, notes, channel)
        },
    )

    private fun append(
        subject: FirstReviewSubject, decision: ApprovalDecision, notes: String? = null, channel: UUID = this.channel,
    ): FirstReviewDecision {
        val (id, version) = if (subject == TOPIC) script.topic to 1 else revision.id to revision.revisionNo
        return decisions.append(channel, subject, id, version, HASH, decision, notes, owner.id, "trace")
    }

    private fun find(subject: FirstReviewSubject, channel: UUID = this.channel): FirstReviewDecision? =
        decisions.findLatest(channel, subject, if (subject == TOPIC) script.topic else revision.id)

    /** 순번과 결정. */
    private fun stored(subject: FirstReviewSubject): List<String> = jdbc
        .sql("SELECT decision_no || ' ' || decision FROM approvals WHERE kind = ? AND subject_id = ? ORDER BY decision_no")
        .params(subject.name, if (subject == TOPIC) script.topic else revision.id).query(String::class.java).list().filterNotNull()

    private fun newScript() = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)

    private fun newChannel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
        jdbc.addMember(it, owner, "OWNER")
    }
}
