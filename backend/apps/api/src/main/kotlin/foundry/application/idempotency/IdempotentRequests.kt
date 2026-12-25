package foundry.application.idempotency

import foundry.application.IdempotencyConflictException
import foundry.application.stableHash
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 멱등 키를 세는 범위. 권한을 확인한 유스케이스가 정한다. 채널이 없는 요청(채널 등록)은 [channelId] 가 null 이다. */
data class RequestScope(val actorId: UUID, val channelId: UUID?)

/** 요청에서 읽은 값. [operation] 은 openapi 의 operationId 다. */
data class IdempotentRequest(val operation: String, val key: String, val hash: String)

/** 처음 보낸 응답. 재요청에도 [body] 를 그대로 보낸다. */
data class StoredResponse(val status: Int, val body: String, val location: String? = null)

/** 커밋된 기록에는 응답이 반드시 있다. */
class StoredRequest(val hash: String, val response: StoredResponse)

interface IdempotencyStore {
    /** 처음 온 요청이면 true. 같은 키의 요청이 진행 중이면 그 트랜잭션이 끝날 때까지 기다린다. */
    fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest): Boolean

    fun find(scope: RequestScope, request: IdempotentRequest): StoredRequest

    fun saveResponse(id: UUID, response: StoredResponse)
}

@Service
class IdempotentRequests(private val store: IdempotencyStore) {
    /**
     * [action] 을 한 번만 커밋한다. 같은 요청이 다시 오면 저장한 응답을 돌려준다.
     *
     * 권한을 확인한 뒤, 업무 쓰기와 같은 트랜잭션에서 부른다. [action] 이 실패하면 기록도 함께 롤백돼
     * 같은 키를 다시 쓸 수 있다. [action] 은 이 요청의 기록 ID 를 받는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun run(scope: RequestScope, request: IdempotentRequest, action: (UUID) -> StoredResponse): StoredResponse {
        val id = UUID.randomUUID()
        if (store.claim(id, scope, request)) return action(id).also { store.saveResponse(id, it) }
        val previous = store.find(scope, request)
        if (previous.hash != request.hash) throw IdempotencyConflictException()
        return previous.response
    }
}

/**
 * 요청 해시 v1. 규칙을 바꾸면 저장된 해시와 어긋나므로 접두어를 올린다.
 *
 * [path] 는 받은 URI 가 아니라 검증한 ID 로 다시 만든 경로다. [body] 는 검증을 통과한 필드이고
 * 이름(JSON Pointer) 순서로 넣는다. 값이 없는 선택 필드는 보내지 않은 것과 같다.
 */
fun requestHash(method: String, path: String, body: Map<String, String?> = emptyMap()): String {
    val fields = body.mapNotNull { (name, value) -> value?.let { "/$name" to it } }.sortedBy { it.first }
    return stableHash("idem-v1", method, path, *fields.flatMap { it.toList() }.toTypedArray())
}
