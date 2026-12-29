package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.discovery.domain.model.DiscoveryRun
import foundry.domainlayer.discovery.domain.model.DiscoverySummary
import foundry.domainlayer.discovery.domain.model.PickOutcome
import foundry.domainlayer.discovery.domain.model.SourceResult
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

/** `discovery_runs`, `discovery_source_results` */
@Repository
class JdbcDiscoveryRunStore(private val jdbc: JdbcClient) : DiscoveryRunStore {
    override fun exists(channelId: UUID, date: LocalDate): Boolean = jdbc
        .sql("SELECT EXISTS (SELECT 1 FROM discovery_runs WHERE channel_id = :channelId AND run_date = :date)")
        .param("channelId", channelId)
        .param("date", date)
        .query(Boolean::class.java).single()

    /** 다른 트랜잭션이 같은 날짜를 잡는 중이면 끝날 때까지 기다린다. */
    override fun insert(id: UUID, channelId: UUID, date: LocalDate): Boolean = jdbc
        .sql(
            """
            INSERT INTO discovery_runs (id, channel_id, run_date) VALUES (:id, :channelId, :date)
            ON CONFLICT (channel_id, run_date) DO NOTHING
            """,
        )
        .param("id", id)
        .param("channelId", channelId)
        .param("date", date)
        .update() == 1

    override fun lock(runId: UUID): DiscoveryRun = jdbc
        .sql(
            """
            SELECT r.id, r.pick_outcome, EXISTS (
                SELECT 1 FROM discovery_runs later WHERE later.channel_id = r.channel_id AND later.run_date > r.run_date
            ) AS superseded
            FROM discovery_runs r WHERE r.id = :runId
            FOR UPDATE OF r
            """,
        )
        .param("runId", runId)
        .query { rs, _ -> DiscoveryRun(rs.uuid("id"), rs.outcome(), rs.getBoolean("superseded")) }
        .single()

    override fun finish(runId: UUID, outcome: PickOutcome, waitingCount: Int?) {
        jdbc.sql(
            """
            UPDATE discovery_runs SET pick_outcome = :outcome, waiting_count = :waitingCount, picked_at = now()
            WHERE id = :runId
            """,
        )
            .param("runId", runId)
            .param("outcome", outcome.name)
            .param("waitingCount", waitingCount)
            .update()
    }

    override fun findReadSources(jobId: UUID): Set<UUID> = jdbc
        .sql("SELECT source_id FROM discovery_source_results WHERE job_id = :jobId AND status = 'SUCCEEDED'")
        .param("jobId", jobId)
        .query { rs, _ -> rs.uuid("source_id") }
        .list().toSet()

    override fun saveRead(channelId: UUID, jobId: UUID, sourceId: UUID, itemCount: Int) =
        saveResult(channelId, jobId, sourceId, "SUCCEEDED", errorCode = null, itemCount)

    override fun saveFailure(channelId: UUID, jobId: UUID, sourceId: UUID, errorCode: String) =
        saveResult(channelId, jobId, sourceId, "FAILED", errorCode, itemCount = null)

    private fun saveResult(
        channelId: UUID, jobId: UUID, sourceId: UUID, status: String, errorCode: String?, itemCount: Int?,
    ) {
        jdbc.sql(
            """
            INSERT INTO discovery_source_results AS r (channel_id, job_id, source_id, status, error_code, item_count)
            VALUES (:channelId, :jobId, :sourceId, :status, :errorCode, :itemCount)
            ON CONFLICT (job_id, source_id) DO UPDATE
            SET status = EXCLUDED.status, error_code = EXCLUDED.error_code, item_count = EXCLUDED.item_count,
                finished_at = EXCLUDED.finished_at
            WHERE r.status = 'FAILED'
            """,
        )
            .param("channelId", channelId)
            .param("jobId", jobId)
            .param("sourceId", sourceId)
            .param("status", status)
            .param("errorCode", errorCode)
            .param("itemCount", itemCount)
            .update()
    }

    /** 사람이 접수한 실행은 `jobs` 에만 있어 함께 읽는다. 상태와 결과를 나눠 읽으면 그 사이 끝난 작업이 어긋나 보인다. */
    override fun findRecent(channelId: UUID, limit: Int): List<DiscoverySummary> {
        val rows = jdbc
            .sql(
                """
                SELECT j.id, j.status, j.created_at, r.run_date, r.pick_outcome, r.waiting_count,
                       o.source_id, s.name, o.error_code, o.item_count, o.finished_at
                FROM (
                    SELECT * FROM jobs WHERE channel_id = :channelId AND type = :type
                    ORDER BY created_at DESC, id DESC LIMIT :limit
                ) j
                LEFT JOIN discovery_runs r ON r.id = j.id
                LEFT JOIN discovery_source_results o ON o.job_id = j.id
                LEFT JOIN topic_sources s ON s.id = o.source_id
                ORDER BY j.created_at DESC, j.id DESC, s.created_at, s.id
                """,
            )
            .param("channelId", channelId)
            .param("type", JobType.DISCOVERY_RUN.name)
            .param("limit", limit)
            .query { rs, _ -> rs.toSummary() }
            .list()
        return rows.groupBy { it.jobId }.values.map { same ->
            same.first().run {
                DiscoverySummary(
                    jobId, status, createdAt, runDate, pickOutcome, waitingCount, same.flatMap { it.sources },
                )
            }
        }
    }

    /** 출처를 하나까지 담은 행. */
    private fun ResultSet.toSummary() = DiscoverySummary(
        jobId = uuid("id"),
        status = JobStatus.valueOf(getString("status")),
        createdAt = instant("created_at"),
        runDate = getObject("run_date", LocalDate::class.java),
        pickOutcome = outcome(),
        waitingCount = getObject("waiting_count") as Int?,
        sources = listOfNotNull(
            getObject("source_id", UUID::class.java)?.let {
                SourceResult(
                    it, getString("name"), getString("error_code"), getObject("item_count") as Int?, instant("finished_at"),
                )
            },
        ),
    )

    private fun ResultSet.outcome() = getString("pick_outcome")?.let(PickOutcome::valueOf)
}
