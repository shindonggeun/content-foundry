package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.ReapprovalReason
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.content.domain.model.SeenDecision
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.withoutHiddenText
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val SCRIPT_APPROVALS = "/api/v1/revisions/{revisionId}/script-approvals"
private val DECISION = TextField("decision", 1..16, Regex(ApprovalDecision.entries.joinToString("|")))

/** 사람이 본 revision 의 번호와 `scriptSubjectHash`. 검수 요청도 같은 값을 받는다. */
internal val SUBJECT_VERSION = IntegerField("subjectVersion", 0L..Int.MAX_VALUE)
internal val SUBJECT_HASH = TextField("subjectHash", 64..64, Regex("[0-9a-f]{64}"))

private val SETTINGS_VERSION = IntegerField("productionSettingsVersion", 1L..Int.MAX_VALUE, required = false)

/** null 은 결정이 없는 것을 봤다는 뜻이라, 보내지 않은 것과 구별한다. */
private const val NO_DECISION = "null"
private val LAST_DECISION_ID = TextField("lastDecisionId", 36..36, UUID_TEXT, required = false, nullText = NO_DECISION)
private val NOTES = TextField("notes", 1..2000, MULTI_LINE_TEXT.withoutHiddenText(), required = false)

class ApprovalResponse(
    val approvalId: UUID,
    val subjectId: UUID,
    val subjectVersion: Int,
    val subjectHash: String,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
)

class ScriptDecisionResponse(
    val approvalId: UUID,
    val subjectId: UUID,
    val subjectVersion: Int,
    val subjectHash: String,
    val decision: ApprovalDecision,
    val decidedAt: Instant,
    val notes: String?,
)

class ScriptReapprovalResponse(
    val reason: ReapprovalReason,
    val productionSettingsVersion: Int,
    val voiceSource: VoiceSource,
    val voiceId: String?,
    val problem: String?,
)

class ScriptApprovalHistoryResponse(
    val items: List<ScriptDecisionResponse>,
    val effectiveApprovalId: UUID?,
    val reapproval: ScriptReapprovalResponse?,
)

@RestController
@Profile("api")
class ScriptApprovalController(private val approvals: ScriptApprovals, private val json: JsonMapper) {
    @PostMapping(SCRIPT_APPROVALS, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun decide(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val revision = parseUuid("revisionId", revisionId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(DECISION, SUBJECT_VERSION, SUBJECT_HASH, SETTINGS_VERSION, LAST_DECISION_ID, NOTES)
        val reviewed = NewScriptDecision(
            decision = ApprovalDecision.valueOf(body.getValue(DECISION.name)),
            revisionNo = body.getValue(SUBJECT_VERSION.name).toInt(),
            subjectHash = body.getValue(SUBJECT_HASH.name),
            notes = body[NOTES.name],
            productionSettingsVersion = body[SETTINGS_VERSION.name]?.toInt(),
            lastDecision = body[LAST_DECISION_ID.name]?.let { id ->
                SeenDecision(id.takeUnless { it == NO_DECISION }?.let(UUID::fromString))
            },
        )
        // 보내지 않은 필드는 body 에 없어, 그 필드가 생기기 전에 저장한 요청의 해시와 같다
        val hash = requestHash("POST", "/api/v1/revisions/$revision/script-approvals", body)
        return approvals.decide(
            session.actor,
            revision,
            reviewed,
            IdempotentRequest("approveScript", key, hash),
            request.traceId,
        ) { StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(it.toResponse())) }.toResponseEntity()
    }

    @GetMapping(SCRIPT_APPROVALS)
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
    ): ScriptApprovalHistoryResponse {
        val history = approvals.list(session.actor, parseUuid("revisionId", revisionId))
        val reapproval = history.reapproval?.let {
            val voice = it.settings.values
            ScriptReapprovalResponse(it.reason, it.settings.version, voice.voiceSource, voice.voiceId, it.problem)
        }
        return ScriptApprovalHistoryResponse(history.items.map { it.toDecision() }, history.effective?.id, reapproval)
    }

    private fun ScriptApproval.toResponse() =
        ApprovalResponse(id, revision.id, revision.revisionNo, subjectHash, decision, decidedAt)

    private fun ScriptApproval.toDecision() =
        ScriptDecisionResponse(id, revision.id, revision.revisionNo, subjectHash, decision, decidedAt, notes)
}
