package foundry.adapter.persistence

import foundry.application.job.IgnoreReason
import foundry.application.job.InboxStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `inbox_events` */
@Repository
class JdbcInboxStore(private val jdbc: JdbcClient) : InboxStore {
    override fun record(role: String, eventId: UUID, ignored: IgnoreReason?): Boolean = jdbc
        .sql(
            """
            INSERT INTO inbox_events (consumer_role, event_id, outcome, reason)
            VALUES (:role, :eventId, :outcome, :reason)
            ON CONFLICT (consumer_role, event_id) DO NOTHING
            """,
        )
        .param("role", role)
        .param("eventId", eventId)
        .param("outcome", if (ignored == null) "ACCEPTED" else "IGNORED")
        .param("reason", ignored?.name)
        .update() == 1
}
