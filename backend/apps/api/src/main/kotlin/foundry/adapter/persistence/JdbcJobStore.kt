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

/** 이 실행이 lease 를 아직 갖고 있다. CURRENT_TIMESTAMP 는 트랜잭션을 시작한 시각이라 잠금을 기다린 시간이 빠진다. */
private const val HOLDS_LEASE =
    "j.id = :jobId AND j.status = 'RUNNING' AND j.dispatch_generation = :generation " +
        "AND j.lease_token = :leaseToken AND j.lease_until > clock_timestamp()"

private const val WAITS_FOR =
    "j.status = 'WAITING_DEPENDENCY' AND j.id IN (SELECT d.job_id FROM job_dependencies d " +
        "WHERE d.depends_on_job_id = :completedJobId AND d.channel_id = :channelId)"

/** `jobs`, `job_attempts`, `job_dependencies` */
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

    override fun startAttempt(
        jobId: UUID, generation: Int, workerId: String, leaseTtl: Duration, commandEventId: UUID,
    ): AcceptedJob {
        val job = jdbc
            .sql(
                """
                UPDATE jobs
                SET status = 'RUNNING', attempt = attempt + 1, worker_id = :workerId, lease_token = :leaseToken,
                    lease_until = CURRENT_TIMESTAMP + :leaseMillis * INTERVAL '1 millisecond',
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = :jobId AND status = 'READY' AND dispatch_generation = :generation
                RETURNING id, channel_id, type, dispatch_generation, attempt, lease_token, trace_id, input::text AS input
                """,
            )
            .param("workerId", workerId)
            .param("leaseToken", UUID.randomUUID())
            .param("leaseMillis", leaseTtl.toMillis())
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
                    commandEventId = commandEventId,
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

    override fun extendLease(job: AcceptedJob, leaseTtl: Duration): Boolean {
        // 이 작업을 참조하는 행을 넣는 트랜잭션과 서로 막지 않는다
        lock(job.id, "NO KEY UPDATE")
        return jdbc
            .sql(
                """
                UPDATE jobs AS j SET lease_until = clock_timestamp() + :leaseMillis * INTERVAL '1 millisecond'
                WHERE $HOLDS_LEASE
                """,
            )
            .holder(job)
            .param("leaseMillis", leaseTtl.toMillis())
            .update() == 1
    }

    override fun succeed(job: AcceptedJob): Job? {
        lock(job.id, "UPDATE")
        val done = jdbc
            .sql(
                """
                UPDATE jobs AS j
                SET status = 'SUCCEEDED', lease_token = NULL, lease_until = NULL, worker_id = NULL,
                    updated_at = clock_timestamp()
                WHERE $HOLDS_LEASE
                RETURNING $JOB_COLUMNS
                """,
            )
            .holder(job)
            .query { rs, _ -> rs.toJob() }
            .optional().orElse(null) ?: return null
        val closed = jdbc
            .sql(
                """
                UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = 'SUCCEEDED'
                WHERE job_id = :jobId AND attempt_no = :attempt AND ended_at IS NULL
                """,
            )
            .param("jobId", job.id)
            .param("attempt", job.attempt)
            .update()
        check(closed == 1) { "열린 시도가 없습니다: ${job.id} ${job.attempt}" }
        return done
    }

    /** 같은 작업을 두 이벤트가 함께 열어도, 뒤의 것은 잠금을 기다린 뒤 상태를 다시 보고 지나간다. */
    override fun releaseDependents(completedJobId: UUID, channelId: UUID): List<Job> {
        // UPDATE 가 잠그는 순서는 실행 계획에 달려 있어, 후속이 여럿이면 두 결합이 서로를 기다릴 수 있다
        jdbc.sql("SELECT 1 FROM jobs j WHERE $WAITS_FOR ORDER BY j.id FOR UPDATE")
            .param("completedJobId", completedJobId)
            .param("channelId", channelId)
            .query().listOfRows()
        return jdbc
            .sql(
                """
                UPDATE jobs AS j SET status = 'READY', updated_at = CURRENT_TIMESTAMP
                WHERE $WAITS_FOR
                  AND NOT EXISTS (SELECT 1 FROM job_dependencies d JOIN jobs p ON p.id = d.depends_on_job_id
                                  WHERE d.job_id = j.id AND p.status <> 'SUCCEEDED')
                RETURNING $JOB_COLUMNS
                """,
            )
            .param("completedJobId", completedJobId)
            .param("channelId", channelId)
            .query { rs, _ -> rs.toJob() }
            .list()
    }

    /**
     * lease 를 검사하기 전에 따로 잠근다. UPDATE 하나로 하면, 다른 트랜잭션이 행을 잠그기만 하고 끝났을 때
     * 기다리기 전에 검사한 만료 시각을 다시 보지 않는다.
     */
    private fun lock(jobId: UUID, strength: String) {
        jdbc.sql("SELECT 1 FROM jobs WHERE id = :jobId FOR $strength").param("jobId", jobId).query().listOfRows()
    }

    private fun JdbcClient.StatementSpec.holder(job: AcceptedJob) =
        param("jobId", job.id).param("generation", job.generation).param("leaseToken", job.leaseToken)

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
