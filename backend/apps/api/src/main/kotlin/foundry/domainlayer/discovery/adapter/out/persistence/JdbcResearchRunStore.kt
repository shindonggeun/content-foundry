package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.HeldClaim
import foundry.domainlayer.discovery.domain.model.ResearchHold
import foundry.domainlayer.discovery.domain.model.ResearchProgress
import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
import foundry.domainlayer.discovery.domain.model.ResearchStage
import foundry.domainlayer.discovery.domain.model.ResearchStarter
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** 모든 실행보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = ResearchRunPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

private const val NOTHING_OPEN = "open_message_id = NULL, open_generation = NULL"

/** `research_runs` */
@Repository
class JdbcResearchRunStore(private val jdbc: JdbcClient, private val json: JsonMapper) : ResearchRunStore {
    /** DB 는 작업의 종류와 주제, 회차를 견주지 않는다. 어긋나지 않게 모두 [job] 에서 옮긴다. */
    override fun insert(job: Job, startedBy: ResearchStarter, requestedBy: UUID) {
        val topic = requireNotNull(job.topic.takeIf { job.type == JobType.TOPIC_RESEARCH }) { "조사 작업이 아닙니다" }
        jdbc.sql(
            """
            INSERT INTO research_runs (id, channel_id, topic_id, base_research_revision, started_by, requested_by)
            VALUES (:id, :channelId, :topicId, :researchRevision, :startedBy, :requestedBy)
            """,
        )
            .param("id", job.id)
            .param("channelId", job.channelId)
            .param("topicId", topic.id)
            .param("researchRevision", topic.researchRevision)
            .param("startedBy", startedBy.name)
            .param("requestedBy", requestedBy)
            .update()
    }

    override fun find(jobId: UUID): ResearchProgress? = jdbc
        .sql("SELECT * FROM research_runs WHERE id = :id")
        .param("id", jobId)
        .query { rs, _ -> rs.toProgress() }
        .optional().getOrNull()

    override fun open(id: UUID, conversationId: UUID, answerId: UUID, generation: Int) = change(
        id, "conversation_id = :conversationId, open_message_id = :answerId, open_generation = :generation",
        "conversationId" to conversationId, "answerId" to answerId, "generation" to generation,
    )

    override fun clearOpen(id: UUID) = change(id, NOTHING_OPEN)

    override fun saveCollected(id: UUID) = change(
        id, "stage = 'VERIFY', claims_message_id = open_message_id, $NOTHING_OPEN",
        from = "stage IN ('COLLECT', 'REWRITE') AND open_message_id IS NOT NULL",
    )

    override fun saveRecorded(id: UUID, researchRevision: Int) = change(
        id, "stage = 'DRAFT', research_revision = :researchRevision", "researchRevision" to researchRevision,
        from = "stage IN ('VERIFY', 'REWRITE') AND open_message_id IS NULL",
    )

    override fun startRewrite(id: UUID) =
        change(id, "stage = 'REWRITE', rewrite_count = rewrite_count + 1", from = "stage = 'VERIFY'")

    override fun complete(id: UUID) = change(
        id, "stage = 'DONE', outcome = 'COMPLETED', draft_message_id = open_message_id, ended_at = clock_timestamp(), $NOTHING_OPEN",
        from = "stage = 'DRAFT' AND open_message_id IS NOT NULL",
    )

    override fun hold(id: UUID, reason: ResearchHold, claims: List<HeldClaim>) = change(
        id,
        "outcome = 'HELD', hold_reason = :reason, held_claims = CAST(:claims AS jsonb), ended_at = clock_timestamp(), $NOTHING_OPEN",
        "reason" to reason.name, "claims" to claims.takeIf { it.isNotEmpty() }?.let(::savedClaims),
    )

    /** [from] 은 앞 단계의 조건이다. 어긋나면 아무것도 고치지 않고 던진다. */
    private fun change(id: UUID, set: String, vararg params: Pair<String, Any?>, from: String = "TRUE") {
        val changed = jdbc.sql("UPDATE research_runs SET $set, updated_at = clock_timestamp() WHERE id = :id AND $from")
            .params(mapOf(*params)).param("id", id).update()
        check(changed == 1) { "조사 실행이 없거나 앞 단계가 아닙니다: $id" }
    }

    /** 실행과 작업의 상태를 나눠 읽으면 그 사이 끝난 작업이 어긋나 보인다. */
    override fun findByTopic(channelId: UUID, topicId: UUID, after: ResearchRunPosition?, limit: Int): List<ResearchRun> = jdbc
        .sql(
            """
            SELECT r.*, j.status
            FROM research_runs r JOIN jobs j ON j.id = r.id
            WHERE r.channel_id = :channelId AND r.topic_id = :topicId AND (r.created_at, r.id) < (:afterCreatedAt, :afterId)
            ORDER BY r.created_at DESC, r.id DESC
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("topicId", topicId)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toRun() }
        .list()

    private fun ResultSet.toProgress() = ResearchProgress(
        id = uuid("id"),
        topicId = uuid("topic_id"),
        startedByUser = getString("started_by") == ResearchStarter.USER.name,
        requestedBy = uuid("requested_by"),
        baseResearchRevision = getInt("base_research_revision"),
        stage = getString("stage").let { saved -> ResearchStage.entries.find { it.name == saved } },
        rewriteCount = getInt("rewrite_count"),
        conversationId = getObject("conversation_id", UUID::class.java),
        openMessageId = getObject("open_message_id", UUID::class.java),
        claimsMessageId = getObject("claims_message_id", UUID::class.java),
        researchRevision = getObject("research_revision") as Int?,
        ended = getString("outcome") != null,
    )

    private fun ResultSet.toRun() = ResearchRun(
        id = uuid("id"),
        status = JobStatus.valueOf(getString("status")),
        startedBy = getString("started_by"),
        baseResearchRevision = getInt("base_research_revision"),
        stage = getString("stage"),
        rewriteCount = getInt("rewrite_count"),
        conversationId = getObject("conversation_id", UUID::class.java),
        researchRevision = getObject("research_revision") as Int?,
        draftMessageId = getObject("draft_message_id", UUID::class.java),
        outcome = getString("outcome"),
        holdReason = getString("hold_reason"),
        heldClaims = getString("held_claims")?.let(::heldClaims).orEmpty(),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
        endedAt = instantOrNull("ended_at"),
    )

    private fun savedClaims(claims: List<HeldClaim>): String = json.createArrayNode().apply {
        claims.forEach {
            addObject().put("claim", it.claim).put("evidence", it.evidence).put("reason", it.reason).put("statement", it.statement)
        }
    }.toString()

    private fun heldClaims(saved: String) = json.readTree(saved).values().map {
        HeldClaim(
            claim = it.required("claim").intValue(),
            evidence = it.path("evidence").takeIf { index -> index.isInt }?.intValue(),
            reason = it.required("reason").stringValue(),
            statement = it.required("statement").stringValue(),
        )
    }
}
