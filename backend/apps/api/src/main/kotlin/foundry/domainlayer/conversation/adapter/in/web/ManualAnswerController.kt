package foundry.domainlayer.conversation.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.conversation.application.service.AnswerFormat
import foundry.domainlayer.conversation.application.service.ManualAnswerService
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.ImportedFrom
import foundry.domainlayer.conversation.domain.model.importedProblem
import foundry.domainlayer.conversation.domain.model.normalizeImported
import foundry.domainlayer.prompt.application.service.MAX_PROMPT_CHARS
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.requestHash
import foundry.global.validation.MULTI_LINE_TEXT_WITH_TABS
import foundry.global.web.CheckedTextField
import foundry.global.web.LargeBodies
import foundry.global.web.TextField
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseTextFields
import foundry.global.web.parseUuid
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

private val IMPORTED_FROM = TextField("importedFrom", 1..32, Regex(ImportedFrom.entries.joinToString("|")))
private val QUESTION = TextField("question", 1..MAX_PROMPT_CHARS, MULTI_LINE_TEXT_WITH_TABS)
private val ANSWER = CheckedTextField("answer") { importedProblem(normalizeImported(it)) }
private val FORMAT = TextField("format", 1..32, Regex(AnswerFormat.entries.joinToString("|")), required = false)

class PromptExportResponse(val text: String, val question: String?, val omittedMessages: Int, val outputRule: String)

class ImportedTurnResponse(val userMessage: MessageResponse, val answer: MessageResponse)

@RestController
@Profile("api")
class ManualAnswerController(private val answers: ManualAnswerService, private val bodies: LargeBodies) {
    @GetMapping("/api/v1/conversations/{conversationId}/prompt-export")
    fun export(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        @RequestParam(required = false) format: String?,
    ): PromptExportResponse {
        val conversation = parseUuid("conversationId", conversationId)
        val exported = answers.export(session.actor, conversation, format?.let(::parseFormat) ?: AnswerFormat.TEXT)
        return PromptExportResponse(exported.text, exported.question, exported.omittedMessages, exported.outputRule)
    }

    @PostMapping("/api/v1/conversations/{conversationId}/imports", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.CREATED)
    fun importAnswer(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        request: HttpServletRequest,
    ): ImportedTurnResponse {
        val conversation = parseUuid("conversationId", conversationId)
        val key = request.idempotencyKey()
        answers.findImportable(session.actor, conversation)
        val full = { AnswerInProgressException("서버가 받는 큰 요청이 많습니다. 잠시 뒤 다시 보내 주세요") }
        return bodies.receive(request.inputStream, full) {
            val body = parseTextFields(it, IMPORTED_FROM, QUESTION, ANSWER, FORMAT)
            // 해시에는 다른 요청처럼 받은 값 그대로 넣는다. 줄바꿈만 달라도 다른 요청이다
            val hash = requestHash("POST", "/api/v1/conversations/$conversation/imports", body)
            val turn = answers.importAnswer(
                session.actor,
                conversation,
                ImportedFrom.valueOf(body.getValue(IMPORTED_FROM.name)),
                body.getValue(QUESTION.name),
                body.getValue(ANSWER.name),
                body[FORMAT.name]?.let(AnswerFormat::valueOf) ?: AnswerFormat.TEXT,
                IdempotentRequest("importAnswer", key, hash),
                request.traceId,
            )
            ImportedTurnResponse(turn.question.toResponse(), turn.answer.toResponse())
        }
    }

    private fun parseFormat(value: String): AnswerFormat =
        AnswerFormat.entries.find { it.name == value } ?: invalid("format", "모르는 형식입니다")
}
