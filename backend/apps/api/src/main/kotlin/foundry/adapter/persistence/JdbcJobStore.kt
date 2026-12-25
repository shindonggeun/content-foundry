package foundry.adapter.persistence

import foundry.application.job.Job
import foundry.application.job.JobAttempt
import foundry.application.job.JobStatus
import foundry.application.job.JobStore
import foundry.application.job.JobType
import foundry.application.job.NewJob
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID

private const val JOB_COLUMNS =
    "j.id, j.channel_id, j.subject_version, j.type, j.status, j.dispatch_generation, j.next_run_at, " +
        "j.last_error_code, j.trace_id, j.created_at, j.updated_at"

/** `jobs`, `job_attempts` */
@Repository
class JdbcJobStore(private val jdbc: JdbcClient, private val json: JsonMapper) : JobStore {
    override fun insertReady(job: NewJob): Job = jdbc
        .sql(
            """
            INSERT INTO jobs AS j
                (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, input, status, trace_id)
            VALUES (:id, :channelId, 'CHANNEL', :channelId, 0, :type, :hash, CAST(:input AS jsonb), 'READY', :traceId)
            RETURNING $JOB_COLUMNS
            """,
        )
        .param("id", job.id)
        .param("channelId", job.channelId)
        .param("type", job.type.name)
        .param("hash", job.parameterHash)
        .param("input", json.writeValueAsString(job.input))
        .param("traceId", job.traceId)
        .query { rs, _ -> rs.toJob() }
        .single()

    /** 상태와 시도를 한 문장으로 읽는다. 나눠 읽으면 그 사이 바뀐 값이 섞인다. */
    override fun findByMember(jobId: UUID, userId: UUID): Job? {
        val rows = jdbc
            .sql(
                """
                SELECT $JOB_COLUMNS, a.attempt_no, a.started_at, a.ended_at, a.outcome
                FROM jobs j
                JOIN channel_members m ON m.channel_id = j.channel_id AND m.user_id = :userId
                LEFT JOIN job_attempts a ON a.job_id = j.id
                WHERE j.id = :jobId
                ORDER BY a.attempt_no
                """,
            )
            .param("userId", userId)
            .param("jobId", jobId)
            .query { rs, _ -> rs.toJob() to rs.toAttempt() }
            .list()
        return rows.firstOrNull()?.first?.copy(attempts = rows.mapNotNull { it.second })
    }

    private fun ResultSet.toJob() = Job(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        subjectVersion = getInt("subject_version"),
        type = JobType.valueOf(getString("type")),
        status = JobStatus.valueOf(getString("status")),
        dispatchGeneration = getInt("dispatch_generation"),
        nextRunAt = instant("next_run_at"),
        lastErrorCode = getString("last_error_code"),
        traceId = getString("trace_id"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
    )

    /** 시도가 없으면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
    private fun ResultSet.toAttempt(): JobAttempt? {
        val attemptNo = getInt("attempt_no")
        if (wasNull()) return null
        return JobAttempt(attemptNo, instant("started_at"), instantOrNull("ended_at"), getString("outcome"))
    }
}
