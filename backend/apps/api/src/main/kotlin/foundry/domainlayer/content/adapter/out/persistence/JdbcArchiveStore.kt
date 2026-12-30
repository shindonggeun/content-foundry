package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.ArchiveStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.SQLException
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

@Repository
class JdbcArchiveStore(private val jdbc: JdbcClient) : ArchiveStore {
    override fun lockedStatus(channelId: UUID, contentId: UUID?): Boolean? {
        val query = if (contentId == null) {
            jdbc.sql("SELECT archived_at IS NOT NULL FROM channels WHERE id = ? FOR NO KEY UPDATE").param(channelId)
        } else {
            jdbc.sql("SELECT archived_at IS NOT NULL FROM contents WHERE channel_id = ? AND id = ? FOR NO KEY UPDATE")
                .params(channelId, contentId)
        }
        return query.query(Boolean::class.javaObjectType).optional().getOrNull()
    }

    // 기한이 지난 답변은 기존 대화 만료 규칙으로 닫아 늦은 heartbeat가 다시 살리지 못하게 한다.
    override fun blocker(channelId: UUID, contentId: UUID?): String? {
        jdbc.sql(
            """
            UPDATE conversation_messages m
            SET state = 'INTERRUPTED', reason = 'SERVER_STOPPED', alive_until = NULL, finished_at = clock_timestamp()
            FROM conversations c
            WHERE c.id = m.conversation_id AND c.channel_id = :channel
              AND (CAST(:target AS uuid) IS NULL OR c.content_id = :target)
              AND m.state = 'STREAMING' AND m.alive_until < clock_timestamp()
            """,
        ).param("channel", channelId).param("target", contentId).update()
        return findBlocker(channelId, contentId)
    }

    // 잠금 대기 전에 만든 스냅샷을 재사용하지 않는다. 이전 대본을 대상으로 한 작업도 확인한다.
    private fun findBlocker(channelId: UUID, contentId: UUID?): String? = jdbc.sql(
        """
        WITH related AS (
            SELECT j.id, j.status FROM jobs j
            WHERE j.channel_id = :channel
              AND (CAST(:target AS uuid) IS NULL OR j.revision_id IN
                   (SELECT id FROM content_revisions WHERE content_id = :target))
        )
        SELECT CASE
          WHEN EXISTS (SELECT FROM provider_requests p JOIN related j ON j.id = p.job_id
                       WHERE p.state IN ('RESERVED','SUBMITTED','UNKNOWN'))
            THEN '결과가 확정되지 않은 외부 요청이 있습니다. 요청을 대조한 뒤 보관하세요.'
          WHEN EXISTS (SELECT FROM related WHERE status = 'NEEDS_RECONCILIATION')
            THEN '결과를 대조해야 하는 작업이 있습니다. 대조를 마친 뒤 보관하세요.'
          WHEN EXISTS (SELECT FROM related WHERE status NOT IN ('SUCCEEDED','FAILED','CANCELLED'))
            THEN '진행 중인 작업이 있습니다. 완료하거나 취소한 뒤 보관하세요.'
          WHEN CAST(:target AS uuid) IS NULL AND EXISTS (
              SELECT FROM assets WHERE channel_id = :channel AND status = 'PENDING' AND expires_at > clock_timestamp())
            THEN '업로드 중인 파일이 있습니다. 업로드를 끝내거나 만료된 뒤 보관하세요.'
          WHEN EXISTS (SELECT FROM conversations c JOIN conversation_messages m ON m.conversation_id = c.id
                       WHERE c.channel_id = :channel AND (CAST(:target AS uuid) IS NULL OR c.content_id = :target)
                         AND m.state = 'STREAMING')
            THEN '답변을 받는 중입니다. 답변을 마치거나 중지한 뒤 보관하세요.'
        END
        """,
    ).param("channel", channelId).param("target", contentId).query(String::class.java).optional().getOrNull()

    override fun setArchived(channelId: UUID, contentId: UUID?, archived: Boolean) {
        val at = if (archived) "clock_timestamp()" else "NULL"
        val changed = if (contentId == null) {
            jdbc.sql("UPDATE channels SET archived_at = $at WHERE id = ?").param(channelId).update()
        } else {
            jdbc.sql(
                "UPDATE contents SET archived_at = $at, version = version + 1, updated_at = clock_timestamp() " +
                    "WHERE channel_id = ? AND id = ?",
            ).params(channelId, contentId).update()
        }
        check(changed == 1)
    }

    override fun isArchivedWrite(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.any { it is SQLException && it.sqlState == "CF001" }
}
