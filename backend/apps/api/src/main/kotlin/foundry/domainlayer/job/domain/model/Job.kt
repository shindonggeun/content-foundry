package foundry.domainlayer.job.domain.model

import java.time.Instant
import java.util.UUID

/** `contracts/openapi.yaml` 의 `JobStatus` 와 같다. 전이 규칙은 `docs/workflow-design.md` 에 있다. */
enum class JobStatus {
    WAITING_DEPENDENCY, READY, RUNNING, SUCCEEDED, RETRY_WAIT,
    AWAITING_INPUT, BLOCKED, FAILED, CANCELLED, NEEDS_RECONCILIATION,
}

/**
 * [topicSuffix] 는 `contracts/kafka/topics.txt` 의 이름이고, [consumerRole] 은 consumer group 의 이름이자
 * `inbox_events.consumer_role` 이다. 환경 이름은 Kafka adapter 가 붙인다.
 */
enum class JobType(
    val topicSuffix: String,
    val requestedEvent: String,
    val consumerRole: String,
    /**
     * 다시 실행하면 외부에 같은 효과나 비용이 두 번 생길 수 있다. true 면 결과를 모르는 실행을 자동으로 되풀이하지 않는다.
     *
     * 이미 배포한 종류의 값은 바꾸지 않는다. 외부 효과가 생기면 새 종류를 더한다. 값만 바꾸면 배포 중에 남은 이전
     * orchestrator 가 이전 값으로 회수해 요청을 다시 보내게 한다. 모르는 종류는 건드리지 않는다.
     */
    val externalEffect: Boolean,
) {
    /** 읽기만 하는 수집이다. */
    DISCOVERY_RUN("job.discovery.v1", "DISCOVERY_RUN_REQUESTED", "discovery-v1", externalEffect = false),

    /** 주제를 검색해 읽고 근거를 정리한다. 구독에 보낸 요청의 답을 잃으면 조회할 방법이 없어 자동으로 다시 실행하지 않는다. */
    TOPIC_RESEARCH("job.research.v1", "TOPIC_RESEARCH_REQUESTED", "research-v1", externalEffect = true),

    /** 승인된 대본의 음성 한 줄을 사서 저장한다. */
    NARRATION_LINE("job.speech.v1", "NARRATION_LINE_REQUESTED", "speech-v1", externalEffect = true),

    /** 승인한 revision 의 완성본을 합성한다. 저장은 같은 객체를 덮어쓰지 않는 자체 저장소라 다시 실행해도 된다. */
    RENDER_FINAL("job.render.v1", "RENDER_FINAL_REQUESTED", "render-v1", externalEffect = false),

    /** 접수한 제작의 장면 하나에서 그림이나 영상 하나를 사서 저장한다. */
    SCENE_ASSET("job.asset.v1", "SCENE_ASSET_REQUESTED", "asset-v1", externalEffect = true),
}

/**
 * 승인된 대본을 대상으로 하는 작업의 revision. [no] 가 작업의 `subject_version` 이고, [approvalId] 는 작업을 만들 때
 * 유효했던 대본 승인이다. 그 승인이 유효한 동안에만 실행한다(`JobAcceptance`).
 */
data class JobRevision(val contentId: UUID, val id: UUID, val no: Int, val approvalId: UUID)

/** 주제가 대상인 작업. [researchRevision] 은 접수할 때 가장 최근 조사 회차이고 조사한 적이 없으면 0 이다. 작업의 `subject_version` 이다. */
data class JobTopic(val id: UUID, val researchRevision: Int)

/** [revision] 과 [topic] 이 모두 null 이면 채널이 대상이다. 둘이 함께 있지는 않다. */
data class Job(
    val id: UUID,
    val channelId: UUID,
    val subjectVersion: Int,
    val type: JobType,
    val status: JobStatus,
    val dispatchGeneration: Int,
    val nextRunAt: Instant,
    val lastErrorCode: String?,
    val traceId: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val revision: JobRevision? = null,
    val topic: JobTopic? = null,
    val attempts: List<JobAttempt> = emptyList(),
    /** 조회 시 채널이나 이 작업의 revision이 속한 콘텐츠가 보관되어 있다. */
    val targetArchived: Boolean = false,
)

/** `job_attempts.outcome` 에 적는 값. 뜻은 `docs/contracts.md` 에 있다. */
enum class AttemptOutcome {
    SUCCEEDED, RETRYABLE_ERROR, PERMANENT_ERROR, OUTCOME_UNKNOWN, LEASE_EXPIRED, CANCELLED,
}

/**
 * 실행 중이면 [endedAt] 과 [outcome] 이 null 이다. 이 버전이 모르는 [outcome] 도 읽을 수 있게 적힌 그대로 둔다.
 * [problems] 는 이유를 나눠 적은 실패에만 있다.
 */
class JobAttempt(
    val attemptNo: Int, val startedAt: Instant, val endedAt: Instant?, val outcome: String?, val errorCode: String?,
    val problems: List<JobProblem> = emptyList(),
)
