package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.AttemptEnd
import foundry.domainlayer.job.domain.model.AttemptOutcome
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobAttempt
import foundry.domainlayer.job.domain.model.JobPosition
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobTopic
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.NewJob
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private const val JOB_FIELDS =
    "j.id, j.channel_id, j.subject_version, j.type, j.status, j.dispatch_generation, j.next_run_at, " +
        "j.last_error_code, j.trace_id, j.created_at, j.updated_at, j.revision_id, j.script_approval_id, j.topic_id"

/** UPDATE 의 RETURNING 에서는 조인할 수 없어 `content_id` 를 하위 질의로 읽는다. */
private const val JOB_COLUMNS =
    "$JOB_FIELDS, (SELECT r.content_id FROM content_revisions r WHERE r.id = j.revision_id) AS content_id"

private const val JOB_READ_COLUMNS =
    "$JOB_FIELDS, r.content_id, (ch.archived_at IS NOT NULL OR c.archived_at IS NOT NULL) AS target_archived, " +
        "a.attempt_no, a.started_at, a.ended_at, a.outcome, a.error_code, a.problems"

private const val JOB_READ_JOINS = """
    JOIN channels ch ON ch.id = j.channel_id
    LEFT JOIN content_revisions r ON r.id = j.revision_id AND r.channel_id = j.channel_id
    LEFT JOIN contents c ON c.id = r.content_id AND c.channel_id = j.channel_id
    LEFT JOIN job_attempts a ON a.job_id = j.id
"""

/** 모든 작업보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = JobPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** 이 실행이 lease 를 아직 갖고 있다. CURRENT_TIMESTAMP 는 트랜잭션을 시작한 시각이라 잠금을 기다린 시간이 빠진다. */
private const val HOLDS_LEASE =
    "j.id = :jobId AND j.status = 'RUNNING' AND j.dispatch_generation = :generation " +
        "AND j.lease_token = :leaseToken AND j.lease_until > clock_timestamp()"

/** 이 빌드가 아는 종류. 종류 목록은 비어 있을 수 있어 쉼표로 이은 값으로 넘긴다. IN 은 빈 목록에서 문법 오류가 난다. */
internal const val KNOWN_TYPE = "j.type = ANY (string_to_array(:types, ','))"

/**
 * 지금 정지하지 않은 채널. `ProductionPausePolicy` 가 `Start()` 를 막는 범위와 같아야 한다. 여기만 넓으면 보류한 작업이 재개해도
 * 나오지 않는다. LIMIT 앞에서 걸러야 정지한 채널의 작업이 묶음을 채워 다른 채널을 밀어내지 않는다. 읽은 직후의 정지는 worker 가
 * 명령을 받을 때 다시 본다.
 *
 * `<> ALL (ARRAY(...))` 로 쓰면 채널이 적을 때 남는 행이 거의 없다고 추정해, 때가 된 행을 모두 읽고 정렬한 뒤 20개를 고른다.
 * 채널 정지의 `channel_id` 는 NULL 일 수 없어(V28) NOT IN 이 안전하다.
 */
private const val NOT_PAUSED = """
    NOT EXISTS (SELECT 1 FROM production_pause_state WHERE scope = 'GLOBAL' AND paused)
    AND j.channel_id NOT IN (SELECT channel_id FROM production_pause_state WHERE scope = 'CHANNEL' AND paused)
"""

/** 실행 중에 취소했고 앞의 lease 가 끝나지 않았다. 앞의 실행은 그때까지 취소된 줄 모르고 요청을 보낼 수 있다. */
private const val CANCELLED_BUT_LEASED = """
    j.status = 'CANCELLED' AND j.next_run_at > clock_timestamp()
    -- next_run_at 은 실행 중에 취소했으면 앞 lease 의 끝이다
    AND (SELECT a.outcome FROM job_attempts a WHERE a.job_id = j.id ORDER BY a.attempt_no DESC LIMIT 1) = 'CANCELLED'
"""

private const val WAITS_FOR =
    "j.status = 'WAITING_DEPENDENCY' AND $KNOWN_TYPE AND j.id IN (SELECT d.job_id FROM job_dependencies d " +
        "WHERE d.depends_on_job_id = :completedJobId AND d.channel_id = :channelId)"

