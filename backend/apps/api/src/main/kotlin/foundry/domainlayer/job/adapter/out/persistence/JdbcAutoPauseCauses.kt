package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.AutoPauseCauses
import foundry.domainlayer.job.domain.model.AutoPauseCause
import foundry.domainlayer.job.domain.model.AutoPauseReason
import foundry.domainlayer.job.domain.model.AutoPauseRule
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/**
 * 끝난 작업의 `updated_at` 은 끝난 시각이다. 다시 시도하면 끝난 상태에서 벗어난다. 재개한 시각은 고칠 수 없는 `audit_log` 에서 읽는다.
 *
 * 접수한 시각의 경계를 CURRENT_TIMESTAMP 로 두어 `jobs_channel_created_idx` 로 읽는다. clock_timestamp() 는 범위 조건이 되지 못한다.
 */
internal fun autoPauseSql(byChannel: Boolean) = """
    WITH recent AS (
        SELECT j.channel_id, j.type, j.status, j.last_error_code, j.updated_at, j.id
        FROM channels c
        CROSS JOIN LATERAL (
            SELECT COALESCE(max(a.created_at), '-infinity') AS at
            FROM production_pause_state s
            JOIN audit_log a ON a.entity_type = 'PRODUCTION_PAUSE' AND a.entity_id = s.id AND a.action = 'PRODUCTION_RESUMED'
            WHERE s.scope = 'GLOBAL' OR s.channel_id = c.id
        ) resumed
        JOIN jobs j ON j.channel_id = c.id AND j.created_at > CURRENT_TIMESTAMP - :windowSeconds * INTERVAL '1 second'
        WHERE NOT EXISTS (SELECT 1 FROM production_pause_state s WHERE s.channel_id = c.id AND s.paused)
          AND j.updated_at > resumed.at
          AND (j.status = 'SUCCEEDED' OR (j.status IN ('FAILED', 'NEEDS_RECONCILIATION')
               AND COALESCE(j.last_error_code, '') <> ALL (string_to_array(:ignoredErrors, ','))))
          ${if (byChannel) "AND c.id = :channelId" else ""}
    ),
    ended AS (
        SELECT channel_id, type, status, last_error_code,
            row_number() OVER (PARTITION BY channel_id, type ORDER BY updated_at DESC, id) AS nth
        FROM recent WHERE status <> 'NEEDS_RECONCILIATION'
    )
    SELECT channel_id, 'UNRESOLVED_RESULTS' AS reason, count(*) AS jobs, NULL AS type, NULL AS error_code
    FROM recent WHERE status = 'NEEDS_RECONCILIATION'
    GROUP BY channel_id HAVING count(*) >= :unresolvedResults
    UNION ALL
    SELECT channel_id, 'REPEATED_ERROR', count(*), type, min(last_error_code)
    FROM ended WHERE nth <= :repeatedErrors
    GROUP BY channel_id, type
    HAVING count(*) = :repeatedErrors AND bool_and(status = 'FAILED') AND count(DISTINCT last_error_code) = 1
    ORDER BY channel_id, reason DESC, type
"""

/** `jobs`, `production_pause_state`, `audit_log` */
@Repository
class JdbcAutoPauseCauses(private val jdbc: JdbcClient) : AutoPauseCauses {
    override fun findAll(): List<AutoPauseCause> = read(null)

    override fun find(channelId: UUID): AutoPauseCause? = read(channelId).singleOrNull()

    /** 한 채널에 근거가 여럿이면 결과 불명을 먼저 쓴다. 사람이 대조할 것이 남아 있다. */
    private fun read(channelId: UUID?): List<AutoPauseCause> = jdbc.sql(autoPauseSql(byChannel = channelId != null))
        .param("windowSeconds", AutoPauseRule.WINDOW.toSeconds())
        .param("ignoredErrors", AutoPauseRule.IGNORED_ERRORS.joinToString(","))
        .param("unresolvedResults", AutoPauseRule.UNRESOLVED_RESULTS)
        .param("repeatedErrors", AutoPauseRule.REPEATED_ERRORS)
        .let { if (channelId == null) it else it.param("channelId", channelId) }
        .query { rs, _ ->
            AutoPauseCause(
                rs.uuid("channel_id"), AutoPauseReason.valueOf(rs.getString("reason")), rs.getInt("jobs"),
                rs.getString("type"), rs.getString("error_code"),
            )
        }
        .list().distinctBy { it.channelId }
}
