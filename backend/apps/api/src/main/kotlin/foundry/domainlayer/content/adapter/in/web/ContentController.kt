package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentPosition
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDiff
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.Scene
import foundry.domainlayer.content.domain.model.SceneChange
import foundry.domainlayer.content.domain.model.SceneDiff
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.web.LargeBodies
import foundry.global.web.TextField
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseUuid
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private val SEARCH = TextField("q", 1..200, ONE_LINE_TEXT)

class ContentResponse(
    val contentId: UUID,
    val channelId: UUID,
    val topic: ContentTopicResponse,
    val state: ContentState,
    val version: Int,
    val currentRevision: RevisionSummaryResponse?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val archivedAt: Instant? = null,
)

class ContentTopicResponse(val topicId: UUID, val title: String)

class RevisionSummaryResponse(
    val revisionId: UUID,
    val revisionNo: Int,
    val title: String,
    val sceneCount: Int,
    val contentHash: String,
    val createdAt: Instant,
)

class ContentPageResponse(val items: List<ContentResponse>, val nextCursor: String?)

class RevisionResponse(
    val revisionId: UUID,
    val contentId: UUID,
    val revisionNo: Int,
    val title: String,
    val sceneCount: Int,
    val contentHash: String,
    val scriptSubjectHash: String,
    val createdAt: Instant,
    val scenes: List<SceneResponse>,
    val source: RevisionSourceResponse?,
    val claimLinks: RevisionClaimLinksResponse?,
)

/** 지금 연결 묶음. [evidenceApprovalId] 는 `scriptSubjectHash` 에 넣은 값이고, null 이면 근거 승인이 먼저 필요하다. */
class RevisionClaimLinksResponse(val setNo: Int, val researchRevision: Int, val evidenceApprovalId: UUID?)

class RevisionSourceResponse(
    val conversationId: UUID,
    val messageId: UUID,
    val sceneSeq: Int?,
    val template: SourceTemplateResponse?,
    val provider: String?,
    val model: String?,
    val importedFrom: String?,
)

class SourceTemplateResponse(val templateId: UUID, val version: Int)

class SceneResponse(
    val sceneId: UUID,
    val seq: Int,
    val durationMs: Int,
    val narration: String,
    val caption: String,
    val imagePrompt: String?,
    val videoPrompt: String?,
)

class RevisionDiffResponse(
    val from: RevisionSummaryResponse,
    val to: RevisionSummaryResponse,
    val identical: Boolean,
    val titleChanged: Boolean,
    val scenes: List<SceneDiffResponse>,
)

class SceneDiffResponse(
    val seq: Int,
    val change: SceneChange,
    val changedFields: List<String>,
    val fromSceneId: UUID?,
    val toSceneId: UUID?,
)

