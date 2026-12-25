package foundry.application.job

import java.util.UUID

/** 채널을 대상으로 하는 새 작업. [parameterHash] 는 [input] 의 해시이고 업무 멱등 키의 일부다. */
class NewJob(
    val id: UUID,
    val channelId: UUID,
    val type: JobType,
    val input: Map<String, String>,
    val parameterHash: String,
    val traceId: String,
)

interface JobStore {
    /** 바로 실행할 수 있는 작업을 만든다. */
    fun insertReady(job: NewJob): Job

    /** 시도 이력까지 읽는다. 작업이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(jobId: UUID, userId: UUID): Job?
}

/** 이벤트를 만드는 변경과 같은 트랜잭션에서 부른다. */
interface OutboxStore {
    fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope)
}
