package foundry.adapter.persistence

import foundry.application.job.AcceptedJob
import foundry.application.job.Job
import foundry.application.job.JobAttempt
import foundry.application.job.JobForAcceptance
import foundry.application.job.JobStatus
import foundry.application.job.JobStore
import foundry.application.job.JobType
import foundry.application.job.NewJob
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Duration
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

    override fun lockForAcceptance(jobId: UUID): JobForAcceptance? = jdbc
        .sql(
            """
            SELECT channel_id, type, subject_version, status, dispatch_generation, attempt, max_attempts,
                next_run_at <= CURRENT_TIMESTAMP AS due
            FROM jobs WHERE id = :jobId FOR UPDATE
            """,
        )
        .param("jobId", jobId)
        .query { rs, _ ->
            JobForAcceptance(
                channelId = rs.uuid("channel_id"),
                type = JobType.valueOf(rs.getString("type")),
                subjectVersion = rs.getInt("subject_version"),
                status = JobStatus.valueOf(rs.getString("status")),
                generation = rs.getInt("dispatch_generation"),
                attempt = rs.getInt("attempt"),
                maxAttempts = rs.getInt("max_attempts"),
                due = rs.getBoolean("due"),
            )
        }
        .optional().orElse(null)

    override fun startAttempt(jobId: UUID, generation: Int, workerId: String, leaseTtl: Duration): AcceptedJob {
        val job = jdbc
            .sql(
                """
                UPDATE jobs
                SET status = 'RUNNING', attempt = attempt + 1, worker_id = :workerId, lease_token = :leaseToken,
                    lease_until = CURRENT_TIMESTAMP + :leaseSeconds * INTERVAL '1 second',
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = :jobId AND status = 'READY' AND dispatch_generation = :generation
                RETURNING id, channel_id, type, dispatch_generation, attempt, lease_token, trace_id, input::text AS input
                """,
            )
            .param("workerId", workerId)
            .param("leaseToken", UUID.randomUUID())
            .param("leaseSeconds", leaseTtl.toSeconds())
            .param("jobId", jobId)
            .param("generation", generation)
            .query { rs, _ ->
                AcceptedJob(
                    id = rs.uuid("id"),
                    channelId = rs.uuid("channel_id"),
                    type = JobType.valueOf(rs.getString("type")),
                    generation = rs.getInt("dispatch_generation"),
                    attempt = rs.getInt("attempt"),
                    leaseToken = rs.uuid("lease_token"),
                    traceId = rs.getString("trace_id"),
                    input = json.readValue(rs.getString("input"), object : TypeReference<Map<String, String>>() {}),
                )
            }
            .single()
        jdbc.sql(
            """
            INSERT INTO job_attempts (id, channel_id, job_id, attempt_no, dispatch_generation, worker_id, trace_id)
            VALUES (:id, :channelId, :jobId, :attempt, :generation, :workerId, :traceId)
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", job.channelId)
            .param("jobId", job.id)
            .param("attempt", job.attempt)
            .param("generation", job.generation)
            .param("workerId", workerId)
            .param("traceId", job.traceId)
            .update()
        return job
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
