package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.ContentHistoryEvent
import foundry.domainlayer.content.application.port.out.ContentHistoryStore
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * revision 의 감사 기록은 revision ID 를 가리키므로 `content_revisions` 를 거쳐 찾는다.
 *
 * `created_at` 은 트랜잭션을 시작한 시각이다. 지금은 먼저 시작하고 늦게 커밋한 쪽이 거절되어 순서가 어긋나지 않는다.
 * 편집과 주장 연결은 버전, 승인은 현재 revision 과 상태를 비교한다. 재승인은 앞에 끝난 승인이 있으면 음성이 같아 거절되고,
 * 반려나 편집이 있으면 상태가 달라 거절된다. 이런 비교 없이 콘텐츠의 기록을 남기거나, 기다리던 승인이 통과할
 * 상태로 옮기는 기록이 생기면 이미 읽은 쪽 앞에 끼어 빠질 수 있다.
 */
internal const val FIND_CONTENT_HISTORY_SQL = """
    SELECT e.id, e.created_at, e.action, e.trace_id, e.revision_no FROM (
        SELECT a.id, a.created_at, a.action, a.trace_id, CAST(NULL AS integer) AS revision_no
        FROM audit_log a
        WHERE a.entity_type = 'CONTENT' AND a.entity_id = :contentId AND a.channel_id = :channelId
          AND (a.created_at, a.id) > (:afterCreatedAt, :afterId)
        UNION ALL
        SELECT a.id, a.created_at, a.action, a.trace_id, r.revision_no
        FROM content_revisions r
        JOIN audit_log a
          ON a.entity_type = 'CONTENT_REVISION' AND a.entity_id = r.id AND a.channel_id = r.channel_id
        WHERE r.content_id = :contentId AND r.channel_id = :channelId
          AND (a.created_at, a.id) > (:afterCreatedAt, :afterId)
    ) e
    ORDER BY e.created_at, e.id
    LIMIT :limit
"""

/** 모든 기록보다 앞. */
private val START = ContentPosition(Instant.EPOCH, UUID(0, 0))

/** `audit_log` 의 콘텐츠 기록 */
@Repository
class JdbcContentHistoryStore(private val jdbc: JdbcClient) : ContentHistoryStore {
    override fun find(
        channelId: UUID,
        contentId: UUID,
        after: ContentPosition?,
        limit: Int,
    ): List<ContentHistoryEvent> = jdbc.sql(FIND_CONTENT_HISTORY_SQL)
        .param("channelId", channelId)
        .param("contentId", contentId)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toEvent() }
        .list()

    private fun ResultSet.toEvent() = ContentHistoryEvent(
        id = uuid("id"),
        occurredAt = instant("created_at"),
        type = getString("action"),
        traceId = getString("trace_id"),
        revisionNo = getObject("revision_no", Int::class.javaObjectType),
    )
}
