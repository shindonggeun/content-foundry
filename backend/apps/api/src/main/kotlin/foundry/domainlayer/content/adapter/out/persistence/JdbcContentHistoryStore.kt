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
 * 콘텐츠의 기록은 모두 콘텐츠를 잠근 뒤에 적고 `created_at` 은 적는 시각이라, 나중에 커밋한 기록이 이미 읽은 쪽 앞에 끼지 않는다.
 * DB 의 시계가 뒤로 가지 않는다는 전제다.
 * 검수 요청은 기다리던 승인이 통과할 상태로 옮기므로, 트랜잭션을 시작한 시각을 쓰면 순서가 뒤집힌다. 콘텐츠를 잠그지 않고 기록을
 * 남기면 빠질 수 있다.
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