internal fun typeNames(types: Collection<JobType>) = types.joinToString(",") { it.name }

/** 주제마다 끝나지 않은 조사 작업은 하나(V41). */
private const val OPEN_RESEARCH_KEY = "jobs_open_topic_research_key"

private const val OF_CONTENT = "AND j.revision_id IN (SELECT r.id FROM content_revisions r WHERE r.content_id = :contentId)"

/** 콘텐츠와 주제의 조건은 거를 때만 붙인다. `:contentId IS NULL OR` 로 쓰면 인덱스를 타지 못하고 채널의 작업을 모두 훑는다. */
internal fun listSql(byContent: Boolean = false, byTopic: Boolean = false) = """
    WITH page AS (
        SELECT * FROM jobs j
        WHERE j.channel_id = :channelId AND $KNOWN_TYPE
          AND (CAST(:status AS varchar) IS NULL OR j.status = :status)
          ${if (byContent) OF_CONTENT else ""}
          ${if (byTopic) "AND j.topic_id = :topicId" else ""}
          AND (j.created_at, j.id) < (:afterCreatedAt, :afterId)
        ORDER BY j.created_at DESC, j.id DESC
        LIMIT :limit
    )
    SELECT $JOB_READ_COLUMNS
    FROM page j $JOB_READ_JOINS
    ORDER BY j.created_at DESC, j.id DESC, a.attempt_no
    """

/*
 * 아래 세 문장의 시각은 CURRENT_TIMESTAMP 로 비교한다. clock_timestamp() 는 부를 때마다 달라 부분 인덱스
 * (`jobs_retry_due_idx`, `jobs_lease_expiry_idx`)의 범위 조건이 되지 못하고, 그 상태의 행을 모두 읽어 거른다.
 * 트랜잭션을 시작한 시각이라 늦게 잡을 뿐이고, 기다리지 않고 잠근 뒤 PostgreSQL 이 바뀐 행의 조건을 다시 검사한다.
 */
internal const val RELEASE_DUE_SQL = """
    WITH due AS (
        SELECT j.id FROM jobs j
        WHERE j.status = 'RETRY_WAIT' AND j.next_run_at <= CURRENT_TIMESTAMP AND $KNOWN_TYPE AND $NOT_PAUSED
        ORDER BY j.next_run_at, j.created_at LIMIT :limit FOR NO KEY UPDATE SKIP LOCKED
    )
    UPDATE jobs AS j
    SET status = 'READY', dispatch_generation = j.dispatch_generation + 1, updated_at = clock_timestamp()
    FROM due WHERE j.id = due.id
    RETURNING $JOB_COLUMNS
"""

internal const val RECLAIM_EXPIRED_SQL = """
    WITH expired AS (
        SELECT j.id,
            CASE WHEN j.type = ANY (string_to_array(:externalTypes, ',')) THEN 'NEEDS_RECONCILIATION'
                 WHEN j.attempt >= j.max_attempts THEN 'FAILED'
                 ELSE 'READY' END AS next_status
        FROM jobs j
        WHERE j.status = 'RUNNING' AND j.lease_until < CURRENT_TIMESTAMP AND $KNOWN_TYPE
        ORDER BY j.lease_until LIMIT :limit FOR NO KEY UPDATE SKIP LOCKED
    )
    UPDATE jobs AS j
    SET status = expired.next_status,
        dispatch_generation = j.dispatch_generation + (expired.next_status = 'READY')::int,
        last_error_code = 'LEASE_EXPIRED',
        lease_token = NULL, lease_until = NULL, worker_id = NULL, updated_at = clock_timestamp()
    FROM expired WHERE j.id = expired.id
    RETURNING $JOB_COLUMNS
"""

/**
 * 의존 행이 없으면 bool_and 가 NULL 이라 열리지 않는다. SUCCEEDED 는 더 바뀌지 않으므로 updated_at 이 끝난 시각이다.
 * 여는 조건은 `releaseDependents` 에도 있다. 조건을 더할 때는 둘을 함께 고친다.
 *
 * 받쳐 줄 인덱스가 없어 jobs 를 한 번 훑는다. ORDER BY id 를 붙이면 기본 키 순서로 테이블 전체를 무작위로 읽을 수 있다.
 */
