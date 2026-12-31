package foundry.domainlayer.job.domain.model

import foundry.global.hash.stableHash
import java.time.Instant
import java.util.UUID

/** 새 작업. [revision] 과 [topic] 이 모두 null 이면 채널이 대상이다. 둘을 함께 받지 않는다. */
class NewJob(
    val id: UUID,
    val channelId: UUID,
    val type: JobType,
    input: Map<String, String>,
    val traceId: String,
    val revision: JobRevision? = null,
    val topic: JobTopic? = null,
) {
    init {
        require(revision == null || topic == null) { "작업의 대상은 하나입니다" }
    }

    /** 승인 ID 를 더해, 다시 승인한 revision 의 작업이 앞의 승인으로 만든 작업과 같은 것이 되지 않게 한다. */
    val input = if (revision == null) input else input + ("scriptApprovalId" to "${revision.approvalId}")

    /** [input] 의 해시이고 업무 멱등 키의 일부다. */
    val parameterHash = stableHash(*this.input.toSortedMap().flatMap { listOf(it.key, it.value) }.toTypedArray())
}

/** 최근에 만든 것부터 보여 주는 목록의 자리. 같은 시각은 ID 로 가른다. */
class JobPosition(val createdAt: Instant, val id: UUID)
