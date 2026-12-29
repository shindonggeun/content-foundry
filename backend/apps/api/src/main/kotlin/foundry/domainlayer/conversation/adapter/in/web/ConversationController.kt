package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.conversation.application.service.AnswerService
import foundry.domainlayer.conversation.application.service.ConversationService
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.ConversationPosition
import foundry.domainlayer.conversation.domain.model.ImportedFrom
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseTimeCursor
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.timeCursor
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

class ConversationResponse(
    val conversationId: UUID,
    val channelId: UUID,
    val contentId: UUID?,
    val title: String?,
    val createdBy: UUID,
    val messageCount: Int,
    val createdAt: Instant,
    val lastMessageAt: Instant?,
)

class ConversationPageResponse(val items: List<ConversationResponse>, val nextCursor: String?)

class ConversationDetailResponse(
    val conversation: ConversationResponse,
    val messages: List<MessageResponse>,
    val nextCursor: String?,
)

class MessageResponse(
    val messageId: UUID,
    val seq: Int,
    val role: TextRole,
    val text: String,
    val createdAt: Instant,
    val answer: AnswerResponse?,
    val template: TemplateRefResponse?,
)

class TemplateRefResponse(val templateId: UUID, val version: Int)

class AnswerResponse(
    val state: AnswerState,
    val reason: AnswerReason?,
    val provider: TextProvider?,
    val model: String?,
    val omittedMessages: Int?,
    val stopRequested: Boolean,
    val finishedAt: Instant?,
    val importedFrom: ImportedFrom?,
)

internal fun Message.toResponse() = MessageResponse(
    messageId = id,
    seq = seq,
    role = role,
    text = text,
    createdAt = createdAt,
    answer = answer?.let {
        AnswerResponse(
            it.state, it.reason, it.provider, it.model, it.omittedMessages, it.stopRequested, it.finishedAt,
            it.importedFrom,
        )
    },
    template = template?.let { TemplateRefResponse(it.templateId, it.version) },
)

@RestController
@Profile("api")
class ConversationController(
    private val conversations: ConversationService,
    private val answers: AnswerService,
    private val json: JsonMapper,
) {
    @PostMapping("/api/v1/channels/{channelId}/conversations", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val channel = parseUuid("channelId", channelId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(CONTENT_ID, TITLE)
        return conversations.create(
            session.actor,
            channel,
            body[CONTENT_ID.name]?.let(UUID::fromString),
            body[TITLE.name],
            IdempotentRequest(
                "createConversation", key, requestHash("POST", "/api/v1/channels/$channel/conversations", body),
            ),
            request.traceId,
        ) {
            StoredResponse(
                HttpStatus.CREATED.value(),
                json.writeValueAsString(it.toResponse()),
                location = "/api/v1/conversations/${it.id}",
            )
        }.toResponseEntity()
    }

    @GetMapping("/api/v1/channels/{channelId}/conversations")
    fun list(
        @AuthenticationPrincipal session: Session,
        @PathVariable channelId: String,
        @RequestParam(required = false) contentId: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): ConversationPageResponse {
        val page = conversations.list(
            session.actor,
            parseUuid("channelId", channelId),
            contentId?.let { parseUuid("contentId", it) },
            cursor?.let { parseTimeCursor(it, ::ConversationPosition) },
            parseLimit(limit),
        )
        return ConversationPageResponse(page.items.map { it.toResponse() }, page.next?.let { timeCursor(it.createdAt, it.id) })
    }

    @GetMapping("/api/v1/conversations/{conversationId}")
    fun get(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): ConversationDetailResponse {
        val conversation = parseUuid("conversationId", conversationId)
        val before = cursor?.let { it.takeIf(SEQ::matches)?.toInt() ?: invalid("cursor", CURSOR_PROBLEM) }
        val detail = conversations.get(session.actor, conversation, before, parseLimit(limit))
        return ConversationDetailResponse(
            detail.conversation.toResponse(),
            detail.messages.map { it.toResponse() },
            detail.nextBefore?.toString(),
        )
    }

    /**
     * 요청 스레드에서 끝까지 쓴다. 비동기 응답 타입은 보안 필터가 비동기 디스패치를 인증하지 않아 쓰지 않는다(ADR-033).
     * `produces` 를 적으면 오류 본문도 그 형식이어야 하므로 헤더는 [AnswerEvents] 가 쓴다.
     */
    @PostMapping("/api/v1/conversations/{conversationId}/messages", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun send(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        val body = request.readMessage()
        val hash = requestHash("POST", "/api/v1/conversations/$conversation/messages", body.fields)
        try {
            answers.send(
                session.actor,
                conversation,
                body.input,
                IdempotentRequest("sendMessage", key, hash),
                AnswerEvents(response, json),
            )
        } catch (e: UnprocessableRequestException) {
            throw e.inTemplate()
        }
    }

    /** 요청 본문은 없다. 여러 번 보내도 결과가 같아 멱등 키를 받지 않는다. */
    @PutMapping("/api/v1/conversations/{conversationId}/messages/{messageId}/stop")
    fun stop(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        @PathVariable messageId: String,
    ): MessageResponse {
        val conversation = parseUuid("conversationId", conversationId)
        return conversations.stop(session.actor, conversation, parseUuid("messageId", messageId)).toResponse()
    }

    private fun Conversation.toResponse() = ConversationResponse(
        conversationId = id,
        channelId = channelId,
        contentId = contentId,
        title = title,
        createdBy = createdBy,
        messageCount = messageCount,
        createdAt = createdAt,
        lastMessageAt = lastMessageAt,
    )

    private companion object {
        val CONTENT_ID = TextField("contentId", 36..36, UUID_TEXT, required = false)
        val TITLE = TextField("title", 1..100, ONE_LINE_TEXT, required = false)

        val SEQ = Regex("[1-9][0-9]{0,8}")
        const val CURSOR_PROBLEM = "앞 응답의 nextCursor 여야 합니다"
    }
}