internal const val RELEASE_WAITING_SQL = """
    WITH open AS (
        SELECT j.id FROM jobs j
        WHERE j.status = 'WAITING_DEPENDENCY' AND $KNOWN_TYPE AND $NOT_PAUSED
          AND (SELECT bool_and(p.status = 'SUCCEEDED'
                       AND p.updated_at < CURRENT_TIMESTAMP - :graceMillis * INTERVAL '1 millisecond')
               FROM job_dependencies d JOIN jobs p ON p.id = d.depends_on_job_id WHERE d.job_id = j.id)
        LIMIT :limit FOR NO KEY UPDATE SKIP LOCKED
    )
    UPDATE jobs AS j SET status = 'READY', updated_at = clock_timestamp()
    FROM open WHERE j.id = open.id
    RETURNING $JOB_COLUMNS
"""

/**
 * `jobs`, `job_attempts`, `job_dependencies`
 *
 * 작업 행은 FOR NO KEY UPDATE 로 잠근다. FOR UPDATE 는 이 작업을 참조하는 행을 넣는 트랜잭션도 막는다. 재시도는 작업을
 * 잠근 채 콘텐츠를 기다리므로, 콘텐츠를 잠근 접수가 그 작업에 의존 행을 넣으면 교착이 된다. 콘텐츠를 기다리지 않는
 * [finish] 만 일부러 FOR UPDATE 를 쓴다.
 */
@Repository
class JdbcJobStore(private val jdbc: JdbcClient, private val json: JsonMapper) : JobStore {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun insertReady(job: NewJob): Job = insert(job, JobStatus.READY)

    override fun insertAfter(job: NewJob, dependencies: Set<UUID>): Job {
        require(dependencies.isNotEmpty()) { "기다릴 작업이 없으면 열어 줄 이벤트가 오지 않습니다" }
        val inserted = insert(job, JobStatus.WAITING_DEPENDENCY)
        jdbc.sql(
            """
            INSERT INTO job_dependencies (channel_id, job_id, depends_on_job_id)
            SELECT :channelId, :jobId, dependency FROM unnest(CAST(:ids AS uuid[])) AS dependency
            """,
        ).param("channelId", job.channelId).param("jobId", job.id).param("ids", dependencies.toTypedArray()).update()
        // 의존 행의 외래 키가 앞 작업을 잠가, 이 뒤에 끝나는 작업(finish)은 커밋을 기다린다. 그래서 그 이벤트가 연다
        val statuses = jdbc.sql("SELECT DISTINCT status FROM jobs WHERE id IN (:ids)").param("ids", dependencies)
            .query { rs, _ -> JobStatus.valueOf(rs.getString(1)) }.list()
        if (JobStatus.CANCELLED in statuses) throw JobStateConflictException()
        if (statuses != listOf(JobStatus.SUCCEEDED)) return inserted
        return jdbc.sql("UPDATE jobs AS j SET status = 'READY' WHERE j.id = :jobId RETURNING $JOB_COLUMNS")
            .param("jobId", job.id).query { rs, _ -> rs.toJob() }.single()
    }

    private fun insert(job: NewJob, status: JobStatus): Job = refusingSecondResearch {
        jdbc.sql(
            """
            INSERT INTO jobs AS j
                (id, channel_id, subject_type, subject_id, subject_version, revision_id, script_approval_id, topic_id,
                 type, parameter_hash, input, status, trace_id)
            VALUES (:id, :channelId, :subjectType, :subjectId, :subjectVersion, :revisionId, :approvalId, :topicId,
                    :type, :hash, CAST(:input AS jsonb), :status, :traceId)
            RETURNING $JOB_COLUMNS
            """,
        )
            .param("id", job.id)
            .param("channelId", job.channelId)
            .param("subjectType", if (job.revision != null) "REVISION" else if (job.topic != null) "TOPIC" else "CHANNEL")
            .param("subjectId", job.revision?.id ?: job.topic?.id ?: job.channelId)
            .param("subjectVersion", job.revision?.no ?: job.topic?.researchRevision ?: 0)
            .param("revisionId", job.revision?.id)
            .param("approvalId", job.revision?.approvalId)
            .param("topicId", job.topic?.id)
            .param("type", job.type.name)
            .param("hash", job.parameterHash)
            .param("input", json.writeValueAsString(job.input))
            .param("status", status.name)
            .param("traceId", job.traceId)
            .query { rs, _ -> rs.toJob() }
            .single()
    }

