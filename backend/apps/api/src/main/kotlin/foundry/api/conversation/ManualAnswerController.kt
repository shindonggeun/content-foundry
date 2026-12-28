package foundry.api.conversation

import foundry.api.CheckedTextField
import foundry.api.TextField
import foundry.api.idempotencyKey
import foundry.api.invalid
import foundry.api.parseTextFields
import foundry.api.parseUuid
import foundry.api.readBody
import foundry.api.traceId
import foundry.application.MULTI_LINE_TEXT_WITH_TABS
import foundry.application.asset.DeadlineInputStream
import foundry.application.auth.Session
import foundry.application.conversation.AnswerFormat
import foundry.application.conversation.AnswerInProgressException
import foundry.application.conversation.ImportedFrom
import foundry.application.conversation.ManualAnswerService
import foundry.application.conversation.importedProblem
import foundry.application.conversation.normalizeImported
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.requestHash
import foundry.application.prompt.MAX_PROMPT_CHARS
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
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.Semaphore

/** 답변 100,000자는 UTF-8 로 최대 400KB 이고, 한글을 모두 유니코드 이스케이프로 적어도 들어간다. */
private const val MAX_IMPORT_BYTES = 1024 * 1024

/** 본문과 글을 메모리에 들고 있어, 요청 스레드가 모두 함께 읽으면 heap 이 모자라 서버가 꺼질 수 있다. */
private const val MAX_CONCURRENT_IMPORTS = 4
private val READ_TIME = Duration.ofSeconds(60)

private val IMPORTED_FROM = TextField("importedFrom", 1..32, Regex(ImportedFrom.entries.joinToString("|")))
private val QUESTION = TextField("question", 1..MAX_PROMPT_CHARS, MULTI_LINE_TEXT_WITH_TABS)
private val ANSWER = CheckedTextField("answer") { importedProblem(normalizeImported(it)) }
private val FORMAT = TextField("format", 1..4, Regex(AnswerFormat.entries.joinToString("|")), required = false)

class PromptExportResponse(val text: String, val question: String?, val omittedMessages: Int)

class ImportedTurnResponse(val userMessage: MessageResponse, val answer: MessageResponse)

@RestController
@Profile("api")
class ManualAnswerController(private val answers: ManualAnswerService) {
    private val slots = Semaphore(MAX_CONCURRENT_IMPORTS)

    @GetMapping("/api/v1/conversations/{conversationId}/prompt-export")
    fun export(
        @AuthenticationPrincipal session: Session,
        @PathVariable conversationId: String,
        @RequestParam(required = false) format: String?,
    ): PromptExportResponse {
        val conversation = parseUuid("conversationId", conversationId)
        val exported = answers.export(session.actor, conversation, format?.let(::parseFormat) ?: AnswerFormat.TEXT)
        return PromptExportResponse(exported.text, exported.question, exported.omittedMessages)
    }

    /**
     * 본문을 읽기 전에 자리를 잡는다. 읽은 뒤에 막으면 이미 메모리를 쓴 뒤다.
     * 가져올 수 없는 사용자가 자리를 모두 차지하지 못하게 권한은 자리보다 먼저 본다.
     */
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
        if (!slots.tryAcquire()) {
            throw AnswerInProgressException("서버에서 가져오는 답변이 많습니다. 잠시 뒤 다시 보내 주세요")
        }
        try {
            val body = readImport(request.inputStream, READ_TIME)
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
            return ImportedTurnResponse(turn.question.toResponse(), turn.answer.toResponse())
        } finally {
            slots.release()
        }
    }

    private fun parseFormat(value: String): AnswerFormat =
        AnswerFormat.entries.find { it.name == value } ?: invalid("format", "TEXT 나 JSON 이어야 합니다")
}

/**
 * 본문을 [limit] 안에 읽는다. 자리를 잡은 채 읽으므로, 조금씩 보내는 요청이 자리를 계속 차지하지 못하게 끊는다.
 * 넘거나 도중에 끊긴 것은 서버 오류가 아니라 틀린 요청으로 답한다.
 */
internal fun readImport(source: InputStream, limit: Duration): Map<String, String> {
    val body = try {
        readBody(DeadlineInputStream(source, limit), MAX_IMPORT_BYTES)
    } catch (_: IOException) {
        invalid("", "본문이 제한 시간 안에 모두 오지 않았습니다")
    }
    return parseTextFields(body, IMPORTED_FROM, QUESTION, ANSWER, FORMAT)
}
