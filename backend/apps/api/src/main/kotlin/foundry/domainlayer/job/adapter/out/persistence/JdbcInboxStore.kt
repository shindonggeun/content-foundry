package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.InboxStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `inbox_events` */
@Repository
class JdbcInboxStore(private val jdbc: JdbcClient) : InboxStore {
    override fun record(role: String, eventId: UUID, ignoredReason: String?): Boolean = jdbc
        .sql(
            """
            INSERT INTO inbox_events (consumer_role, event_id, outcome, reason)
            VALUES (:role, :eventId, :outcome, :reason)
            ON CONFLICT (consumer_role, event_id) DO NOTHING
            """,
        )
        .param("role", role)
        .param("eventId", eventId)
        .param("outcome", if (ignoredReason == null) "ACCEPTED" else "IGNORED")
        .param("reason", ignoredReason)
        .update() == 1
}