    /**
     * 주제마다 끝나지 않은 조사 작업은 하나라는 제약의 위반만 상태 충돌로 바꾼다. 끝난 작업을 다시 여는 쪽은 주제를 잠그지 않아
     * 새 접수와 겹칠 수 있고, 그때는 인덱스가 먼저 쓴 쪽의 커밋을 기다렸다가 거절한다.
     */
    private fun refusingSecondResearch(write: () -> Job): Job = try {
        write()
    } catch (failure: DuplicateKeyException) {
        if (OPEN_RESEARCH_KEY !in failure.mostSpecificCause.message.orEmpty()) throw failure
        throw JobStateConflictException()
    }

    /** 작업 상태, 시도, 대상의 보관 상태를 한 스냅샷으로 읽는다. */
    override fun findByMember(jobId: UUID, userId: UUID): Job? = jdbc
        .sql(
            """
            SELECT $JOB_READ_COLUMNS
            FROM jobs j
            JOIN channel_members m ON m.channel_id = j.channel_id AND m.user_id = :userId
            $JOB_READ_JOINS
            WHERE j.id = :jobId
            ORDER BY a.attempt_no
            """,
        )
        .param("userId", userId)
        .param("jobId", jobId)
        .withAttempts().singleOrNull()

    override fun find(channelId: UUID, jobId: UUID): Job? = jdbc
        .sql("SELECT $JOB_COLUMNS FROM jobs j WHERE j.id = :jobId AND j.channel_id = :channelId AND $KNOWN_TYPE")
        .param("jobId", jobId)
        .param("channelId", channelId)
        .param("types", typeNames(JobType.entries))
        .query { rs, _ -> rs.toJob() }
        .optional().orElse(null)

    override fun findByChannel(
        channelId: UUID,
        status: JobStatus?,
        contentId: UUID?,
        topicId: UUID?,
        after: JobPosition?,
        limit: Int,
    ): List<Job> = jdbc
        .sql(listSql(byContent = contentId != null, byTopic = topicId != null))
        .param("channelId", channelId)
        .param("types", typeNames(JobType.entries))
        .param("status", status?.name)
        .let { if (contentId == null) it else it.param("contentId", contentId) }
        .let { if (topicId == null) it else it.param("topicId", topicId) }
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .withAttempts()

