package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.discovery.application.service.ClaimLinkSettings
import foundry.domainlayer.discovery.application.service.LinkedClaim
import foundry.domainlayer.discovery.application.service.MAX_RESEARCH_PROBLEMS
import foundry.domainlayer.discovery.application.service.ScriptClaimService
import foundry.domainlayer.discovery.application.service.ScriptClaims
import foundry.domainlayer.discovery.application.service.ScriptPhrase
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.global.web.BodyField
import foundry.global.web.CheckedTextField
import foundry.global.web.ErrorDetail
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.expectedVersion
import foundry.global.web.parseUuid
import foundry.global.web.problems
import foundry.global.web.readJsonObject
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/revisions/{revisionId}/claim-links"
private const val ENTRIES = "entries"

/** 문구 121개에 주장을 10개씩 이은 수. 본문이 64KiB 까지라 보통은 그 전에 막힌다. */
private const val MAX_ENTRIES = 1210

private val RESEARCH_REVISION = IntegerField("researchRevision", 1L..Int.MAX_VALUE)
private val TARGET = nameOf<ClaimTarget>("target")
private val SCENE_SEQ = IntegerField("sceneSeq", 1L..60)
private val CLAIM_ID = TextField("claimId", 36..36, UUID_TEXT)
private val CLAIM_VERSION = IntegerField("claimVersion", 1L..Int.MAX_VALUE)
private val NO_CLAIM_REASON = nameOf<NoClaimReason>("noClaimReason")

/** [UNLINKED] 는 아직 표시하지 않은 문구다. */
enum class PhraseStatus { UNLINKED, NO_CLAIM, LINKED }

class ClaimLinksResponse(
    val revisionId: UUID,
    val contentVersion: Int,
    val setNo: Int?,
    val researchRevision: Int?,
    val latestResearchRevision: Int?,
    val checkedAt: Instant,
    val claims: List<LinkedClaimResponse>,
    val phrases: List<PhraseResponse>,
)

class PhraseResponse(
    val target: ClaimTarget,
    val sceneSeq: Int?,
    val status: PhraseStatus,
    val noClaimReason: NoClaimReason?,
    val claimIds: List<UUID>,
)

class LinkedClaimResponse(
    val claimId: UUID,
    val version: Int,
    val statement: String,
    val scope: String,
    val type: ClaimType,
    val verificationStatus: VerificationStatus,
)

@RestController
@Profile("api")
class ScriptClaimController(private val service: ScriptClaimService) {
    /** ETag 를 주지 않는다. 콘텐츠의 버전이 그대로여도 시간이 지나면 판정이 달라져, 304 로 답하면 옛 판정이 남는다. */
    @GetMapping(PATH)
    fun get(@AuthenticationPrincipal session: Session, @PathVariable revisionId: String): ClaimLinksResponse {
        val revision = parseUuid("revisionId", revisionId)
        return service.get(session.actor, revision).toResponse(revision)
    }

