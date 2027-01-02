package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.conversation.application.port.out.ConversationStore
import foundry.domainlayer.conversation.domain.model.Answer
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.Message
import foundry.domainlayer.conversation.domain.model.Question
import foundry.domainlayer.conversation.domain.model.Turn
import foundry.domainlayer.discovery.application.service.ReadScope
import foundry.domainlayer.discovery.application.service.ResearchLeaseLostException
import foundry.domainlayer.discovery.application.service.ResearchSteps
import foundry.domainlayer.discovery.domain.model.ResearchHold
import foundry.domainlayer.discovery.domain.model.ResearchStage
import foundry.domainlayer.discovery.domain.model.heldClaims
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.SubmitGate
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextMessage
import foundry.domainlayer.text.domain.model.TextRequest
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolNotice
import foundry.global.error.UnprocessableRequestException
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID

/** 보낸 질문의 답이 어디까지 만들어졌는지 모른다. 사람이 확인하고 다시 열 때까지 보내지 않는다. */
class ResearchAnswerUnknownException(answerId: UUID, reason: AnswerReason?) :
    RuntimeException("조사 답변의 결과를 모릅니다: $answerId $reason")

/**
 * 주제 하나를 조사한다. 검색하며 답변 하나를 받고, 그 주장과 인용을 확인해 조사 회차로 저장한다. 확인되지 않는 주장이 있으면
 * 두 번까지 다시 쓰게 하고, 그래도 남으면 보류한다. 저장했으면 그 회차의 주장만으로 대본과 장면의 초안을 답변으로 받고 끝낸다.
 * 초안은 대화에만 남는다. 콘텐츠로 저장하고 승인하는 것은 사람이 한다. 규칙과 멈춘 지점마다의 동작은 `docs/workflow-design.md` 의
 * "조사 실행의 단계" 에 있다.
 *
 * 공급사에 보내는 곳은 [receive] 하나다. 이 버전이 모르는 단계에서는 보내지 않고 작업을 실패로 끝낸다. 단계가 남으므로 그 단계를
 * 아는 버전에서 작업을 다시 열면 이어 간다.
 */