    override fun hasUnfinished(channelId: UUID, topicId: UUID, type: JobType): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (SELECT 1 FROM jobs j
                WHERE j.channel_id = :channelId AND j.topic_id = :topicId AND j.type = :type
                  AND (j.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED') OR $CANCELLED_BUT_LEASED))
            """,
        )
        .param("channelId", channelId)
        .param("topicId", topicId)
        .param("type", type.name)
        .query(Boolean::class.java)
        .single()

    override fun findStatuses(channelId: UUID, type: JobType, target: JobRevision): Map<UUID, JobStatus> = jdbc
        .sql(
            """
            SELECT id, status FROM jobs
            WHERE revision_id = :revisionId AND channel_id = :channelId AND script_approval_id = :approvalId AND type = :type
            """,
        )
        .param("revisionId", target.id)
        .param("channelId", channelId)
        .param("approvalId", target.approvalId)
        .param("type", type.name)
        .query { rs, _ -> rs.uuid("id") to JobStatus.valueOf(rs.getString("status")) }
        .list().toMap()

    override fun findByApproval(channelId: UUID, type: JobType, revisionId: UUID, approvalId: UUID): List<Job> = jdbc
        .sql(
            """
            SELECT $JOB_COLUMNS FROM jobs j
            WHERE j.revision_id = :revisionId AND j.channel_id = :channelId AND j.script_approval_id = :approvalId
              AND j.type = :type
            """,
        )
        .param("revisionId", revisionId)
        .param("channelId", channelId)
        .param("approvalId", approvalId)
        .param("type", type.name)
        .query { rs, _ -> rs.toJob() }
        .list()

    override fun findDependencies(channelId: UUID, jobIds: Collection<UUID>): Set<UUID> {
        if (jobIds.isEmpty()) return emptySet()
        return jdbc.sql("SELECT depends_on_job_id FROM job_dependencies WHERE job_id IN (:jobIds) AND channel_id = :channelId")
            .param("jobIds", jobIds).param("channelId", channelId)
            .query { rs, _ -> rs.uuid("depends_on_job_id") }.list().toSet()
    }

    override fun findCancelledButLeased(channelId: UUID, jobIds: Collection<UUID>): Set<UUID> {
        if (jobIds.isEmpty()) return emptySet()
        return jdbc.sql("SELECT j.id FROM jobs j WHERE j.id IN (:jobIds) AND j.channel_id = :channelId AND $CANCELLED_BUT_LEASED")
            .param("jobIds", jobIds).param("channelId", channelId)
            .query { rs, _ -> rs.uuid("id") }.list().toSet()
    }

    override fun lock(jobId: UUID): LockedJob? = lockWhere("id = :jobId") { it.param("jobId", jobId) }

    /** 상태가 다른 행은 잠그기 전에 걸러진다. 잠금을 기다렸으면 PostgreSQL 이 바뀐 행의 상태를 다시 본다. */
    override fun lock(jobId: UUID, statuses: Collection<JobStatus>): LockedJob? =
        lockWhere("id = :jobId AND status IN (:statuses)") {
            it.param("jobId", jobId).param("statuses", statuses.map(JobStatus::name))
        }

    private fun lockWhere(
        condition: String, bind: (JdbcClient.StatementSpec) -> JdbcClient.StatementSpec,
    ): LockedJob? = jdbc
        .sql(
            """
            SELECT channel_id, type, subject_version, status, dispatch_generation, attempt, max_attempts,
                next_run_at <= CURRENT_TIMESTAMP AS due, last_error_code, revision_id, script_approval_id
            FROM jobs WHERE $condition FOR NO KEY UPDATE
            """,
        )
        .let(bind)
        .query { rs, _ ->
            LockedJob(
                channelId = rs.uuid("channel_id"),
                type = JobType.valueOf(rs.getString("type")),
                subjectVersion = rs.getInt("subject_version"),
                status = JobStatus.valueOf(rs.getString("status")),
                generation = rs.getInt("dispatch_generation"),
                attempt = rs.getInt("attempt"),
                maxAttempts = rs.getInt("max_attempts"),
                due = rs.getBoolean("due"),
                lastErrorCode = rs.getString("last_error_code"),
                revisionId = rs.getObject("revision_id", UUID::class.java),
                scriptApprovalId = rs.getObject("script_approval_id", UUID::class.java),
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
                RETURNING id, channel_id, type, dispatch_generation, attempt, max_attempts, lease_token, trace_id,
                    input::text AS input,
                    (SELECT r.content_id FROM content_revisions r WHERE r.id = jobs.revision_id) AS content_id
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
                    maxAttempts = rs.getInt("max_attempts"),
                    leaseToken = rs.uuid("lease_token"),
                    traceId = rs.getString("trace_id"),
                    input = json.readValue(rs.getString("input"), object : TypeReference<Map<String, String>>() {}),
                    commandEventId = commandEventId,
                    contentId = rs.getObject("content_id", UUID::class.java),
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

    override fun hold(jobId: UUID, reason: String, delay: Duration) {
        val held = jdbc.sql(
            """
            UPDATE jobs
            SET status = 'RETRY_WAIT', next_run_at = clock_timestamp() + :delayMillis * INTERVAL '1 millisecond',
                last_error_code = :reason, updated_at = clock_timestamp()
            WHERE id = :jobId AND status = 'READY'
            """,
        ).param("delayMillis", delay.toMillis()).param("reason", reason).param("jobId", jobId).update()
        check(held == 1) { "보류할 작업이 READY 가 아닙니다: $jobId" }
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

    override fun finish(job: AcceptedJob, end: AttemptEnd): Job? {
        // 이 작업을 기다릴 작업을 넣는 접수와는 서로 막는다(insertAfter)
        lock(job.id, "UPDATE")
        val ended = jdbc
            .sql(
                """
                UPDATE jobs AS j
                SET status = :status,
                    next_run_at = CASE WHEN :status = 'RETRY_WAIT'
                        THEN clock_timestamp() + :delayMillis * INTERVAL '1 millisecond' ELSE j.next_run_at END,
                    last_error_code = :errorCode,
                    lease_token = NULL, lease_until = NULL, worker_id = NULL, updated_at = clock_timestamp()
                WHERE $HOLDS_LEASE
                RETURNING $JOB_COLUMNS
                """,
            )
            .param("status", end.status.name)
            .param("delayMillis", end.retryDelay.toMillis())
            .param("errorCode", end.errorCode)
            .holder(job)
            .query { rs, _ -> rs.toJob() }
            .optional().orElse(null) ?: return null
        // V45 를 적용하기 전에 뜬 worker 도 이유를 나눠 적는 실패가 아니면 결과를 적을 수 있게 있을 때만 쓴다
        val setProblems = if (end.problems.isEmpty()) "" else ", problems = CAST(:problems AS jsonb)"
        val closed = jdbc
            .sql(
                """
                UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = :outcome, error_code = :errorCode$setProblems
                WHERE job_id = :jobId AND attempt_no = :attempt AND ended_at IS NULL
                """,
            )
            .param("problems", json.writeValueAsString(end.problems.map { mapOf("code" to it.code, "sceneNo" to it.sceneNo) }))
            .param("outcome", end.outcome.name)
            .param("errorCode", end.errorCode)
            .param("jobId", job.id)
            .param("attempt", job.attempt)
            .update()
        check(closed == 1) { "열린 시도가 없습니다: ${job.id} ${job.attempt}" }
        return ended
    }

    override fun redispatch(jobId: UUID): Job = refusingSecondResearch {
        jdbc.sql(
            """
            UPDATE jobs AS j
            SET status = 'READY', dispatch_generation = j.dispatch_generation + 1,
                max_attempts = GREATEST(j.max_attempts, j.attempt + 1),
                next_run_at = clock_timestamp(), updated_at = clock_timestamp()
            WHERE j.id = :jobId
            RETURNING $JOB_COLUMNS
            """,
        )
            .param("jobId", jobId)
            .query { rs, _ -> rs.toJob() }
            .single()
    }

    override fun stop(jobId: UUID, from: JobStatus, to: JobStatus, errorCode: String?): Job {
        val stopped = jdbc
            .sql(
                """
                UPDATE jobs AS j
                SET status = :status, last_error_code = COALESCE(CAST(:errorCode AS text), j.last_error_code),
                    -- 취소한 작업의 미래 시각은 앞 실행이 아직 보낼 수 있다는 뜻이다. 다음 실행을 기다리던 작업은 보낼 것이 없다
                    next_run_at = CASE WHEN j.status = 'RETRY_WAIT' THEN clock_timestamp() ELSE COALESCE(j.lease_until, j.next_run_at) END,
                    lease_token = NULL, lease_until = NULL, worker_id = NULL, updated_at = clock_timestamp()
                WHERE j.id = :jobId
                RETURNING $JOB_COLUMNS
                """,
            )
            .param("status", to.name)
            .param("errorCode", errorCode)
            .param("jobId", jobId)
            .query { rs, _ -> rs.toJob() }
            .single()
        val closed = jdbc.sql(
            """
            UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = :outcome
            WHERE job_id = :jobId AND ended_at IS NULL
            """,
        ).param("outcome", AttemptOutcome.CANCELLED.name).param("jobId", jobId).update()
        // 던지면 어긋난 작업은 취소할 수 없다
        if (from == JobStatus.RUNNING && closed != 1) log.error("취소한 작업의 열린 시도가 하나가 아니었습니다 jobId={}", jobId)
        return stopped
    }

    /** 같은 작업을 두 이벤트가 함께 열어도, 뒤의 것은 잠금을 기다린 뒤 상태를 다시 보고 지나간다. */
    override fun releaseDependents(completedJobId: UUID, channelId: UUID): List<Job> {
        // UPDATE 가 잠그는 순서는 실행 계획에 달려 있어, 후속이 여럿이면 두 결합이 서로를 기다릴 수 있다
        jdbc.sql("SELECT 1 FROM jobs j WHERE $WAITS_FOR ORDER BY j.id FOR NO KEY UPDATE")
            .param("types", typeNames(JobType.entries))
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
            .param("types", typeNames(JobType.entries))
            .param("completedJobId", completedJobId)
            .param("channelId", channelId)
            .query { rs, _ -> rs.toJob() }
            .list()
    }

    override fun releaseDueRetries(limit: Int): List<Job> = jdbc
        .sql(RELEASE_DUE_SQL)
        .param("types", typeNames(JobType.entries))
        .param("limit", limit)
        .query { rs, _ -> rs.toJob() }
        .list()

    override fun reclaimExpired(externalEffects: Set<JobType>, limit: Int): List<Job> {
        val reclaimed = jdbc
            .sql(RECLAIM_EXPIRED_SQL)
            .param("externalTypes", typeNames(externalEffects))
            .param("types", typeNames(JobType.entries))
            .param("limit", limit)
            .query { rs, _ -> rs.toJob() }
            .list()
        if (reclaimed.isEmpty()) return reclaimed
        val closed = jdbc
            .sql(
                """
                UPDATE job_attempts
                SET ended_at = clock_timestamp(), outcome = :outcome, error_code = 'LEASE_EXPIRED'
                WHERE job_id IN (:jobIds) AND ended_at IS NULL
                RETURNING job_id
                """,
            )
            .param("outcome", AttemptOutcome.LEASE_EXPIRED.name)
            .param("jobIds", reclaimed.map { it.id })
            .query { rs, _ -> rs.uuid("job_id") }
            .list()
        // 던지면 어긋난 작업 하나가 매번 묶음을 되돌려 다른 작업의 회수까지 막는다
        val broken = reclaimed.map { it.id }.filter { id -> closed.count { it == id } != 1 }
        if (broken.isNotEmpty()) log.error("회수한 작업의 열린 시도가 하나가 아니었습니다 jobIds={}", broken)
        return reclaimed
    }

    override fun releaseWaiting(grace: Duration, limit: Int): List<Job> = jdbc
        .sql(RELEASE_WAITING_SQL)
        .param("types", typeNames(JobType.entries))
        .param("graceMillis", grace.toMillis())
        .param("limit", limit)
        .query { rs, _ -> rs.toJob() }
        .list()

    /**
     * lease 를 검사하기 전에 따로 잠근다. UPDATE 하나로 하면, 다른 트랜잭션이 행을 잠그기만 하고 끝났을 때
     * 기다리기 전에 검사한 만료 시각을 다시 보지 않는다.
     */
    private fun lock(jobId: UUID, strength: String) {
        jdbc.sql("SELECT 1 FROM jobs WHERE id = :jobId FOR $strength").param("jobId", jobId).query().listOfRows()
    }

    private fun JdbcClient.StatementSpec.holder(job: AcceptedJob) =
        param("jobId", job.id).param("generation", job.generation).param("leaseToken", job.leaseToken)

    /** 시도마다 한 행인 결과를 작업마다 묶는다. 읽은 순서를 지킨다. */
    private fun JdbcClient.StatementSpec.withAttempts(): List<Job> =
        query { rs, _ -> rs.toJob(targetArchived = rs.getBoolean("target_archived")) to rs.toAttempt() }.list()
            .groupBy { (job, _) -> job.id }.values
            .map { rows -> rows.first().first.copy(attempts = rows.mapNotNull { it.second }) }

    private fun ResultSet.toJob(targetArchived: Boolean = false) = Job(
        targetArchived = targetArchived,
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
        revision = getObject("revision_id", UUID::class.java)?.let {
            JobRevision(uuid("content_id"), it, getInt("subject_version"), uuid("script_approval_id"))
        },
        topic = getObject("topic_id", UUID::class.java)?.let { JobTopic(it, getInt("subject_version")) },
    )

    /** 시도가 없으면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
    private fun ResultSet.toAttempt(): JobAttempt? {
        val attemptNo = getInt("attempt_no")
        if (wasNull()) return null
        return JobAttempt(
            attemptNo, instant("started_at"), instantOrNull("ended_at"), getString("outcome"), getString("error_code"),
            problems = getString("problems")?.let(::problems).orEmpty(),
        )
    }

    private fun problems(saved: String): List<JobProblem> = json.readTree(saved).values().map {
        JobProblem(it.required("code").stringValue(), it.path("sceneNo").takeIf { no -> no.isNumber }?.intValue())
    }
}
