package foundry.domainlayer.production.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.SeenDecision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.production.application.service.AcceptedProduction
import foundry.domainlayer.production.application.service.CurrentProduction
import foundry.domainlayer.production.application.service.FirstReviewView
import foundry.domainlayer.production.application.service.FirstReviews
import foundry.domainlayer.production.application.service.ReviewedTargets
import foundry.domainlayer.production.application.service.SceneProgress
import foundry.domainlayer.production.domain.model.ApprovalTarget
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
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
import java.util.UUID

private val TOPIC_HASH = hashField("topicHash")
private val RESEARCH_REVISION = IntegerField("researchRevision", 1L..Int.MAX_VALUE)
private val EVIDENCE_HASH = hashField("evidenceHash")
private val REVISION_NO = IntegerField("revisionNo", 1L..Int.MAX_VALUE)
private val SCRIPT_HASH = hashField("scriptHash")
private val PRODUCTION_HASH = hashField("productionHash")
private val SETTINGS_VERSION = IntegerField("productionSettingsVersion", 1L..Int.MAX_VALUE)

/** null 은 대본의 결정이 없는 것을 봤다는 뜻이라, 보내지 않은 것과 구별한다. */
private const val NO_DECISION = "null"
private val LAST_SCRIPT_DECISION_ID = TextField("lastScriptDecisionId", 36..36, UUID_TEXT, required = false, nullText = NO_DECISION)

private fun hashField(name: String) = TextField(name, 64..64, Regex("[0-9a-f]{64}"))

class ReviewTargetResponse(val subjectId: UUID, val subjectVersion: Int, val subjectHash: String, val approvalId: UUID?)

/** [title] 과 [brief] 는 [subjectHash] 가 묶은 글이다. */
class ReviewTopicResponse(
    val subjectId: UUID, val subjectVersion: Int, val subjectHash: String, val approvalId: UUID?, val title: String, val brief: String?,
)

/** 제작의 해시에 든 장면. 연결한 영상이 없으면 [assetId], [tool], [visibleWatermark] 가 null 이다. [willGenerate] 는 해시에 없다. */
class ReviewSceneResponse(
    val sceneId: UUID, val sceneNo: Int, val assetId: UUID?, val voiceChecked: Boolean, val tool: VideoTool?,
    val visibleWatermark: Boolean?, val willGenerate: Boolean,
)

/** [sceneNo] 가 없으면 제작 전체의 문제다. */
class ReviewProblemResponse(val sceneNo: Int?, val reason: String)

class SceneStepResponse(val step: SceneStep, val jobId: UUID, val status: JobStatus, val lastErrorCode: String?)

class SceneProgressResponse(val sceneId: UUID, val sceneNo: Int, val regenerated: Boolean, val steps: List<SceneStepResponse>)

class CurrentProductionResponse(
    val productionId: UUID, val productionNo: Int, val valid: Boolean, val finished: Boolean, val jobId: UUID, val jobStatus: JobStatus,
    val scenes: List<SceneProgressResponse>,
)

class FirstReviewResponse(
    val topic: ReviewTopicResponse,
    val evidence: ReviewTargetResponse,
    val script: ReviewTargetResponse,
    val production: ReviewTargetResponse,
    val productionSettingsVersion: Int,
    val voiceSource: VoiceSource,
    val captionPresetId: String,
    val narrationTrackId: UUID?,
    val scenes: List<ReviewSceneResponse>,
    val problems: List<ReviewProblemResponse>,
    val lastScriptDecisionId: UUID?,
    val currentProduction: CurrentProductionResponse?,
    val acceptanceEnabled: Boolean,
)

class AcceptedProductionResponse(
    val productionId: UUID, val productionNo: Int, val finished: Boolean, val jobId: UUID, val jobStatus: JobStatus,
)

@RestController
@Profile("api")
class FirstReviewController(private val reviews: FirstReviews, private val json: JsonMapper) {
    @GetMapping("/api/v1/contents/{contentId}/first-review")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable contentId: String): FirstReviewResponse =
        reviews.get(session.actor, parseUuid("contentId", contentId)).toResponse()

    @PostMapping("/api/v1/contents/{contentId}/first-approvals", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun approve(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val content = parseUuid("contentId", contentId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(
            TOPIC_HASH, RESEARCH_REVISION, EVIDENCE_HASH, REVISION_NO, SCRIPT_HASH, PRODUCTION_HASH, SETTINGS_VERSION,
            LAST_SCRIPT_DECISION_ID,
        )
        val reviewed = ReviewedTargets(
            topicHash = body.getValue(TOPIC_HASH.name),
            researchRevision = body.getValue(RESEARCH_REVISION.name).toInt(),
            evidenceHash = body.getValue(EVIDENCE_HASH.name),
            revisionNo = body.getValue(REVISION_NO.name).toInt(),
            scriptHash = body.getValue(SCRIPT_HASH.name),
            productionHash = body.getValue(PRODUCTION_HASH.name),
            productionSettingsVersion = body.getValue(SETTINGS_VERSION.name).toInt(),
            lastScriptDecision = body[LAST_SCRIPT_DECISION_ID.name]?.let { id ->
                SeenDecision(id.takeUnless { it == NO_DECISION }?.let(UUID::fromString))
            },
        )
        // 보내지 않은 필드는 body 에 없어, 그 필드가 생기기 전에 저장한 요청의 해시와 같다
        val hash = requestHash("POST", "/api/v1/contents/$content/first-approvals", body)
        val accepted = IdempotentRequest("approveFirstReview", key, hash)
        return reviews.approve(session.actor, content, reviewed, accepted, request.traceId) {
            StoredResponse(HttpStatus.ACCEPTED.value(), json.writeValueAsString(it.toResponse()))
        }.toResponseEntity()
    }

    private fun CurrentProduction.toResponse() = CurrentProductionResponse(
        production.id, production.productionNo, valid, finished, job.id, job.status, scenes.map { it.toResponse() },
    )

    private fun SceneProgress.toResponse() = SceneProgressResponse(
        scene.id, scene.seq, regenerated,
        jobs.map { (step, job) -> SceneStepResponse(step, job.id, job.status, job.lastErrorCode) },
    )

    private fun FirstReviewView.toResponse() = FirstReviewResponse(
        topic = review.targets.topic.run {
            ReviewTopicResponse(id, version, hash, review.topicApprovalId, review.topic.title, review.topic.brief)
        },
        evidence = review.targets.evidence.toResponse(review.evidenceApprovalId),
        script = review.targets.script.toResponse(review.scriptApprovalId),
        production = review.targets.production.toResponse(review.productionApprovalId),
        productionSettingsVersion = review.settingsVersion,
        voiceSource = review.voiceSource,
        captionPresetId = review.captionPresetId,
        narrationTrackId = review.narrationTrackId,
        scenes = review.scenes.map {
            ReviewSceneResponse(
                it.id, it.seq, it.clip?.assetId, it.clip?.voiceChecked == true, it.clip?.tool, it.clip?.visibleWatermark,
                willGenerate = it in review.generatedScenes,
            )
        },
        problems = review.problems.map { ReviewProblemResponse(it.sceneNo, it.reason) },
        lastScriptDecisionId = lastScriptDecisionId,
        currentProduction = current?.toResponse(),
        acceptanceEnabled = acceptanceOn,
    )

    private fun ApprovalTarget.toResponse(approvalId: UUID?) = ReviewTargetResponse(id, version, hash, approvalId)

    private fun AcceptedProduction.toResponse() =
        AcceptedProductionResponse(production.id, production.productionNo, finished, job.id, job.status)
}
