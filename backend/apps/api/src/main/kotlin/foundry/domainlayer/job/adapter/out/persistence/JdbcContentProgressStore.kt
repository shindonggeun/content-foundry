package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.job.application.port.out.ContentProgressStore
import foundry.domainlayer.job.domain.model.ContentProgress
import foundry.domainlayer.job.domain.model.JobProgress
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID

/** `contents` 와 모든 revision 의 `jobs` */
@Repository
class JdbcContentProgressStore(private val jdbc: JdbcClient) : ContentProgressStore {
    override fun findByMember(contentId: UUID, userId: UUID): ContentProgress? {
        val rows = jdbc
            .sql(
                """
                SELECT c.id, c.version, c.state, r.revision_no, j.id AS job_id, j.status, j.dispatch_generation,
                    j.revision_id = c.current_revision_id AS on_current_revision
                FROM contents c
                JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
                LEFT JOIN content_revisions r ON r.id = c.current_revision_id
                LEFT JOIN (content_revisions made JOIN jobs j ON j.revision_id = made.id AND $KNOWN_TYPE)
                    ON made.content_id = c.id
                WHERE c.id = :contentId
                """,
            )
            .param("contentId", contentId)
            .param("userId", userId)
            .param("types", typeNames(JobType.entries))
            .query { rs, _ -> rs.toProgress() to rs.toJobProgress() }
            .list()
        return rows.firstOrNull()?.first?.copy(jobs = rows.mapNotNull { it.second })
    }

    private fun ResultSet.toProgress() = ContentProgress(
        contentId = uuid("id"),
        version = getInt("version"),
        state = ContentState.valueOf(getString("state")),
        revisionNo = getInt("revision_no").takeUnless { wasNull() },
    )

    /** 작업이 없으면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
    private fun ResultSet.toJobProgress(): JobProgress? = getObject("job_id", UUID::class.java)
        ?.let {
            JobProgress(
                it, JobStatus.valueOf(getString("status")), getInt("dispatch_generation"), getBoolean("on_current_revision"),
            )
        }
}
