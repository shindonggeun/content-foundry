package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.HeldClaim
import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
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

/** 모든 실행보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = ResearchRunPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** `research_runs` */
@Repository
class JdbcResearchRunStore(private val jdbc: JdbcClient, private val json: JsonMapper) : ResearchRunStore {
    /** DB 는 작업의 종류와 주제, 회차를 견주지 않는다. 어긋나지 않게 모두 [job] 에서 옮긴다. */
    override fun insert(job: Job, requestedBy: UUID) {
        val topic = requireNotNull(job.topic.takeIf { job.type == JobType.TOPIC_RESEARCH }) { "조사 작업이 아닙니다" }
        jdbc.sql(
            """
            INSERT INTO research_runs (id, channel_id, topic_id, base_research_revision, started_by, requested_by)
            VALUES (:id, :channelId, :topicId, :researchRevision, 'USER', :requestedBy)
            """,
        )
            .param("id", job.id)
            .param("channelId", job.channelId)
            .param("topicId", topic.id)
            .param("researchRevision", topic.researchRevision)
            .param("requestedBy", requestedBy)
            .update()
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

    private fun heldClaims(saved: String) = json.readTree(saved).values().map {
        HeldClaim(
            claim = it.required("claim").intValue(),
            evidence = it.path("evidence").takeIf { index -> index.isInt }?.intValue(),
            reason = it.required("reason").stringValue(),
            statement = it.required("statement").stringValue(),
        )
    }
}
