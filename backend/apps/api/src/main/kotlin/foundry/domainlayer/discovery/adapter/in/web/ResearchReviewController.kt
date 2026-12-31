package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.discovery.application.service.MAX_RESEARCH_PROBLEMS
import foundry.domainlayer.discovery.application.service.ResearchReview
import foundry.domainlayer.discovery.application.service.ResearchReviewService
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.NewReview
import foundry.domainlayer.discovery.domain.model.OriginStatement
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.BodyField
import foundry.global.web.BooleanField
import foundry.global.web.CheckedTextField
import foundry.global.web.ErrorDetail
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UTC_INSTANT
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.parseInstant
import foundry.global.web.parseUuid
import foundry.global.web.problems
import foundry.global.web.readJsonObject
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private const val SOURCES = "sources"
private const val REVIEWS = "reviews"
private const val MAX_ITEMS = 10_000

private val RESEARCH_REVISION = IntegerField("researchRevision", 1L..Int.MAX_VALUE)
private val SOURCE_VERSION_ID = TextField("sourceVersionId", 36..36, UUID_TEXT)

/** null 도 적어야 한다. 빠뜨린 것을 따로 된 원자료나 기한이 없는 근거로 읽지 않는다. */
private val SAME_ORIGIN_AS = TextField("sameOriginAs", 36..36, UUID_TEXT, nullable = true)
private val EXPIRES_AT = TextField("expiresAt", 20..30, UTC_INSTANT, nullable = true)

private val CLAIM_ID = TextField("claimId", 36..36, UUID_TEXT)
private val EVIDENCE_INDEX = IntegerField("evidenceIndex", 0L..Int.MAX_VALUE)
private val FINDING = CheckedTextField("finding") { value ->
    val names = EvidenceFinding.entries.map { it.name }
    if (value in names) null else "${names.joinToString()} 중 하나여야 합니다"
}
private val LOCATOR_CONFIRMED = BooleanField("locatorConfirmed")
private val RIGHTS_CONFIRMED = BooleanField("rightsConfirmed")

private val SOURCE_FIELDS = listOf(SOURCE_VERSION_ID, SAME_ORIGIN_AS)
private val REVIEW_FIELDS = listOf(CLAIM_ID, EVIDENCE_INDEX, FINDING, LOCATOR_CONFIRMED, RIGHTS_CONFIRMED, EXPIRES_AT)

/** 재전송에는 처음 답한 값 그대로다. */
class ResearchReviewedResponse(val topicId: UUID, val researchRevision: Int)

@RestController
@Profile("api")
class ResearchReviewController(private val service: ResearchReviewService, private val json: JsonMapper) {
    @PostMapping("/api/v1/topics/{topicId}/research-reviews", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun review(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val topic = parseUuid("topicId", topicId)
        val key = request.idempotencyKey()
        val body = request.readJsonObject(::reviewProblems)
        val hash = requestHash("POST", "/api/v1/topics/$topic/research-reviews", body.hashed())
        return service.save(
            session.actor, topic, body.toReview(), IdempotentRequest("reviewResearch", key, hash), request.traceId,
        ) { it.toStored() }.toResponseEntity()
    }

    private fun ResearchRevision.toStored() = StoredResponse(
        HttpStatus.CREATED.value(),
        json.writeValueAsString(ResearchReviewedResponse(topicId, researchRevision)),
        location = "/api/v1/topics/$topicId/research?researchRevision=$researchRevision",
    )
}

/** 틀린 곳이 많으면 앞에서부터 답해 응답이 본문보다 커지지 않게 한다. */
internal fun reviewProblems(root: JsonNode): List<ErrorDetail> {
    val shape = root.problems(
        mapOf(
            RESEARCH_REVISION.name to RESEARCH_REVISION::problem,
            SOURCES to { arrayProblem(it, 0..MAX_ITEMS) },
            REVIEWS to { arrayProblem(it, 1..MAX_ITEMS) },
        ),
    )
    return (shape + root.itemProblems(SOURCES, SOURCE_FIELDS) + root.itemProblems(REVIEWS, REVIEW_FIELDS))
        .take(MAX_RESEARCH_PROBLEMS)
}

private fun arrayProblem(value: JsonNode?, size: IntRange): String? = when {
    value == null || value.isNull -> "필수입니다"
    !value.isArray -> "배열이어야 합니다"
    value.size() !in size -> "${size.first}~${size.last}개여야 합니다"
    else -> null
}

private fun JsonNode.itemProblems(name: String, fields: List<BodyField>): List<ErrorDetail> {
    val items = this[name]?.takeIf { it.isArray } ?: return emptyList()
    val checks = fields.associate { it.name to it::problem }
    return items.values().flatMapIndexed { index, item ->
        val at = "/$name/$index"
        if (item.isObject) item.problems(checks, at) else listOf(ErrorDetail(at, "객체여야 합니다"))
    }
}

/** 요청 해시에 넣을 값. 이름은 앞의 `/` 를 뺀 JSON Pointer 다. */
private fun JsonNode.hashed(): Map<String, String?> = buildMap {
    put(RESEARCH_REVISION.name, RESEARCH_REVISION.text(this@hashed[RESEARCH_REVISION.name]))
    listOf(SOURCES to SOURCE_FIELDS, REVIEWS to REVIEW_FIELDS).forEach { (name, fields) ->
        this@hashed[name].values().forEachIndexed { index, item ->
            fields.forEach { put("$name/$index/${it.name}", item.textOf(it)) }
        }
    }
}

/** [reviewProblems] 를 통과한 본문. */
internal fun JsonNode.toReview() = ResearchReview(
    researchRevision = this[RESEARCH_REVISION.name].intValue(),
    sources = this[SOURCES].values().map {
        OriginStatement(it.uuidOf(SOURCE_VERSION_ID), it.textOf(SAME_ORIGIN_AS)?.let(UUID::fromString))
    },
    reviews = this[REVIEWS].values().mapIndexed { index, it ->
        NewReview(
            claimId = it.uuidOf(CLAIM_ID),
            evidenceIndex = it[EVIDENCE_INDEX.name].intValue(),
            finding = EvidenceFinding.valueOf(it[FINDING.name].stringValue()),
            locatorConfirmed = it[LOCATOR_CONFIRMED.name].booleanValue(),
            rightsConfirmed = it[RIGHTS_CONFIRMED.name].booleanValue(),
            expiresAt = it.textOf(EXPIRES_AT)?.let { at -> parseInstant("/$REVIEWS/$index/${EXPIRES_AT.name}", at) },
        )
    },
)

private fun JsonNode.textOf(field: BodyField): String? = this[field.name].takeUnless { it.isNull }?.let(field::text)

private fun JsonNode.uuidOf(field: BodyField): UUID = UUID.fromString(field.text(this[field.name]))
