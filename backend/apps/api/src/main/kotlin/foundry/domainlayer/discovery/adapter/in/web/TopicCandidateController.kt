package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.TopicCandidateService
import foundry.domainlayer.discovery.domain.model.CandidatePosition
import foundry.domainlayer.discovery.domain.model.CandidateStatus
import foundry.domainlayer.discovery.domain.model.LINK_TEXT
import foundry.domainlayer.discovery.domain.model.MAX_MEMO_LENGTH
import foundry.domainlayer.discovery.domain.model.MAX_QUESTION_LENGTH
import foundry.domainlayer.discovery.domain.model.MAX_RATING
import foundry.domainlayer.discovery.domain.model.MAX_URL_LENGTH
import foundry.domainlayer.discovery.domain.model.MEMO_TEXT
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.QUESTION_TEXT
import foundry.domainlayer.discovery.domain.model.Score
import foundry.domainlayer.discovery.domain.model.ScoreItem
import foundry.domainlayer.discovery.domain.model.Signal
import foundry.domainlayer.discovery.domain.model.SignalKind
import foundry.domainlayer.discovery.domain.model.TopicCandidate
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.BodyField
import foundry.global.web.ErrorDetail
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseUuid
import foundry.global.web.readJsonObject
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import foundry.global.web.unknownFields
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val CANDIDATES = "/api/v1/channels/{channelId}/topic-candidates"
private const val CANDIDATE = "/api/v1/topic-candidates/{candidateId}"

private val KIND = TextField("kind", 1..16, Regex("${SignalKind.MANUAL}|${SignalKind.IDEA}"))
private val QUESTION = TextField("question", 1..MAX_QUESTION_LENGTH, QUESTION_TEXT)
private val MEMO = TextField("memo", 1..MAX_MEMO_LENGTH, MEMO_TEXT, required = false)
private val LINK = TextField("link", 1..MAX_URL_LENGTH, LINK_TEXT, required = false)
private val FIELDS = listOf(KIND, QUESTION, MEMO, LINK)
private const val RATINGS = "ratings"
private val RATING_FIELDS = ScoreItem.entries.map { IntegerField(it.name, 0L..MAX_RATING, required = false) }

/** 길이는 본문 한도가 먼저 막는다. */
private val CSV = TextField("csv", 1..65536)
private val CURSOR = Regex("""([0-9]{1,3})_([0-9]{1,18})_($UUID_TEXT)""")

class ScoreComponentResponse(val item: ScoreItem, val points: Int?, val maximum: Int, val reason: String)

class ScoreResponse(
    val version: String,
    val points: Int,
    val knownMaximum: Int,
    val components: List<ScoreComponentResponse>,
)

