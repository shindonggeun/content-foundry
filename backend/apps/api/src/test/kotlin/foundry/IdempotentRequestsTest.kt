package foundry

import foundry.application.IdempotencyConflictException
import foundry.application.idempotency.IdempotencyStore
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.IdempotentRequests
import foundry.application.idempotency.RequestScope
import foundry.application.idempotency.StoredRequest
import foundry.application.idempotency.StoredResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/** 순서만 확인한다. 트랜잭션과 동시 요청은 [IdempotencyPostgresTest] 가 본다. */
class IdempotentRequestsTest {
    private class MemoryStore : IdempotencyStore {
        private val claimed = mutableMapOf<Any, Pair<UUID, String>>()
        val responses = mutableMapOf<UUID, StoredResponse>()

        override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest) =
            claimed.putIfAbsent(keyOf(scope, request), id to request.hash) == null

        override fun find(scope: RequestScope, request: IdempotentRequest): StoredRequest {
            val (id, hash) = claimed.getValue(keyOf(scope, request))
            return StoredRequest(hash, responses.getValue(id))
        }

        override fun saveResponse(id: UUID, response: StoredResponse) {
            responses[id] = response
        }

        private fun keyOf(scope: RequestScope, request: IdempotentRequest) = scope to request.copy(hash = "")
    }

    private val store = MemoryStore()
    private val requests = IdempotentRequests(store)
    private val scope = RequestScope(UUID.randomUUID(), channelId = null)
    private val request = IdempotentRequest("createChannel", "key-00000001", "hash-1")
    private val response = StoredResponse(201, """{"a":1}""", "/somewhere")

    @Test
    fun `first request runs once and is replayed`() {
        var runs = 0
        repeat(3) {
            assertEquals(response, requests.run(scope, request) { response.also { runs++ } })
        }
        assertEquals(1, runs)
        assertEquals(listOf(response), store.responses.values.toList())
    }

    @Test
    fun `action receives the id of its record`() {
        var received: UUID? = null
        requests.run(scope, request) { response.also { _ -> received = it } }
        assertEquals(store.responses.keys.single(), received)
    }

    @Test
    fun `same key with another hash is a conflict`() {
        requests.run(scope, request) { response }
        assertThrows(IdempotencyConflictException::class.java) {
            requests.run(scope, request.copy(hash = "hash-2")) { error("실행하지 않는다") }
        }
    }

    @Test
    fun `each actor, channel, operation and key is counted separately`() {
        val sent = listOf(
            scope to request,
            scope.copy(actorId = UUID.randomUUID()) to request,
            scope.copy(channelId = UUID.randomUUID()) to request,
            scope to request.copy(operation = "startDiscoveryRun"),
            scope to request.copy(key = "key-00000002"),
        )
        sent.forEach { (scope, request) -> requests.run(scope, request) { response } }
        assertEquals(sent.size, store.responses.size)
    }

    @Test
    fun `failed action stores no response`() {
        assertThrows(IllegalStateException::class.java) { requests.run(scope, request) { error("업무 실패") } }
        assertEquals(0, store.responses.size)
    }
}
