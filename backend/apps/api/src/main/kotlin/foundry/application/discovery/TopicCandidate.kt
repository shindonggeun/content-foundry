package foundry.application.discovery

import foundry.domainlayer.content.domain.model.ContentState
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import java.time.Instant
import java.util.UUID

/** `topics.title` 과 같다. 고른 질문이 그대로 주제의 제목이 된다. */
const val MAX_QUESTION_LENGTH = 200
const val MAX_MEMO_LENGTH = 2000
const val MAX_URL_LENGTH = 2048

/** 직접 입력, CSV, 피드가 같은 규칙을 쓴다. */
val QUESTION_TEXT = ONE_LINE_TEXT.withoutHiddenText()
val MEMO_TEXT = MULTI_LINE_TEXT.withoutHiddenText()

/** 보여 주기만 하는 주소. `javascript:` 처럼 눌렀을 때 실행되는 것과, 다른 곳처럼 보이게 하는 사용자 정보(`https://news.example@evil.example`)를 막는다. */
val LINK_TEXT = Regex("""(?U)https?://[^\s\p{Cc}\p{Cs}/?#@]+([/?#][^\s\p{Cc}\p{Cs}]*)?""").withoutHiddenText()

enum class CandidateStatus { OPEN, HOLD, REJECTED, SELECTED }

/** [IDEA] 는 아직 질문으로 다듬지 않은 메모다. 처리는 [MANUAL] 과 같다. */
enum class SignalKind { RSS, CSV, MANUAL, IDEA }

/**
 * 후보에 붙일 신호 하나. [question] 이 이미 있는 후보와 같은 질문이면 그 후보에 붙는다.
 * [sourceId] 와 [itemHash] 는 피드의 항목에만, [createdBy] 는 사람이 넣은 것에만 있다.
 */
class NewSignal(
    val kind: SignalKind,
    val question: String,
    val memo: String? = null,
    val link: String? = null,
    val publishedAt: Instant? = null,
    val ratings: Map<ScoreItem, Int> = emptyMap(),
    val sourceId: UUID? = null,
    val itemHash: String? = null,
    val createdBy: UUID? = null,
)

class TopicCandidate(
    val id: UUID,
    val channelId: UUID,
    val question: String,
    val memo: String?,
    val status: CandidateStatus,
    val score: Score,
    /** 목록과 예약 선택의 순서. 확인하지 못한 항목을 만점의 40% 로 본 값이다. */
    val rankPoints: Int,
    val topicId: UUID?,
    val selectedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class Signal(
    val id: UUID,
    val kind: SignalKind,
    val sourceId: UUID?,
    val sourceName: String?,
    val title: String,
    val link: String?,
    val publishedAt: Instant?,
    val ratings: Map<ScoreItem, Int>,
    val observedAt: Instant,
)

/** 순위 순 목록의 자리. 순위가 같으면 먼저 들어온 것이 앞이다. */
class CandidatePosition(val rankPoints: Int, val createdAt: Instant, val id: UUID)

/** 지금 후보 상태에서는 할 수 없는 요청이다. */
class CandidateStateConflictException(override val message: String) : RuntimeException(message)

/** 후보를 여러 개 쓰거나 잠글 때는 질문 해시의 오름차순으로 한다. 순서가 다르면 수집과 가져오기가 서로를 기다린다. */
interface TopicCandidateStore {
    /** 같은 질문이 없으면 [id] 와 [score] 로 만들고, 있으면 그 후보를 잠근다. 있던 후보에는 비어 있던 메모만 채운다. */
    fun upsert(id: UUID, channelId: UUID, question: String, questionHash: String, memo: String?, score: Score): UUID

    /** [itemHashes] 가운데 이미 신호가 있는 것. */
    fun knownItems(channelId: UUID, sourceId: UUID, itemHashes: Collection<String>): Set<String>

    /** 같은 피드 항목의 신호가 이미 있으면 쓰지 않는다. */
    fun insertSignal(channelId: UUID, candidateId: UUID, signal: NewSignal)

    /** 이 후보의 신호에서 점수에 쓰는 것. */
    fun findEvidence(candidateId: UUID): ScoreEvidence

    fun saveScore(candidateId: UUID, score: Score)

    /** 후보가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(candidateId: UUID, userId: UUID): TopicCandidate?

    /** 순위 순. [status] 가 null 이면 모두 읽는다. */
    fun findByChannel(channelId: UUID, status: CandidateStatus?, after: CandidatePosition?, limit: Int): List<TopicCandidate>

    /** 최근 것부터. */
    fun findSignals(candidateId: UUID, limit: Int): List<Signal>

    fun lock(candidateId: UUID): TopicCandidate

    /** 순위가 높은 OPEN 후보를 [limit] 개까지. 잠그지 않는다. */
    fun findTopOpen(channelId: UUID, limit: Int): List<UUID>

    /** 아직 OPEN 인 것만 잠근다. */
    fun lockOpen(candidateIds: List<UUID>): List<TopicCandidate>

    /** 먼저 잠그고 상태를 확인한 뒤에 부른다. 골라서 [topicId] 의 주제로 만들었다. 사람이 골랐으면 [selectedBy], 예약 실행이 골랐으면 [runId] 다. */
    fun select(candidateId: UUID, topicId: UUID, selectedBy: UUID?, runId: UUID?): TopicCandidate

    /** 먼저 잠그고 상태를 확인한 뒤에 부른다. */
    fun changeStatus(candidateId: UUID, status: CandidateStatus): TopicCandidate

    /** 상태가 [contentStates] 인 콘텐츠와, 골랐지만 아직 콘텐츠가 없는 후보의 수. */
    fun countWaiting(channelId: UUID, contentStates: Set<ContentState>): Int
}
