package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

/** 끝나지 않은 상태. */
internal val OPEN_STATUSES = listOf(
    JobStatus.WAITING_DEPENDENCY, JobStatus.READY, JobStatus.RUNNING, JobStatus.RETRY_WAIT,
    JobStatus.AWAITING_INPUT, JobStatus.BLOCKED, JobStatus.NEEDS_RECONCILIATION,
)

/** RUNNING 의 updated_at 은 수락한 시각이다. heartbeat 는 lease_until 만 바꾼다. */
internal val OPEN_JOBS_SQL = """
    SELECT type, status, count(*) AS jobs,
        GREATEST(0, EXTRACT(EPOCH FROM CURRENT_TIMESTAMP - min(GREATEST(updated_at, next_run_at)))) AS oldest_seconds,
        count(*) FILTER (WHERE status = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP) AS expired_leases
    FROM jobs WHERE status IN (${OPEN_STATUSES.joinToString { "'$it'" }})
    GROUP BY type, status
"""

/** status 를 파라미터로 바꾸면 부분 인덱스(`outbox_events_pending_idx`)를 타지 못한다. */
internal const val PENDING_EVENTS_SQL = """
    SELECT count(*) AS events, COALESCE(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP - min(available_at)), 0) AS oldest_seconds
    FROM outbox_events WHERE status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP
"""

/** [type] 이 null 이면 이 버전이 모르는 종류다. */
class OpenJobs(val type: JobType?, val status: JobStatus, val count: Long, val oldestSeconds: Double, val expiredLeases: Long)

class WorkflowStats(val jobs: List<OpenJobs>, val pendingEvents: Long, val oldestPendingSeconds: Double)

/** 운영 지표용 집계. 나이는 DB 시각으로 센다. 두 문장을 따로 읽어 서로 다른 순간일 수 있다. */
@Repository
class JdbcWorkflowStats(private val jdbc: JdbcClient) {
    fun read(): WorkflowStats {
        val jobs = jdbc.sql(OPEN_JOBS_SQL).query { rs, _ ->
            OpenJobs(
                type = JobType.entries.find { it.name == rs.getString("type") },
                status = JobStatus.valueOf(rs.getString("status")),
                count = rs.getLong("jobs"),
                oldestSeconds = rs.getDouble("oldest_seconds"),
                expiredLeases = rs.getLong("expired_leases"),
            )
        }.list()
        return jdbc.sql(PENDING_EVENTS_SQL)
            .query { rs, _ -> WorkflowStats(jobs, rs.getLong("events"), rs.getDouble("oldest_seconds")) }.single()
    }
}