    /** 전체를 바꾼다. 다시 보낸 요청은 버전에서 거절되므로 멱등 키를 받지 않는다. */
    @PutMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun replace(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<ClaimLinksResponse> {
        val revision = parseUuid("revisionId", revisionId)
        val expected = request.expectedVersion()
        val body = request.readJsonObject(::linkProblems)
        val saved = service.replace(
            session.actor, revision, expected, body[RESEARCH_REVISION.name].intValue(),
            body[ENTRIES].values().map { it.toEntry() }, request.traceId,
        )
        return ResponseEntity.ok().eTag("\"${saved.contentVersion}\"").body(saved.toResponse(revision))
    }

    private fun ScriptClaims.toResponse(revisionId: UUID) = ClaimLinksResponse(
        revisionId, contentVersion, setNo, researchRevision, latestResearchRevision, checkedAt,
        claims.map { it.toResponse() }, phrases.map { it.toResponse() },
    )

    private fun ScriptPhrase.toResponse(): PhraseResponse {
        val status = when {
            noClaimReason != null -> PhraseStatus.NO_CLAIM
            claimIds.isNotEmpty() -> PhraseStatus.LINKED
            else -> PhraseStatus.UNLINKED
        }
        return PhraseResponse(place.target, place.sceneSeq, status, noClaimReason, claimIds)
    }

    private fun LinkedClaim.toResponse() =
        LinkedClaimResponse(subject.claimId, subject.version, subject.statement, subject.scope, subject.type, status)
}

@Configuration(proxyBeanMethods = false)
@Profile("api")
class ScriptClaimConfig {
    /** 비어 있으면 꺼진 것이다. true 나 false 로 읽을 수 없으면 기동하지 않는다. */
    @Bean
    fun claimLinkSettings(@Value("\${foundry.claim-links.save-enabled:}") enabled: Boolean?) = ClaimLinkSettings(enabled == true)
}

private inline fun <reified T : Enum<T>> nameOf(field: String) = CheckedTextField(field) { value ->
    val names = enumValues<T>().map { it.name }
    if (value in names) null else "${names.joinToString()} 중 하나여야 합니다"
}

/** 틀린 곳이 많으면 앞에서부터 답해 응답이 본문보다 커지지 않게 한다. */
private fun linkProblems(root: JsonNode): List<ErrorDetail> {
    val shape = root.problems(mapOf(RESEARCH_REVISION.name to RESEARCH_REVISION::problem, ENTRIES to ::entriesProblem))
    val entries = root[ENTRIES]?.takeIf { it.isArray }?.values().orEmpty()
    return (shape + entries.flatMapIndexed { index, it -> it.entryProblems("/$ENTRIES/$index") }).take(MAX_RESEARCH_PROBLEMS)
}

private fun entriesProblem(value: JsonNode?): String? = when {
    value == null || value.isNull -> "필수입니다"
    !value.isArray -> "배열이어야 합니다"
    value.size() > MAX_ENTRIES -> "${MAX_ENTRIES}개까지입니다"
    else -> null
}

/** 주장을 잇거나 주장이 없는 이유를 적는다. null 은 보내지 않은 것과 같다. */
private fun JsonNode.entryProblems(at: String): List<ErrorDetail> {
    if (!isObject) return listOf(ErrorDetail(at, "객체여야 합니다"))
    val title = this[TARGET.name]?.stringValue(null) == ClaimTarget.TITLE.name
    val linked = sent(CLAIM_ID) || sent(CLAIM_VERSION)
    return problems(
        mapOf(
            TARGET.name to TARGET::problem,
            SCENE_SEQ.name to { if (title) "제목에는 적지 않습니다".takeIf { sent(SCENE_SEQ) } else SCENE_SEQ.problem(it) },
            CLAIM_ID.name to { if (linked) CLAIM_ID.problem(it) else null },
            CLAIM_VERSION.name to { if (linked) CLAIM_VERSION.problem(it) else null },
            NO_CLAIM_REASON.name to {
                when {
                    linked -> "주장을 이은 항목에는 적지 않습니다".takeIf { sent(NO_CLAIM_REASON) }
                    sent(NO_CLAIM_REASON) -> NO_CLAIM_REASON.problem(it)
                    else -> "claimId 와 claimVersion 이 없으면 필수입니다"
                }
            },
        ),
        at,
    )
}

private fun JsonNode.sent(field: BodyField): Boolean = this[field.name]?.isNull == false

/** [linkProblems] 를 통과한 항목. */
private fun JsonNode.toEntry() = ClaimEntry(
    ClaimPlace(ClaimTarget.valueOf(TARGET.text(this[TARGET.name])), if (sent(SCENE_SEQ)) this[SCENE_SEQ.name].intValue() else null),
    if (sent(CLAIM_ID)) {
        ClaimRef(UUID.fromString(CLAIM_ID.text(this[CLAIM_ID.name])), this[CLAIM_VERSION.name].intValue())
    } else {
        NoClaimReason.valueOf(NO_CLAIM_REASON.text(this[NO_CLAIM_REASON.name]))
    },
)
