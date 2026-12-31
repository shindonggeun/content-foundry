package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.Conversation
import foundry.domainlayer.conversation.domain.model.MessageInput
import foundry.domainlayer.conversation.domain.model.ProviderPausedException
import foundry.domainlayer.prompt.domain.model.PromptInput
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotencyStore
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.MemoryConversationStore
import foundry.support.MemoryPrompts
import foundry.support.RecordingAnswerClient
import foundry.support.ScriptedText
import foundry.support.testStyle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit.SECONDS

/** 접수의 순서, 재전송, 동시 한도. 잠금과 롤백은 ConversationPostgresTest 가 본다. */
class AnswerServiceTest {
    private val store = MemoryConversationStore()
    private val text = ScriptedText()
    private val creator = actor()
    private val conversation = store.add(creator.userId)

    @Test
    fun `new message calls the provider once with its context`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        send(text = "첫 질문")
        send(text = "둘째 질문")

        val request = text.requests.last()
        assertEquals(2, text.requests.size)
        assertEquals(creator.userId, request.requestedBy)
        assertEquals(UsePurpose.USER_REQUEST, request.purpose)
        assertTrue(request.instructions.isNotBlank())
        assertEquals(listOf("첫 질문", "답", "둘째 질문"), request.messages.map { it.text })
        assertEquals(0, store.lastAnswer.answer?.omittedMessages)
    }

    @Test
    fun `messages that are not sent are counted`() {
        text.opening = listOf(TextEvent.Failed(TextFailure.PROVIDER_ERROR))
        send(text = "실패한 질문")
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        repeat(20) { send(text = "질문 $it") }

        send(text = "새 질문")
        assertEquals(41, text.requests.last().messages.size)
        assertEquals(2, store.lastAnswer.answer?.omittedMessages)
    }

    @Test
    fun `replay of a finished answer sends the stored result without a call`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        send(key = "key-00000001")
        val replay = send(key = "key-00000001")
        assertEquals(listOf("accepted COMPLETED", "finished COMPLETED"), replay.events)
        assertEquals(1, text.requests.size)
        assertEquals(2, store.messagesOf(conversation.id).size)
    }

    @Test
    fun `replay of a running answer sends only its state`() {
        val first = sendAsync(key = "key-00000001")
        val call = text.awaitCall()
        assertEquals(listOf("accepted STREAMING"), send(key = "key-00000001").events)

        call.emit(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("finished COMPLETED", first.get(10, SECONDS).events.last())
        assertEquals(1, text.requests.size)
    }

    @Test
    fun `replay to a client that left ends quietly`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        send(key = "key-00000001")
        val gone = RecordingAnswerClient().apply { disconnectAt = "accepted" }
        send(key = "key-00000001", client = gone)
        assertEquals(1, text.requests.size)
    }

    @Test
    fun `second message waits for the running answer`() {
        val first = sendAsync()
        val call = text.awaitCall()
        val refused = assertThrows(AnswerInProgressException::class.java) { send(key = "key-00000002") }
        assertEquals("앞 답변이 아직 끝나지 않았습니다", refused.message)
        assertEquals(2, store.messagesOf(conversation.id).size)

        call.emit(TextEvent.Completed)
        first.get(10, SECONDS)
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        send(key = "key-00000002")
        assertEquals(AnswerState.COMPLETED, store.lastAnswer.answer?.state)
    }

    /** 자리가 없어도 끊긴 요청의 결과는 확인할 수 있어야 한다. */
    @Test
    fun `ninth answer is refused but replays and other refusals are not`() {
        val conversations = List(9) { store.add(creator.userId) }
        val keys = List(9) { "key-0000000$it" }
        val running = List(8) { sendAsync(conversations[it], keys[it]) }
        val calls = List(8) { text.awaitCall() }

        val refused = assertThrows(AnswerInProgressException::class.java) { send(conversations[8], keys[8]) }
        assertTrue("서버에서 만드는 답변이 많습니다" in refused.message, refused.message)
        assertEquals(0, store.messagesOf(conversations[8].id).size)
        assertEquals(listOf("accepted STREAMING"), send(conversations[0], keys[0]).events)
        assertThrows(ActionNotAllowedException::class.java) { send(conversations[8], keys[8], actor = actor()) }

        calls.forEach { it.emit(TextEvent.Delta("답"), TextEvent.Completed) }
        running.forEach { it.get(10, SECONDS) }
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("finished COMPLETED", send(conversations[8], keys[8]).events.last(), "같은 키를 다시 쓸 수 있다")
        assertEquals(9, text.requests.size)
    }

    @Test
    fun `failed commits give their place back and never call the provider`() {
        onCommit = { error("커밋 실패") }
        repeat(9) { assertThrows(IllegalStateException::class.java) { send(store.add(creator.userId), "key-0000000$it") } }
        assertEquals(0, text.requests.size)

        onCommit = {}
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("finished COMPLETED", send(key = "key-after-failures").events.last())
    }

    @Test
    fun `paused provider refuses new messages but not replays`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        send(key = "key-00000001")
        paused = Duration.ofMinutes(5)
        val refused = assertThrows(ProviderPausedException::class.java) { send(key = "key-00000002") }
        assertEquals(Duration.ofMinutes(5), refused.retryAfter)
        assertEquals("finished COMPLETED", send(key = "key-00000001").events.last())
        assertEquals(2, store.messagesOf(conversation.id).size)
        assertEquals(1, text.requests.size)

        paused = null
        assertEquals("finished COMPLETED", send(key = "key-00000002").events.last())
    }

    @Test
    fun `only the creator who may edit can send`() {
        assertThrows(ActionNotAllowedException::class.java) { send(actor = actor()) }
        role = ChannelRole.VIEWER
        assertThrows(ActionNotAllowedException::class.java) { send() }
        assertEquals(0, store.messagesOf(conversation.id).size)
    }

    @Test
    fun `template is filled, sent and recorded with its version`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        val template = prompts.add(conversation.channelId, "{{주제}}를 {{채널_말투}}로")
        send(template, mapOf("주제" to "우주"))
        send(text = "이어서")

        val (question, _, next) = store.messagesOf(conversation.id)
        assertEquals("우주를 친근한 존댓말로", question.text)
        assertEquals(template.summary.id to 1, question.template?.templateId to question.template?.version)
        assertNull(next.template)
        assertEquals(listOf(question.text, "답", "이어서"), text.requests.last().messages.map { it.text })
    }

    /** 자리는 8개다. 거절이 자리를 쓰면 아홉 번째부터 보낼 수 없다. */
    @Test
    fun `variables that cannot be filled never reach the provider`() {
        val template = prompts.add(conversation.channelId, "{{주제}}")
        repeat(9) {
            assertThrows(UnprocessableRequestException::class.java) { send(template, mapOf("제목" to "달"), "key-00000001") }
        }
        assertThrows(VersionConflictException::class.java) {
            send(template, mapOf("주제" to "달"), "key-00000001", textHash = "0".repeat(64))
        }
        assertEquals(0, text.requests.size)
        assertEquals(0, store.messagesOf(conversation.id).size)

        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        val sent = send(template, mapOf("주제" to "달"), "key-00000001")
        assertEquals("finished COMPLETED", sent.events.last(), "고쳐서 같은 키로 다시 보낼 수 있다")
    }

    @Test
    fun `replay does not fill the template again`() {
        text.opening = listOf(TextEvent.Delta("답"), TextEvent.Completed)
        val template = prompts.add(conversation.channelId, "{{채널_말투}}")
        send(template, emptyMap(), "key-00000001")
        prompts.style = testStyle.copy(tone = "다른 말투")
        prompts.remove(template)
        assertEquals("finished COMPLETED", send(template, emptyMap(), "key-00000001").events.last())
        assertEquals(1, text.requests.size)
    }

    private var role = ChannelRole.EDITOR
    private var paused: Duration? = null
    private var onCommit: () -> Unit = {}
    private val idempotency = MemoryIdempotency()
    private val prompts = MemoryPrompts()

    private val limits = object : TextLimitStore {
        override fun remainingPause(provider: TextProvider) = paused
        override fun pause(provider: TextProvider, kind: LimitKind, duration: Duration) = Unit
    }

    /** 실패하면 멱등 기록만 되돌린다. */
    private val transactions = object : TransactionOperations {
        override fun <T> execute(action: TransactionCallback<T>): T = try {
            action.doInTransaction(SimpleTransactionStatus()).also { onCommit() }
        } catch (e: Throwable) {
            idempotency.rollback()
            throw e
        }
    }

    private val channels = object : ChannelStore {
        override fun roleOf(channelId: UUID, userId: UUID) = role
        override fun insert(id: UUID, channel: NewChannel): Channel = error("쓰지 않는다")
        override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) = error("쓰지 않는다")
        override fun findByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> = error("쓰지 않는다")
    }

    private val service = AnswerService(
        ChannelAccess(channels), IdempotentRequests(idempotency), transactions, store, prompts.composer, limits, text,
        AnswerStreamer(store, limits, text),
    )

    private fun actor() = Actor(UUID.randomUUID(), "someone", admin = false)

    private fun send(
        conversation: Conversation = this.conversation,
        key: String = "key-${UUID.randomUUID()}",
        text: String = "질문",
        actor: Actor = creator,
        client: RecordingAnswerClient = RecordingAnswerClient(),
    ): RecordingAnswerClient {
        send(actor, conversation, key, MessageInput.Text(text), client)
        return client
    }

    private fun send(
        template: PromptTemplate,
        variables: Map<String, String>,
        key: String = "key-${UUID.randomUUID()}",
        textHash: String? = null,
    ) = RecordingAnswerClient().also {
        val input = PromptInput(template.summary.id, template.summary.version, variables, textHash)
        send(creator, conversation, key, MessageInput.Template(input), it)
    }

    private fun send(
        actor: Actor,
        conversation: Conversation,
        key: String,
        input: MessageInput,
        client: RecordingAnswerClient,
    ) = service.send(actor, conversation.id, input, IdempotentRequest("sendMessage", key, "hash"), client)

    /** 공용 풀에서 기다리지 않는다. 답변이 끝나지 않으면 그 풀을 쓰는 HttpClient 의 테스트까지 멈춘다. */
    private fun sendAsync(conversation: Conversation = this.conversation, key: String = "key-${UUID.randomUUID()}") =
        CompletableFuture.supplyAsync({ send(conversation, key) }, Thread::startVirtualThread)

    private class MemoryIdempotency : IdempotencyStore {
        private val ids = ConcurrentHashMap<String, UUID>()
        private val responses = ConcurrentHashMap<UUID, StoredResponse>()

        override fun claim(id: UUID, scope: RequestScope, request: IdempotentRequest) = ids.putIfAbsent(request.key, id) == null

        override fun find(scope: RequestScope, request: IdempotentRequest) =
            StoredRequest(request.hash, responses.getValue(ids.getValue(request.key)))

        override fun saveResponse(id: UUID, response: StoredResponse) {
            responses[id] = response
        }

        fun rollback() {
            ids.values.removeIf { it !in responses.keys }
        }
    }
}