class TopicCandidateResponse(
    val candidateId: UUID,
    val channelId: UUID,
    val question: String,
    val memo: String?,
    val status: CandidateStatus,
    val score: ScoreResponse,
    val topicId: UUID?,
    val selectedAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class AddedCandidateResponse(val merged: Boolean, val candidate: TopicCandidateResponse)

class ImportedCandidatesResponse(val created: Int, val merged: Int)

class TopicCandidatePageResponse(val items: List<TopicCandidateResponse>, val nextCursor: String?)

class SignalSourceResponse(val sourceId: UUID, val name: String)

class SignalResponse(
    val signalId: UUID,
    val kind: SignalKind,
    val source: SignalSourceResponse?,
    val title: String,
    val link: String?,
    val publishedAt: Instant?,
    val ratings: Map<ScoreItem, Int>,
    val observedAt: Instant,
)

class TopicCandidateDetailResponse(val candidate: TopicCandidateResponse, val signals: List<SignalResponse>)

@RestController
@Profile("api")
class TopicCandidateController(private val candidates: TopicCandidateService, private val json: JsonMapper) {
    @PostMapping(CANDIDATES, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun add(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readJsonObject { it.problems() }
        val fields = body.textsOf(FIELDS)
        val ratings = body[RATINGS]?.textsOf(RATING_FIELDS).orEmpty()
        val hash = requestHash(
            "POST", "/api/v1/channels/$channel/topic-candidates", fields + ratings.mapKeys { "$RATINGS/${it.key}" },
        )
        val signal = NewSignal(
            SignalKind.valueOf(fields.getValue(KIND.name)),
            fields.getValue(QUESTION.name),
            fields[MEMO.name],
            fields[LINK.name],
            ratings = ratings.map { (item, rating) -> ScoreItem.valueOf(item) to rating.toInt() }.toMap(),
            createdBy = session.actor.userId,
        )
        return candidates.add(
            session.actor, channel, signal, IdempotentRequest("addTopicCandidate", key, hash), request.traceId,
        ) { candidate, created ->
            StoredResponse(
                (if (created) HttpStatus.CREATED else HttpStatus.OK).value(),
                json.writeValueAsString(AddedCandidateResponse(merged = !created, candidate.toResponse())),
                location = "/api/v1/topic-candidates/${candidate.id}".takeIf { created },
            )
        }.toResponseEntity()
    }

    @PostMapping("$CANDIDATES/import", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun importCsv(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(CSV)
        val hash = requestHash("POST", "/api/v1/channels/$channel/topic-candidates/import", body)
        return candidates.importCsv(
            session.actor,
            channel,
            body.getValue(CSV.name),
            IdempotentRequest("importTopicCandidates", key, hash),
            request.traceId,
        ) {
            StoredResponse(HttpStatus.OK.value(), json.writeValueAsString(ImportedCandidatesResponse(it.created, it.merged)))
        }.toResponseEntity()
    }

    @GetMapping(CANDIDATES)
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): TopicCandidatePageResponse {
        val page = candidates.list(
            session.actor,
            parseUuid("channelId", channelId),
            status?.let { value -> CandidateStatus.entries.find { it.name == value } ?: invalid("status", "모르는 상태입니다") },
            cursor?.let(::parseCursor),
            parseLimit(limit),
        )
        return TopicCandidatePageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    @GetMapping(CANDIDATE)
    fun get(@AuthenticationPrincipal session: Session, @PathVariable candidateId: String): TopicCandidateDetailResponse {
        val found = candidates.get(session.actor, parseUuid("candidateId", candidateId))
        return TopicCandidateDetailResponse(found.candidate.toResponse(), found.signals.map { it.toResponse() })
    }

    /** 요청 본문은 없다. 보내도 읽지 않는다. 아래 둘도 같다. */
    @PostMapping("$CANDIDATE/select")
    fun select(@AuthenticationPrincipal session: Session, @PathVariable candidateId: String, request: HttpServletRequest) =
        decide(session, candidateId, "select", "selectTopicCandidate", request, candidates::select)

    @PostMapping("$CANDIDATE/hold")
    fun hold(@AuthenticationPrincipal session: Session, @PathVariable candidateId: String, request: HttpServletRequest) =
        decide(session, candidateId, "hold", "holdTopicCandidate", request, candidates::hold)

    @PostMapping("$CANDIDATE/reject")
    fun reject(@AuthenticationPrincipal session: Session, @PathVariable candidateId: String, request: HttpServletRequest) =
        decide(session, candidateId, "reject", "rejectTopicCandidate", request, candidates::reject)

    private fun decide(
        session: Session,
        candidateId: String,
        path: String,
        operation: String,
        request: HttpServletRequest,
        change: (Actor, UUID, IdempotentRequest, String, (TopicCandidate) -> StoredResponse) -> StoredResponse,
    ): ResponseEntity<String> {
        val candidate = parseUuid("candidateId", candidateId)
        val hash = requestHash("POST", "/api/v1/topic-candidates/$candidate/$path")
        val idempotent = IdempotentRequest(operation, request.idempotencyKey(), hash)
        return change(session.actor, candidate, idempotent, request.traceId) {
            StoredResponse(HttpStatus.OK.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    private fun parseCursor(value: String): CandidatePosition {
        val (rank, micros, id) = CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        return CandidatePosition(rank.toInt(), Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
    }

    /** DB 시각은 마이크로초까지라 잃는 값이 없다. */
    private fun CandidatePosition.toCursor() = "${rankPoints}_${ChronoUnit.MICROS.between(Instant.EPOCH, createdAt)}_$id"

    private fun TopicCandidate.toResponse() = TopicCandidateResponse(
        candidateId = id,
        channelId = channelId,
        question = question,
        memo = memo,
        status = status,
        score = score.toResponse(),
        topicId = topicId,
        selectedAt = selectedAt,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun Score.toResponse() = ScoreResponse(
        version, points, knownMaximum,
        components.map { (item, component) ->
            ScoreComponentResponse(item, component.points, item.maximum, component.reason)
        },
    )

    private fun Signal.toResponse() = SignalResponse(
        signalId = id,
        kind = kind,
        source = sourceId?.let { SignalSourceResponse(it, checkNotNull(sourceName)) },
        title = title,
        link = link,
        publishedAt = publishedAt,
        ratings = ratings,
        observedAt = observedAt,
    )
}

private fun JsonNode.problems(): List<ErrorDetail> {
    val ratings = this[RATINGS]
    return unknownFields(FIELDS.map { it.name }.toSet() + RATINGS) + problemsOf(FIELDS) + when {
        ratings == null -> emptyList()
        !ratings.isObject -> listOf(ErrorDetail("/$RATINGS", "객체여야 합니다"))
        else -> ratings.unknownFields(RATING_FIELDS.map { it.name }.toSet(), "/$RATINGS") +
            ratings.problemsOf(RATING_FIELDS, "/$RATINGS")
    }
}

private fun JsonNode.problemsOf(fields: List<BodyField>, at: String = "") =
    fields.mapNotNull { field -> field.problem(this[field.name])?.let { ErrorDetail("$at/${field.name}", it) } }

private fun JsonNode.textsOf(fields: List<BodyField>): Map<String, String> = fields.mapNotNull { field ->
    this[field.name]?.takeUnless { it.isNull }?.let { field.name to field.text(it) }
}.toMap()