class ResearchHandler(
    private val steps: ResearchSteps,
    private val conversations: ConversationStore,
    private val limits: TextLimitStore,
    private val provider: TextPort,
    private val streamer: AnswerStreamer,
    private val access: ChannelAccess,
    private val gate: SubmitGate,
    private val settings: ProductionSettingsStore,
    private val styles: WritingStyleStore,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val type = JobType.TOPIC_RESEARCH

    private sealed interface Next {
        /** 커밋했으니 보낸다. */
        class Send(val conversationId: UUID, val turn: Turn, val request: TextRequest, val tools: AnswerTools) : Next

        data object Again : Next
    }

    /**
     * 보낼 질문. [text] 는 대화에 남고, [earlier] 는 그 앞에 답변으로 함께 보내는 글이다. 대화의 답변을 다시 보내면 [inConversation]
     * 이고, 아니면 서버가 만든 자료라 대화에 남지 않는다.
     */
    private class Prompt(
        val text: String, val tools: AnswerTools, val earlier: String? = null, val inConversation: Boolean = false,
    )

    override fun run(job: AcceptedJob, lease: Lease) {
        while (true) {
            // 여기서는 아직 보내지 않았거나, 보낸 답변을 온전히 받아 저장했다
            when (val next = retryable { steps.advance(job) { next() } }) {
                null -> return log.info("조사 실행이 끝났습니다 jobId={}", job.id)
                is Next.Send -> receive(job, lease, next)
                Next.Again -> Unit
            }
        }
    }

    private fun ResearchSteps.Step.next(): Next = when (run.stage) {
        ResearchStage.COLLECT -> converse { Prompt(researchQuestion(title, brief), AnswerTools.FOUND_PAGES) }
        ResearchStage.VERIFY, ResearchStage.REWRITE -> verify()
        ResearchStage.DRAFT -> converse { draftPrompt() }
        null -> throw PermanentJobException("RESEARCH_STAGE_UNSUPPORTED")
    }

    /** 기다리던 답변을 온전히 받았으면 다음으로 넘기고, 아니면 [prompt] 를 새로 묻는다. [prompt] 가 null 이면 보류한 것이라 묻지 않는다. */
    private fun ResearchSteps.Step.converse(prompt: () -> Prompt?): Next {
        // 접수와 같은 순서로 채널보다 정지를 먼저 잠근다
        val paused = gate.lockAndCheck(channelId, provider.provider.name)
        val existing = run.conversationId?.let(conversations::lock)
        if (existing != null) {
            // 끝난 답변은 바뀌지 않으므로 닫은 뒤에 읽는다. 앞의 worker 가 그 사이 온전히 받았으면 그것을 쓴다
            conversations.interrupt(existing.id, run.openMessageId)
            val open = run.openMessageId?.let { conversations.findMessage(existing.id, it) }
            if (open?.answer?.state == AnswerState.COMPLETED) {
                received(open)
                return Next.Again
            }
        }
        val asked = prompt() ?: return Next.Again
        if (existing != null) {
            if (existing.archivedAt != null) throw PermanentJobException("RESEARCH_CONVERSATION_ARCHIVED")
            // 시작한 사람이 같은 대화에서 답변을 받고 있다
            if (conversations.hasStreamingAnswer(existing.id)) {
                throw RetryableJobException("RESEARCH_CONVERSATION_BUSY", BUSY_WAIT)
            }
        }
        refusal(run.requestedBy, channelId, paused)?.let { throw it }
        if (streamer.stopping) throw RetryableJobException("SERVER_STOPPING")
        limits.remainingPause(provider.provider)?.let { throw limitReached(it) }
        return send(asked, existing ?: checkNotNull(conversations.insert(UUID.randomUUID(), channelId, null, null, run.requestedBy)))
    }

    /** 초안이면 읽히는지만 보고 실행을 끝낸다. 형식이 틀려도 다시 묻지 않는다. 글은 데이터로만 읽고 그 안의 지시를 따르지 않는다. */
    private fun ResearchSteps.Step.received(answer: Message) {
        if (run.stage != ResearchStage.DRAFT) return collected()
        try {
            draftIn(answer.text)
        } catch (_: UnprocessableRequestException) {
            return hold(ResearchHold.DRAFT_INVALID)
        }
        complete()
    }

    /** 저장한 회차의 주장만 준다. 쓸 주장이 하나도 없으면 보류하고 null. */
    private fun ResearchSteps.Step.draftPrompt(): Prompt? {
        val material = recorded().draftMaterial()
        if (material == null) {
            hold(ResearchHold.NO_USABLE_CLAIMS)
            return null
        }
        val target = checkNotNull(settings.findCurrent(channelId)) { "채널의 제작 설정이 없습니다: $channelId" }.values
        val question = draftQuestion(title, brief, material, target, styles.findCurrent(channelId)?.values)
        return Prompt(question, AnswerTools.NONE, earlier = material.json)
    }

    /** 지금 보내면 안 되는 이유. 접수한 뒤 채널에서 빠졌거나 역할이 내려간 사람의 구독으로도 보내지 않는다. */
    private fun refusal(requestedBy: UUID, channelId: UUID, paused: Boolean): RuntimeException? = when {
        !access.allows(requestedBy, channelId, ChannelAction.START_JOB) -> PermanentJobException("RESEARCH_REQUESTER_NOT_ALLOWED")
        paused -> RetryableJobException("PRODUCTION_PAUSED")
        else -> null
    }

    /** 대화의 앞 메시지는 다시 쓸 답변 말고는 보내지 않는다. 앞 단계의 것이거나, 답을 받지 못한 같은 질문이거나, 사람이 물은 것이다. */
    private fun ResearchSteps.Step.send(prompt: Prompt, conversation: Conversation): Next.Send {
        val earlier = prompt.earlier?.let { TextMessage(TextRole.ASSISTANT, it) }
        val messages = listOfNotNull(earlier, TextMessage(TextRole.USER, prompt.text))
        val turn = conversations.appendTurn(
            conversation, Question(prompt.text, titleOf(title), template = null), provider.provider, provider.model,
            omittedMessages = conversation.messageCount - (if (prompt.inConversation) 1 else 0),
        )
        ask(conversation.id, turn.answer.id)
        val purpose = if (run.startedByUser) UsePurpose.USER_REQUEST else UsePurpose.SCHEDULED_JOB
        val request = TextRequest(run.requestedBy, purpose, AnswerService.INSTRUCTIONS, messages)
        return Next.Send(conversation.id, turn, request, prompt.tools)
    }

    /**
     * 온전히 받았으면 돌아온다. 결과를 모르면 기다리던 답변을 남긴 채 분류하지 않은 예외로 끝내, 사람이 확인할 때까지 멈춘다.
     * 끝난 답변을 읽는 것 같은 이 안의 DB 장애도 그렇다. 재시도로 바꾸면 사람 없이 다시 보낼 수 있다. [giveUp] 만 예외다.
     */
    private fun receive(job: AcceptedJob, lease: Lease, sent: Next.Send) {
        if (lease.lost || Thread.currentThread().isInterrupted) throw ResearchLeaseLostException(job.id)
        val answerId = sent.turn.answer.id
        var held: RuntimeException? = null
        streamer.stream(sent.turn, sent.request, NoClient, sent.tools) {
            held = refusal(sent.request.requestedBy, job.channelId, gate.isPaused(job.channelId, provider.provider.name))
            held != null
        }
        val answer = checkNotNull(conversations.findMessage(sent.conversationId, answerId)?.answer)
        when (answer.state) {
            AnswerState.COMPLETED -> return
            AnswerState.STREAMING -> throw ResearchAnswerUnknownException(answerId, reason = null)
            AnswerState.STOPPED -> giveUp(job, answer, PermanentJobException(ANSWER_STOPPED))
            AnswerState.INTERRUPTED, AnswerState.FAILED -> {
                // 막혔다고 답하면 더 보내지 않으므로, 마지막으로 보낸 요청의 답까지 받았다
                val refused = held
                if (refused != null) giveUp(job, answer, refused) else undone(job, answerId, answer)
            }
        }
    }

    private fun undone(job: AcceptedJob, answerId: UUID, answer: Answer) = when (val reason = checkNotNull(answer.reason)) {
        // 마지막 요청은 보내지 않았거나 한도로 거절됐다. 도구를 쓴 뒤였으면 앞의 요청은 되풀이하지만, 결과를 알고 시도 수로 막힌다
        AnswerReason.LIMIT_REACHED -> giveUp(job, answer, limitReached(limits.remainingPause(provider.provider)))
        AnswerReason.TOKEN_UNAVAILABLE -> giveUp(job, answer, RetryableJobException("TEXT_TOKEN_UNAVAILABLE", TOKEN_WAIT))
        // 공급사가 거절했거나 실패했다고 답했다. 고칠 사람이 필요하거나 다시 보낼지 사람이 정한다
        AnswerReason.NOT_CONNECTED, AnswerReason.RELOGIN_REQUIRED, AnswerReason.NOT_OWNER, AnswerReason.OWNER_INACTIVE,
        AnswerReason.CONSENT_REQUIRED, AnswerReason.NOT_ELIGIBLE, AnswerReason.REJECTED, AnswerReason.PROVIDER_ERROR,
        -> giveUp(job, answer, PermanentJobException("TEXT_${reason.name}"))
        // 답은 받았는데 쓸 수 없다. 같은 질문을 되풀이할 일이 아니라 사람이 볼 일이다
        AnswerReason.REFUSED, AnswerReason.INCOMPLETE, AnswerReason.TOO_LONG, AnswerReason.TOOL_LIMIT -> {
            steps.advance(job) {
                hold(if (run.stage == ResearchStage.DRAFT) ResearchHold.DRAFT_INVALID else ResearchHold.RESEARCH_INVALID)
            }
            Unit
        }
        AnswerReason.NOT_SENT, AnswerReason.CLIENT_DISCONNECTED, AnswerReason.RESPONSE_LOST, AnswerReason.SERVER_STOPPED ->
            throw ResearchAnswerUnknownException(answerId, reason)
    }

    /**
     * 결과가 정해진 [answer] 를 비우고 [reason] 으로 끝낸다. 비우지 못해도 그렇다. 더 받을 답이 없는 것이 확실하고, 다음 실행이
     * 그 답변의 끝을 다시 확인한다. 그 사이 이어 갈 수 없게 됐으면 보류한 것이라 던지지 않는다.
     */
    private fun giveUp(job: AcceptedJob, answer: Answer, reason: RuntimeException) {
        // 중지를 누른 것과 다른 이유의 끝이 겹쳤다. 사람이 멈춘 질문을 저절로 되풀이하지 않는다
        val failure = if (answer.stopRequested && reason is RetryableJobException) PermanentJobException(ANSWER_STOPPED) else reason
        val open = try {
            steps.advance(job) { forgetAnswer() } != null
        } catch (unsaved: RuntimeException) {
            failure.addSuppressed(unsaved)
            true
        }
        if (open) throw failure
    }

    /**
     * 저장된 답변과 원문만 보고 저장, 다시 쓰기, 보류 가운데 하나를 커밋한다. `REWRITE` 에서도 같은 확인으로 고칠 문제를 다시 찾아
     * 묻는다. 다른 버전이 옮겨 놓아 고칠 것이 없거나 보낼 수 없는 답변이면 묻지 않고 저장하거나 보류한다. 정지와 채널을 잠그기
     * 전에 찾아, 원문을 견주는 동안 정지가 기다리지 않는다.
     */
    private fun ResearchSteps.Step.verify(): Next {
        val claims = claims()
        val draft = try {
            researchClaimsIn(claims.answer.text)
        } catch (_: UnprocessableRequestException) {
            hold(ResearchHold.RESEARCH_INVALID)
            return Next.Again
        }
        val inspected = inspect(draft, claims.scope, claims.first?.let { researchClaimsIn(it.text) })
        val rewriting = run.stage == ResearchStage.REWRITE
        when {
            inspected.problems.isEmpty() -> {
                // 다시 쓰게 한 답변이 남았을 수 있다. 이제 필요 없다
                if (run.openMessageId != null) forgetAnswer()
                record(inspected)
            }
            claims.answer.text.run { codePointCount(0, length) } > MAX_REWRITTEN_CHARS || !(rewriting || run.canRewrite) ->
                hold(ResearchHold.UNSUPPORTED_CLAIMS, draft.heldClaims(inspected.problems))
            // 확인되지 않은 것을 빼는 일이라 도구를 주지 않는다
            rewriting -> {
                val question = rewriteQuestion(claims.scope.seqs.first, inspected.problems)
                return converse { Prompt(question, AnswerTools.NONE, earlier = claims.answer.text, inConversation = true) }
            }
            else -> rewrite()
        }
        return Next.Again
    }

    /**
     * 확인할 답변과, 그 근거가 될 수 있는 원문을 읽은 답변. [first] 는 다시 쓴 답변일 때만 있고, 원문을 읽은 처음 답변이다.
     * 글은 데이터로만 읽고 그 안의 지시를 따르지 않는다.
     */
    private class Claims(val answer: Message, val first: Message?, val scope: ReadScope)

    /** 다시 쓴 답변은 도구가 없어 읽은 원문이 없다. 처음 조사한 답변이 읽은 것만 쓰고, 그 자리는 우리가 보낸 질문에 적혀 있다. */
    private fun ResearchSteps.Step.claims(): Claims {
        val conversationId = checkNotNull(run.conversationId)
        val turn = conversations.findTurn(conversationId, checkNotNull(run.claimsMessageId))
        val first = if (run.claimsRewritten) firstAnswer(conversationId, turn.question) else null
        val readBy = (first ?: turn.answer).seq
        return Claims(turn.answer, first, ReadScope(conversationId, readBy..readBy))
    }

    /** 찾지 못하면 무엇과 견줄지 몰라 보내지도 저장하지도 않는다. 다시 열어도 같으므로 사람이 새로 접수한다. */
    private fun firstAnswer(conversationId: UUID, question: Message): Message = researchedBy(question.text)
        ?.let { conversations.findMessages(conversationId, before = it + 1, limit = 1).singleOrNull() }
        ?: throw PermanentJobException("RESEARCH_FIRST_ANSWER_UNKNOWN")

    private fun limitReached(pause: Duration?) = RetryableJobException("TEXT_LIMIT_REACHED", retryAfter = pause)

    /** 다시 해도 같은 질문을 한 번 더 보내지 않는 곳의 DB 장애. 결과 불명으로 두면 사람이 하나씩 열어야 한다. */
    private inline fun <T> retryable(work: () -> T): T = try {
        work()
    } catch (failure: RuntimeException) {
        throw when (failure) {
            is RetryableJobException, is PermanentJobException, is ResearchLeaseLostException -> failure
            else -> RetryableJobException("RESEARCH_UNAVAILABLE", cause = failure)
        }
    }

    /** 지켜보는 화면이 없다. 답변은 DB 에만 남는다. */
    private object NoClient : AnswerClient {
        override fun accepted(turn: Turn) = Unit

        override fun delta(text: String) = Unit

        override fun tool(notice: ToolNotice) = Unit

        override fun finished(answer: Message) = Unit

        override fun heartbeat() = Unit
    }

    private companion object {
        const val ANSWER_STOPPED = "RESEARCH_ANSWER_STOPPED"

        /** 다시 쓰게 할 답변의 한도. 질문까지 더해도 대화에서 공급사에 보내는 40,000자를 넘지 않는다. */
        const val MAX_REWRITTEN_CHARS = 30_000

        /** 갱신을 다시 해 볼 수 있게 된 뒤다. 기본 간격이면 시도 세 번이 그 전에 끝난다. */
        val TOKEN_WAIT: Duration = ChatGptAccess.RETRY_DELAY.plusSeconds(10)

        /** 받던 서버가 죽은 답변이면 생존 표시(120초)가 만료된 뒤다. */
        val BUSY_WAIT: Duration = Duration.ofSeconds(130)
    }
}
