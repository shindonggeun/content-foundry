package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.application.port.out.EvidenceDecisionStore
import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestPostgres
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.insertDecision
import foundry.support.randomSlug
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P2-51: V35 의 근거 승인. 저장소로 쓰고 읽고, 앱이 만들지 않는 행도 거절하는지 SQL 로 확인한다. */
@PostgresApiTest
class EvidenceDecisionPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val store: EvidenceDecisionStore,
    private val scripts: ScriptApprovalStore,
    private val topics: TopicStore,
    private val archives: ArchiveStore,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val mine = Research()

    /** 주장 둘을 봉인한 첫 조사 회차가 있는 주제. */
    private inner class Research(val channel: UUID = newChannel()) {
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val topic = script.topic

        init {
            script.research(1)
        }

        fun decide(decision: ApprovalDecision, researchRevision: Int = 1, notes: String? = null): EvidenceDecision =
            transactions.execute {
                topics.lock(channel, topic)
                store.append(channel, topic, researchRevision, HASH, decision, notes, owner.id, "trace")
            }

        fun row(): Map<String, Any?> = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "kind" to "EVIDENCE", "subject_id" to topic, "topic_id" to topic,
            "subject_version" to 1, "subject_hash" to HASH, "decision_no" to 1, "decision" to "APPROVE", "actor_id" to owner.id,
            "trace_id" to "trace",
        )
    }

    @Test
    fun `decisions are numbered per topic and the last one is read back`() {
        assertNull(store.findLatest(mine.channel, mine.topic))
        mine.decide(ApprovalDecision.REJECT, notes = "표를 다시 확인")
        mine.script.research(2)
        val saved = mine.decide(ApprovalDecision.APPROVE, researchRevision = 2)
        val last = checkNotNull(store.findLatest(mine.channel, mine.topic))
        listOf(saved, last).forEach {
            assertEquals(listOf(mine.topic, 2, HASH, null), listOf(it.topicId, it.researchRevision, it.subjectHash, it.notes))
            assertEquals(saved.id to ApprovalDecision.APPROVE, it.id to it.decision)
        }
        assertEquals(saved.decidedAt, last.decidedAt)
        assertEquals(listOf("1 1 REJECT 표를 다시 확인", "2 2 APPROVE -"), decisions(mine))

        val sibling = Research(mine.channel)
        assertNull(store.findLatest(mine.channel, sibling.topic))
        sibling.decide(ApprovalDecision.APPROVE)
        assertEquals(listOf("1 1 APPROVE -"), decisions(sibling))
        assertNull(store.findLatest(Research().channel, mine.topic))
    }

    @Test
    fun `a decision names the last sealed research revision of its topic`() {
        val unresearched = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), mine.channel).topic
        // 같은 채널의 조사한 적 없는 주제와, 첫 회차를 봉인한 다른 채널의 주제
        listOf(unresearched, Research().topic).forEach { refused("evidence_fk", "topic_id" to it, "subject_id" to it) }
        refused("evidence_fk", "subject_version" to 2)
        assertRejected("approvals_evidence_fk") {
            transactions.executeWithoutResult {
                insert("claim_packs", mapOf("channel_id" to mine.channel, "topic_id" to mine.topic, "research_revision" to 2))
                insert("approvals", mine.row() + ("subject_version" to 2))
            }
        }
        mine.script.research(2)
        refused("evidence_latest")
        refused("evidence_latest", "decision" to "REJECT")
        assertEquals(emptyList<String>(), decisions(mine))
        insert("approvals", mine.row() + ("subject_version" to 2))
    }

    @Test
    fun `a decision names only its topic`() {
        val revision = mine.script.edit()
        refused("subject", "topic_id" to null)
        refused("subject", "subject_id" to UUID.randomUUID())
        // 회차와 revision 의 번호가 모두 1이라 두 FK 는 통과한다
        refused("subject", "revision_id" to revision.id)
        refused("subject", "revision_id" to revision.id, "topic_id" to null, "subject_id" to revision.id)
        refused("subject", "kind" to "SCRIPT")
        refused("subject", "kind" to "SCRIPT", "revision_id" to revision.id, "subject_id" to revision.id)
        refused("kind", "kind" to "RENDER")
        refused("subject_hash_format", "subject_hash" to "A".repeat(64))
        // 채널의 지금 제작 설정과 모두 같아도 받지 않는다
        refused("production_settings_complete", *jdbc.approvedSettings(mine.channel).toList().toTypedArray())
        refused("production_settings_complete", "voice_id" to "voice-a")
        refused("production_settings_complete", "voice_source" to "APP_SPEECH")
        insert("approvals", mine.row())
        refused("subject_decision_no_key")
        assertEquals(1, decisions(mine).size)
    }

    @Test
    fun `decisions never change`() {
        mine.decide(ApprovalDecision.APPROVE)
        listOf("UPDATE approvals SET decision = 'REJECT' WHERE topic_id = ?", "DELETE FROM approvals WHERE topic_id = ?").forEach {
            assertRejected("append-only table: approvals") { jdbc.sql(it).param(mine.topic).update() }
        }
        assertRejected("append-only table: approvals") { jdbc.sql("TRUNCATE approvals CASCADE").update() }
    }

    @Test
    fun `an archived channel takes no decision`() {
        val archive = "UPDATE channels SET archived_at = %s WHERE id = '${mine.channel}'"
        jdbc.sql(archive.format("now()")).update()
        val failure = assertThrows(RuntimeException::class.java) { mine.decide(ApprovalDecision.REJECT) }
        assertTrue(archives.isArchivedWrite(failure), "$failure")
        assertEquals(emptyList<String>(), decisions(mine))
        jdbc.sql(archive.format("NULL")).update()
        mine.decide(ApprovalDecision.REJECT)
    }

    /** 근거 승인에는 revision 이 없다. 대본 승인 자리에 적으면 같은 채널의 것이어도 거절한다. */
    @Test
    fun `script work cannot point at an evidence approval`() {
        val revision = mine.script.edit()
        val evidence = mine.decide(ApprovalDecision.APPROVE).id
        assertRejected("jobs_script_approval_fk") { mine.script.start(revision, evidence) }
        val track = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to mine.channel, "revision_id" to revision.id,
            "script_approval_id" to evidence, "voice_id" to "voice-a", "line_count" to 1, "input_hash" to HASH,
        )
        assertRejected("narration_tracks_follow_approval") { insert("narration_tracks", track) }
        // 음색을 보는 트리거가 먼저 거절해 FK 가 보이지 않는다. 트리거를 끈 트랜잭션에서 확인하고 되돌린다
        assertRejected("narration_tracks_approval_fk") {
            transactions.executeWithoutResult {
                jdbc.sql("ALTER TABLE narration_tracks DISABLE TRIGGER narration_tracks_follow_approval").update()
                insert("narration_tracks", track)
            }
        }
    }

    /** 이전 앱은 topic_id 를 모른다. 근거 승인이 있어도 그 앱의 대본 승인이 저장되고 대본 승인만 읽는다. */
    @Test
    fun `script approvals of the previous version keep working`() {
        val revision = mine.script.edit()
        mine.decide(ApprovalDecision.APPROVE)
        val script = jdbc.insertDecision(mine.channel, revision.id, revision.revisionNo, HASH, no = 1, "APPROVE", owner.id)
        assertEquals(listOf(script), scripts.findByRevision(mine.channel, revision.id, limit = 10).map { it.id })
        assertEquals(emptyList<UUID>(), scripts.findByRevision(mine.channel, mine.topic, limit = 10).map { it.id })
    }

    /** 주제를 잠그지 않고 쓰는 코드가 생겨도, 저장 중인 회차를 기다렸다가 바뀐 최근 회차로 판단한다. */
    @Test
    fun `a decision waits for new research and new research waits for a decision`() {
        val pack = "'${mine.channel}', '${mine.topic}', 2"
        val nextResearch = listOf(
            "SELECT 1 FROM topics WHERE id = '${mine.topic}' FOR UPDATE",
            "INSERT INTO claim_packs VALUES ($pack)",
            "INSERT INTO claim_pack_claims VALUES ($pack, 1, gen_random_uuid(), 1, '주장', '범위', 'FACT')",
            "INSERT INTO claim_pack_seals VALUES ($pack)",
        )
        holding(nextResearch) { refused("evidence_latest") }
        assertEquals(emptyList<String>(), decisions(mine))

        val row = mine.row() + ("subject_version" to 2)
        holding(listOf("INSERT INTO approvals (${row.keys.joinToString()}) VALUES (${row.values.joinToString { "'$it'" }})")) {
            transactions.executeWithoutResult {
                topics.lock(mine.channel, mine.topic)
                assertEquals(1, decisions(mine).size, "기다린 뒤라 결정이 보인다")
            }
        }
    }

    @Test
    fun `decisions made at once are numbered one after another`() {
        concurrently(4) { mine.decide(if (it % 2 == 0) ApprovalDecision.APPROVE else ApprovalDecision.REJECT) }
        assertEquals(listOf("1", "2", "3", "4"), decisions(mine).map { it.substringBefore(' ') })
    }

    /** 순번, 회차, 결정, 메모. */
    private fun decisions(research: Research): List<String> = jdbc
        .sql(
            """
            SELECT concat_ws(' ', decision_no, subject_version, decision, COALESCE(notes, '-')) FROM approvals
            WHERE kind = 'EVIDENCE' AND channel_id = ? AND topic_id = ? ORDER BY decision_no
            """,
        )
        .params(research.channel, research.topic).query { row, _ -> row.getString(1) }.list()

    /** [statements] 를 커밋하지 않은 동안 [blocked] 를 시작하고, 기다리는 것을 본 뒤 커밋한다. */
    private fun holding(statements: List<String>, blocked: () -> Unit) = TestPostgres.connect().use { holder ->
        holder.autoCommit = false
        holder.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
        val waiting = CompletableFuture.runAsync(blocked)
        await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
        holder.commit()
        waiting.get(20, TimeUnit.SECONDS)
    }

    private fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
        assertRejected("approvals_$constraint") { insert("approvals", mine.row() + changes) }

    /** 의도한 제약이 거절했는지 이름으로 확인한다. */
    private fun assertRejected(constraint: String, change: () -> Unit) {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
    }

    private fun insert(table: String, row: Map<String, Any?>) {
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES (${row.keys.joinToString { "?" }})")
            .params(row.values.toList()).update()
    }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        insert("channels", mapOf("id" to it, "slug" to randomSlug(), "locale" to "ko-KR", "zone_id" to "Asia/Seoul"))
        jdbc.addMember(it, owner, "OWNER")
    }

    private companion object {
        val HASH = stableHash("a")
    }
}
