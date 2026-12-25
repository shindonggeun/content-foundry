package foundry.adapter.persistence

import foundry.application.idempotency.IdempotencyStore
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.RequestScope
import foundry.application.idempotency.StoredRequest
import foundry.application.idempotency.StoredResponse
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `idempotent_requests` */
@Repository
class JdbcIdempotencyStore(private val jdbc: JdbcClient) : IdempotencyStore {
    override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest): Boolean = jdbc
        .sql(
            """
            INSERT INTO idempotent_requests (id, actor_id, channel_id, operation, idempotency_key, request_hash)
            VALUES (:id, :actorId, :channelId, :operation, :key, :hash)
            ON CONFLICT ON CONSTRAINT idempotent_requests_scope_key DO NOTHING
            """,
        )
        .param("id", id)
        .param("actorId", scope.actorId)
        .param("channelId", scope.channelId)
        .param("operation", request.operation)
        .param("key", request.key)
        .param("hash", request.hash)
        .update() == 1

    /** READ COMMITTED 라서 [claim] 이 기다리는 동안 커밋된 행이 보인다. */
    override fun find(scope: RequestScope, request: IdempotentRequest): StoredRequest = jdbc
        .sql(
            """
            SELECT request_hash, response_status, response_body, response_location
            FROM idempotent_requests
            WHERE actor_id = :actorId AND idempotency_key = :key AND operation = :operation
              AND channel_id IS NOT DISTINCT FROM CAST(:channelId AS uuid)
            """,
        )
        .param("actorId", scope.actorId)
        .param("channelId", scope.channelId)
        .param("operation", request.operation)
        .param("key", request.key)
        .query { rs, _ ->
            StoredRequest(
                rs.getString("request_hash"),
                StoredResponse(
                    rs.getInt("response_status"),
                    rs.getString("response_body"),
                    rs.getString("response_location"),
                ),
            )
        }
        .single()

    override fun saveResponse(id: UUID, response: StoredResponse) {
        val updated = jdbc
            .sql(
                """
                UPDATE idempotent_requests
                SET response_status = :status, response_body = :body, response_location = :location
                WHERE id = :id
                """,
            )
            .param("id", id)
            .param("status", response.status)
            .param("body", response.body)
            .param("location", response.location)
            .update()
        check(updated == 1) { "멱등 기록이 없습니다: $id" }
    }
}