@RestController
@Profile("api")
class ContentController(
    private val contents: ContentService,
    private val approvals: ScriptApprovals,
    private val bodies: LargeBodies,
    private val json: JsonMapper,
) {
    /** 요청 본문은 없다. 보내도 읽지 않는다. */
    @PostMapping("/api/v1/topics/{topicId}/contents")
    fun create(
        @AuthenticationPrincipal session: Session,
        @PathVariable topicId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val topic = parseUuid("topicId", topicId)
        val hash = requestHash("POST", "/api/v1/topics/$topic/contents")
        return contents.create(
            session.actor,
            topic,
            IdempotentRequest("createContent", request.idempotencyKey(), hash),
            request.traceId,
        ) {
            val body = json.writeValueAsString(it.toResponse())
            StoredResponse(HttpStatus.CREATED.value(), body, location = "/api/v1/contents/${it.id}")
        }.toResponseEntity()
    }

    @GetMapping("/api/v1/channels/{channelId}/contents")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) archived: String? = null,
        @RequestParam(required = false) q: String? = null,
    ): ContentPageResponse {
        val page = contents.list(
            session.actor,
            parseUuid("channelId", channelId),
            state?.let(::parseState),
            cursor?.let(::parseCursor),
            parseLimit(limit),
            archived?.let { it.toBooleanStrictOrNull() ?: invalid("archived", "true 나 false 여야 합니다") } ?: false,
            q?.trim()?.also { text -> SEARCH.problem(text)?.let { invalid("q", it) } },
        )
        return ContentPageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    /** ETag 는 응답의 해시가 아니라 `version` 이다. 편집 요청이 If-Match 로 돌려보낸다. */
    @GetMapping("/api/v1/contents/{contentId}")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable contentId: String): ResponseEntity<ContentResponse> =
        contents.get(session.actor, parseUuid("contentId", contentId)).withEtag()

    /** 바뀐 필드만이 아니라 제목과 장면 전체를 받는다. 다시 보낸 요청은 버전에서 거절되므로 멱등 키를 받지 않는다. */
    @PatchMapping("/api/v1/contents/{contentId}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun edit(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        request: HttpServletRequest,
    ): ResponseEntity<ContentResponse> {
        val content = parseUuid("contentId", contentId)
        val expected = request.expectedVersion()
        contents.requireEditable(session.actor, content)
        val full = { ContentStateConflictException("서버가 받는 큰 요청이 많습니다. 잠시 뒤 다시 보내 주세요") }
        return bodies.receive(request.inputStream, full) { body ->
            contents.edit(session.actor, content, expected, parseRevisionDraft(body), request.traceId).withEtag()
        }
    }

    @GetMapping("/api/v1/contents/{contentId}/revisions/{revisionNo}")
    fun getRevision(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        @PathVariable revisionNo: String,
    ): RevisionResponse {
        val content = parseUuid("contentId", contentId)
        return contents.getRevision(session.actor, content, parseRevisionNo("revisionNo", revisionNo)).toResponse()
    }

    @GetMapping("/api/v1/contents/{contentId}/revisions/{revisionNo}/diff")
    fun diff(
        @AuthenticationPrincipal session: Session,
        @PathVariable contentId: String,
        @PathVariable revisionNo: String,
        @RequestParam(required = false) from: String?,
    ): RevisionDiffResponse {
        val content = parseUuid("contentId", contentId)
        val toNo = parseRevisionNo("revisionNo", revisionNo)
        return contents.diff(session.actor, content, fromNo = parseRevisionNo("from", from), toNo = toNo).toResponse()
    }

    /** +1 이나 01 은 받지 않는다. 한 revision 의 경로는 하나다. */
    private fun parseRevisionNo(name: String, value: String?): Int =
        value?.toIntOrNull()?.takeIf { it >= 1 && "$it" == value } ?: invalid(name, "1 이상의 정수여야 합니다")

    private fun parseState(value: String): ContentState =
        ContentState.entries.find { it.name == value } ?: invalid("state", "모르는 상태입니다")

    private fun Content.withEtag(): ResponseEntity<ContentResponse> =
        ResponseEntity.ok().eTag("\"$version\"").body(toResponse())

    private fun Content.toResponse() = ContentResponse(
        contentId = id,
        channelId = channelId,
        topic = ContentTopicResponse(topicId, topicTitle),
        state = state,
        version = version,
        currentRevision = currentRevision?.toResponse(),
        createdAt = createdAt,
        updatedAt = updatedAt,
        archivedAt = archivedAt,
    )

    private fun RevisionSummary.toResponse() =
        RevisionSummaryResponse(id, revisionNo, title, sceneCount, contentHash, createdAt)

    private fun Revision.toResponse(): RevisionResponse {
        val subject = approvals.subject(channelId, summary)
        return RevisionResponse(
            revisionId = summary.id,
            contentId = contentId,
            revisionNo = summary.revisionNo,
            title = summary.title,
            sceneCount = summary.sceneCount,
            contentHash = summary.contentHash,
            scriptSubjectHash = subject.hash,
            createdAt = summary.createdAt,
            scenes = scenes.map { it.toResponse() },
            source = source?.toResponse(replacedSeq),
            claimLinks = summary.claims?.let { RevisionClaimLinksResponse(it.setNo, it.researchRevision, subject.evidenceApprovalId) },
        )
    }

    private fun RevisionSource.toResponse(replacedSeq: Int?) = RevisionSourceResponse(
        conversationId = conversationId,
        messageId = messageId,
        sceneSeq = replacedSeq,
        template = templateId?.let { SourceTemplateResponse(it, checkNotNull(templateVersion)) },
        provider = provider,
        model = model,
        importedFrom = importedFrom,
    )

    private fun RevisionDiff.toResponse() = RevisionDiffResponse(
        from = from.toResponse(),
        to = to.toResponse(),
        identical = identical,
        titleChanged = titleChanged,
        scenes = scenes.map { it.toResponse() },
    )

    private fun SceneDiff.toResponse() = SceneDiffResponse(seq, change, changedFields, from?.id, to?.id)

    private fun Scene.toResponse() = SceneResponse(
        sceneId = id,
        seq = seq,
        durationMs = content.durationMs,
        narration = content.narration,
        caption = content.caption,
        imagePrompt = content.imagePrompt,
        videoPrompt = content.videoPrompt,
    )
}

private val CURSOR = Regex("([0-9]{1,18})_([0-9a-f-]{36})")

/** 콘텐츠 목록과 제작 기록이 같은 cursor 형식을 쓴다. */
internal fun parseCursor(value: String): ContentPosition {
    val (micros, id) = CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
    return ContentPosition(Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
}

/** DB 시각은 마이크로초까지라 잃는 값이 없다. */
internal fun ContentPosition.toCursor() = "${ChronoUnit.MICROS.between(Instant.EPOCH, createdAt)}_$id"
