package foundry.adapter.persistence

import foundry.application.job.EventEnvelope
import foundry.application.job.OutboxStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

/** `outbox_events`. 컬럼과 봉투의 값이 다르면 DB 가 거절한다. */
@Repository
class JdbcOutboxStore(private val jdbc: JdbcClient, private val json: JsonMapper) : OutboxStore {
    override fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope) {
        jdbc.sql(
            """
            INSERT INTO outbox_events
                (event_id, channel_id, topic_suffix, partition_key, event_type, job_id, dispatch_generation, envelope)
            VALUES (:eventId, :channelId, :topicSuffix, :partitionKey, :eventType, :jobId, :generation,
                CAST(:envelope AS jsonb))
            """,
        )
            .param("eventId", envelope.eventId)
            .param("channelId", envelope.channelId)
            .param("topicSuffix", topicSuffix)
            .param("partitionKey", partitionKey)
            .param("eventType", envelope.eventType)
            .param("jobId", envelope.jobId)
            .param("generation", envelope.dispatchGeneration)
            .param("envelope", json.writeValueAsString(envelope))
            .update()
    }
}
