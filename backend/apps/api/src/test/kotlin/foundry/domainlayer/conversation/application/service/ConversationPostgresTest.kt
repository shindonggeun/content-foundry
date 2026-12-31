package foundry.domainlayer.conversation.application.service

import com.zaxxer.hikari.HikariDataSource
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.text.application.port.out.TextLimitStore
import foundry.domainlayer.text.domain.model.LimitKind
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextLimit
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.global.idempotency.requestHash
import foundry.global.role.StreamShutdown
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ScriptedText
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.createConversation
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.openAnswer
import foundry.support.randomKey
import foundry.support.readEvents
import foundry.support.request
import foundry.support.sendMessage
import foundry.support.stopAnswer
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** GPT 대화의 저장, 스트림, 재전송과 끝나는 길. 공급사는 [ScriptedText] 다. */
@PostgresApiTest
@Import(ConversationPostgresTest.ScriptedProvider::class)
@ExtendWith(OutputCaptureExtension::class)
class ConversationPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val pool: HikariDataSource,
    private val limits: TextLimitStore,
    private val shutdown: StreamShutdown,
    private val text: ScriptedText,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class ScriptedProvider {
        @Bean
        @Primary
        fun scriptedText() = ScriptedText()
    }

    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var conversation: UUID
    private val key = randomKey()

    @BeforeEach
    fun openConversation() {
        jdbc.sql("DELETE FROM text_provider_pauses").update()
        text.reset(TextEvent.Delta("답"), TextEvent.Completed)
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        conversation = newConversation(port, session, channel)
    }

    @Test
    fun `conversation about a content is created, answered and read back`() {
        val content = newContent(port, session, newTopic(port, session, channel))
        val response = createConversation(port, session, channel, key, contentId = content)
        assertEquals(201, response.statusCode(), response.body())
        val created = response.json("Conversation")
        val id = UUID.fromString(created["conversationId"].asString())
        assertEquals("/api/v1/conversations/$id", response.headers().firstValue("Location").orElseThrow())
        assertEquals("$content", created["contentId"].asString())
        assertTrue(created["title"].isNull && created["lastMessageAt"].isNull)
        assertEquals(1, jdbc.count("audit_log WHERE action = 'CONVERSATION_CREATED' AND entity_id = ?", id))
        assertEquals(response.body(), createConversation(port, session, channel, key, contentId = content).body())

        text.reset(TextEvent.Delta("첫 답\n"), TextEvent.Delta("변"), TextEvent.Completed)
        val sent = sendMessage(port, session, id, text = "첫 질문\n둘째 줄\t탭")
        assertEquals(200, sent.statusCode(), sent.body())
        assertEquals("text/event-stream;charset=UTF-8", sent.headers().firstValue("Content-Type").orElseThrow())
        assertEquals("private, no-store, no-transform", sent.headers().firstValue("Cache-Control").orElseThrow())
        val events = readEvents(sent.body())
        assertEquals(listOf("accepted", "delta", "delta", "finished"), events.map { it.first })
        val accepted = events.first().second!!.valid("AnswerAcceptedEvent")
        assertEquals("STREAMING", accepted.at("/answer/answer/state").asString())
        val finished = events.last().second!!.valid("AnswerFinishedEvent")["message"]
        assertEquals("첫 답\n변", finished["text"].asString())
        assertEquals(listOf("COMPLETED", "FAKE", "scripted-text-1"), finished["answer"].strings("state", "provider", "model"))

        val detail = detail(id)
        assertEquals("첫 질문", detail.at("/conversation/title").asString())
        assertEquals(2, detail.at("/conversation/messageCount").asInt())
        assertEquals(listOf(accepted["userMessage"], finished), detail["messages"].values().toList())
        assertEquals("첫 질문\n둘째 줄\t탭", detail.at("/messages/0/text").asString())

        sendMessage(port, session, id, text = "다음 질문")
        assertEquals(listOf("첫 질문\n둘째 줄\t탭", "첫 답\n변", "다음 질문"), text.requests.last().messages.map { it.text })
        assertEquals("첫 질문", detail(id).at("/conversation/title").asString())
    }

    @Test
    fun `given title is kept`() {
        val created = createConversation(port, session, channel, title = "내 제목").json("Conversation")
        val id = UUID.fromString(created["conversationId"].asString())
        sendMessage(port, session, id)
        assertEquals("내 제목", detail(id).at("/conversation/title").asString())
    }

    @Test
    fun `changing a title preserves existing conversation history`() {
        sendMessage(port, session, conversation, text = "첫 질문")
        val before = detail(conversation)
        val title = "다시 정한 제목"
        val response = rename(title)
        assertEquals(200, response.statusCode(), response.body())
        val renamed = response.json("Conversation")
        assertEquals(title, renamed["title"].asString())
        val original = before["conversation"].properties().associate { it.key to it.value }
        assertEquals(original + ("title" to renamed["title"]), renamed.properties().associate { it.key to it.value })
        val after = detail(conversation)
        assertEquals(renamed, after["conversation"])
        assertEquals(before["messages"], after["messages"])
        sendMessage(port, session, conversation, text = "다음 질문")
        assertEquals(title, detail(conversation).at("/conversation/title").asString())
    }

    @Test
    fun `title and list filters are validated`() {
        val invalidBodies = listOf("{}", """{"title":null}""", """{"title":1}""") +
            listOf("", " ", "첫째\n둘째", "a".repeat(101)).map(::titleBody)
        invalidBodies.forEach { body ->
            val response = request(port, "PATCH", "/api/v1/conversations/$conversation", *session.headers, body = body)
            assertError(400, "VALIDATION_FAILED", response, "/title")
        }
        assertTrue(detail(conversation).at("/conversation/title").isNull)
        val maximum = "가".repeat(100)
        assertEquals(maximum, rename(maximum).json("Conversation")["title"].asString())

        val list = "/api/v1/channels/$channel/conversations"
        assertError(400, "VALIDATION_FAILED", get("$list?archived=yes"), "archived")
        listOf("", "%20", "a".repeat(201)).forEach { q ->
            assertError(400, "VALIDATION_FAILED", get("$list?q=$q"), "q")
        }
        assertTrue(get("$list?q=${"a".repeat(200)}").json("ConversationPage")["items"].isEmpty)
    }

    @Test
    fun `listing combines archive, literal title search, and content filters`() {
        val content = newContent(port, session, newTopic(port, session, channel))
        val titled = createConversation(port, session, channel, contentId = content, title = "앞 AbC%_\\x 뒤")
            .json("Conversation")
        val id = UUID.fromString(titled["conversationId"].asString())
        val other = createConversation(port, session, channel, title = "앞 abcXYZx 뒤").json("Conversation")
        val otherId = other["conversationId"].asString()
        assertTrue(titled["archivedAt"].isNull)

        val list = "/api/v1/channels/$channel/conversations"
        fun ids(query: String = "") = get("$list$query").json("ConversationPage")["items"].values()
            .map { it["conversationId"].asString() }

        assertEquals(listOf("$id"), ids("?q=%20aBc%25_%20"))
        assertEquals(listOf("$id"), ids("?q=%5Cx"))
        assertEquals(listOf(otherId, "$id"), ids("?q=ABC"))
        setArchive("PUT", id)
        val archived = detail(id)["conversation"]
        assertTrue(archived["archivedAt"].isString)
        setArchive("PUT", id)
        assertEquals(archived, detail(id)["conversation"])
        assertEquals(listOf(otherId, "$conversation"), ids())
        assertEquals(ids(), ids("?archived=false"))
        assertEquals(emptyList<String>(), ids("?q=abc%25_"))
        assertEquals(listOf("$id"), ids("?archived=true&q=abc%25_&contentId=$content"))
        assertEquals(emptyList<String>(), ids("?archived=false&q=abc&contentId=$content"))

        repeat(2) { setArchive("DELETE", id) }
        assertEquals(titled, detail(id)["conversation"])
        assertEquals(emptyList<String>(), ids("?archived=true"))
        assertEquals(listOf("$id"), ids("?q=abc%25_"))
    }

    @Test
    fun `title and archive changes require creator, edit access, and csrf`() {
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }.openSession(port)
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val path = "/api/v1/conversations/$conversation"
        val before = detail(conversation)
        listOf("PATCH" to path, "PUT" to "$path/archive", "DELETE" to "$path/archive").forEach { (method, uri) ->
            val body = titleBody("바꾼 제목").takeIf { method == "PATCH" }
            assertError(403, "CSRF_TOKEN_INVALID", request(port, method, uri, "Cookie", session.cookie, body = body))
            assertError(403, "CHANNEL_ACCESS_DENIED", request(port, method, uri, *editor.headers, body = body))
            val hidden = request(port, method, uri, *stranger.headers, body = body)
            val missing = request(port, method, uri.replace("$conversation", "${UUID.randomUUID()}"), *session.headers, body = body)
            listOf(hidden, missing).forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
            assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(hidden))
        }

        assertEquals(before, detail(conversation))
        val creator = UUID.fromString(before.at("/conversation/createdBy").asString())
        val updateRole = "UPDATE channel_members SET role = ? WHERE channel_id = ? AND user_id = ?"
        jdbc.sql(updateRole).params("EDITOR", channel, creator).update()
        assertEquals(200, rename("편집자가 정한 제목").statusCode())
        setArchive("PUT")
        setArchive("DELETE")
        val edited = detail(conversation)

        jdbc.sql(updateRole).params("VIEWER", channel, creator).update()
        listOf(rename("바꾼 제목"), archive("PUT"), archive("DELETE")).forEach {
            assertError(403, "CHANNEL_ACCESS_DENIED", it)
        }
        assertEquals(edited, detail(conversation))
    }

    @Test
    fun `archive expires a stale stream and audits only changes`() {
        leaveDead(conversation)
        repeat(2) { setArchive("PUT") }
        assertEquals("SERVER_STOPPED", detail(conversation).at("/messages/1/answer/reason").asString())
        repeat(2) { assertEquals(200, rename("보관한 대화").statusCode()) }
        repeat(2) { setArchive("DELETE") }
        assertEquals("보관한 대화", detail(conversation).at("/conversation/title").asString())
        listOf("CONVERSATION_ARCHIVED", "CONVERSATION_RENAMED", "CONVERSATION_RESTORED").forEach { action ->
            assertEquals(1, jdbc.count("audit_log WHERE action = ? AND entity_id = ?", action, conversation), action)
        }
    }

    @Test
    fun `archive refuses a running answer until it finishes`() {
        text.reset(TextEvent.Progress)
        openAnswer(port, session, conversation).use { running ->
            assertEquals("accepted", running.next()?.first)
            val call = text.awaitCall()
            assertError(409, "ANSWER_IN_PROGRESS", archive("PUT"))
            assertTrue(detail(conversation).at("/conversation/archivedAt").isNull)
            call.emit(TextEvent.Delta("끝난 답"), TextEvent.Completed)
            val (name, finished) = running.rest().last()
            assertEquals("finished", name)
            setArchive("PUT")
            assertEquals(finished["message"], detail(conversation).at("/messages/1"))
        }
    }

    @Test
    fun `archive rejects new turns and restore allows them with the same keys`() {
        val sent = sendMessage(port, session, conversation, key)
        val importedKey = randomKey()
        val imported = importTurn(importedKey).json("ImportedTurn")
        val before = detail(conversation)
        val newSend = randomKey()
        val newImport = randomKey()

        setArchive("PUT")
        assertError(409, "CONTENT_STATE_CONFLICT", sendMessage(port, session, conversation, newSend))
        assertError(409, "CONTENT_STATE_CONFLICT", importTurn(newImport))
        assertEquals(readEvents(sent.body()).last(), readEvents(sendMessage(port, session, conversation, key).body()).last())
        assertEquals(imported, importTurn(importedKey).json("ImportedTurn"))
        assertEquals(before["messages"], detail(conversation)["messages"])
        assertEquals(1, text.requests.size)
        assertEquals(4, messageCount())

        setArchive("DELETE")
        assertEquals(before, detail(conversation))
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversation, newSend))["state"].asString())
        assertEquals(201, importTurn(newImport).statusCode())
        assertEquals(8, messageCount())
    }

    @Test
    fun `same key stores and calls once`() {
        val first = sendMessage(port, session, conversation, key)
        val again = sendMessage(port, session, conversation, key)
        assertEquals(readEvents(first.body()).last(), readEvents(again.body()).last())
        assertEquals(listOf("accepted", "finished"), readEvents(again.body()).map { it.first })
        assertError(409, "IDEMPOTENCY_CONFLICT", sendMessage(port, session, conversation, key, text = "다른 질문"))
        assertEquals(1, text.requests.size)
        assertEquals(2, messageCount())
    }

    @Test
    fun `same key sent at once stores and calls once`() {
        text.reset()
        val streams = concurrently(6) { openAnswer(port, session, conversation, key = key) }
        assertEquals(List(6) { 200 }, streams.map { it.status })
        text.awaitCall().emit(TextEvent.Delta("답"), TextEvent.Completed)
        val events = streams.map { it.rest() }
        assertEquals(1, events.map { it.first().second.at("/answer/messageId").asString() }.toSet().size)
        assertEquals(1, events.count { seen -> seen.any { it.first == "delta" } })
        assertEquals(1, text.requests.size)
        assertEquals(2, messageCount())
    }

    @Test
    fun `other channels and missing conversations look the same`() {
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val answer = answerId(sendMessage(port, session, conversation))
        val responses = listOf(conversation, UUID.randomUUID()).flatMap { id ->
            listOf(
                request(port, "GET", "/api/v1/conversations/$id", *stranger.headers),
                sendMessage(port, stranger, id),
                stopAnswer(port, stranger, id, answer),
            )
        } + listOf(channel, UUID.randomUUID()).flatMap {
            listOf(
                createConversation(port, stranger, it),
                request(port, "GET", "/api/v1/channels/$it/conversations", *stranger.headers),
            )
        } + stopAnswer(port, session, conversation, UUID.randomUUID())
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
        assertEquals(1, text.requests.size)
    }

    @Test
    fun `content of another channel is refused like a missing one`() {
        val other = newChannel(port, session)
        val foreign = newContent(port, session, newTopic(port, session, other))
        val responses = listOf(foreign, UUID.randomUUID()).map {
            createConversation(port, session, channel, key, contentId = it)
        }
        responses.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/contentId") }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
        assertEquals(1, jdbc.count("conversations WHERE channel_id = ?", channel))
    }

    /** 다른 사람의 글이 연결한 사람의 구독으로 나가지 않는다. */
    @Test
    fun `members read but only the creator sends`() {
        val (viewer, editor) = listOf("VIEWER", "EDITOR").map { role ->
            jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
        }
        val answer = answerId(sendMessage(port, session, conversation))
        listOf(viewer, editor).forEach {
            assertEquals(200, request(port, "GET", "/api/v1/conversations/$conversation", *it.headers).statusCode())
            assertEquals(200, request(port, "GET", "/api/v1/channels/$channel/conversations", *it.headers).statusCode())
            assertError(403, "CHANNEL_ACCESS_DENIED", sendMessage(port, it, conversation))
        }
        assertError(403, "CHANNEL_ACCESS_DENIED", createConversation(port, viewer, channel))
        assertError(403, "CHANNEL_ACCESS_DENIED", stopAnswer(port, viewer, conversation, answer))
        assertEquals(200, stopAnswer(port, editor, conversation, answer).statusCode())
        assertEquals(1, text.requests.size)
        assertEquals(2, messageCount())
    }

    @Test
    fun `a conversation has one running answer`() {
        text.reset()
        openAnswer(port, session, conversation).use { running ->
            val call = text.awaitCall()
            assertEquals("accepted", running.next()?.first)
            assertError(409, "ANSWER_IN_PROGRESS", sendMessage(port, session, conversation, key))
            assertEquals(2, messageCount())
            call.emit(TextEvent.Completed)
            running.rest()
        }
        text.reset(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversation, key))["state"].asString(), "같은 키를 다시 쓸 수 있다")
    }

    @Test
    fun `different messages sent at once are accepted one at a time`() {
        text.reset()
        val streams = concurrently(4) { openAnswer(port, session, conversation) }
        assertEquals(listOf(200, 409, 409, 409), streams.map { it.status }.sorted())
        text.awaitCall().emit(TextEvent.Completed)
        streams.single { it.status == 200 }.rest()
        assertEquals(1, text.requests.size)
        assertEquals(2, messageCount())
    }

    @Test
    fun `stop keeps the received text`() {
        text.reset(TextEvent.Delta("부분"))
        openAnswer(port, session, conversation).use { running ->
            val accepted = running.next()!!.second
            val question = accepted.at("/userMessage/messageId").asString()
            val answer = accepted.at("/answer/messageId").asString()
            assertEquals("부분", running.next()!!.second["text"].asString())

            assertError(404, "RESOURCE_NOT_FOUND", stopAnswer(port, session, conversation, question))
            val stopping = stopAnswer(port, session, conversation, answer).json("Message")["answer"]
            // 응답을 읽기 전에 스트림이 먼저 끝냈을 수 있다
            assertTrue(stopping["state"].asString() in setOf("STREAMING", "STOPPED"))
            assertTrue(stopping["stopRequested"].asBoolean())

            val (name, last) = running.rest().single()
            assertEquals("finished", name)
            assertEquals("STOPPED", last.at("/message/answer/state").asString())
            assertEquals("부분", last.at("/message/text").asString())
            assertTrue(text.awaitCall().awaitClosed())
            assertEquals(last["message"], stopAnswer(port, session, conversation, answer).json("Message"), "다시 보내도 같다")
        }
    }

    @Test
    fun `stopping an ended answer changes nothing`() {
        val answer = answerId(sendMessage(port, session, conversation))
        val stopped = stopAnswer(port, session, conversation, answer).json("Message")["answer"]
        assertEquals("COMPLETED", stopped["state"].asString())
        assertFalse(stopped["stopRequested"].asBoolean())
    }

    @Test
    fun `client that leaves ends the call and keeps the received text`(output: CapturedOutput) {
        text.reset(TextEvent.Delta("부분"))
        val running = openAnswer(port, session, conversation)
        repeat(2) { running.next() }
        val call = text.awaitCall()
        running.close()
        // 끊긴 것은 여러 번 써 봐야 안다
        repeat(20) {
            call.emit(TextEvent.Delta("."))
            Thread.sleep(20)
        }
        assertTrue(call.awaitClosed())
        val answer = awaitEnd()
        assertEquals(listOf("INTERRUPTED", "CLIENT_DISCONNECTED"), answer["answer"].strings("state", "reason"))
        assertTrue(answer["text"].asString().startsWith("부분"))
        assertFalse(" ERROR " in output.out, output.out)
    }

    /** 서버가 받던 중에 죽으면 STREAMING 행과 멱등 기록이 남는다. */
    @Test
    fun `answer left by a dead server is ended by whoever asks next`() {
        val readers = listOf<(UUID, UUID, String) -> Unit>(
            { id, _, _ -> detail(id) },
            { id, answer, _ ->
                val stopped = stopAnswer(port, session, id, answer).json("Message")
                assertEquals("INTERRUPTED", stopped.at("/answer/state").asString())
            },
            { id, _, sentKey ->
                assertEquals("INTERRUPTED", ended(sendMessage(port, session, id, sentKey))["state"].asString())
            },
        )
        readers.forEach { ask ->
            val id = newConversation(port, session, channel)
            val (answer, sentKey) = leaveDead(id)
            ask(id, answer, sentKey)
            assertEquals(0, text.requests.size, "공급사를 다시 부르지 않는다")
            val left = detail(id)["messages"].values().last()
            assertEquals(listOf("INTERRUPTED", "SERVER_STOPPED"), left["answer"].strings("state", "reason"))
            assertEquals("저장한 부분", left["text"].asString())
        }

        val id = newConversation(port, session, channel)
        leaveDead(id)
        assertEquals("COMPLETED", ended(sendMessage(port, session, id, text = "새 질문"))["state"].asString())
        assertEquals(listOf("질문", "저장한 부분", "새 질문"), text.requests.single().messages.map { it.text })
    }

    /** 생존 표시를 미루지 않으면 다른 요청이 살아 있는 답변을 서버 중단으로 끝낸다. */
    @Test
    fun `running answer keeps itself alive`() {
        text.reset(TextEvent.Delta("부분"))
        openAnswer(port, session, conversation).use { running ->
            repeat(2) { running.next() }
            jdbc.sql(
                "UPDATE conversation_messages SET alive_until = clock_timestamp() + INTERVAL '5 seconds' WHERE conversation_id = ? AND state = 'STREAMING'",
            ).param(conversation).update()
            val left = jdbc.sql(
                "SELECT alive_until > clock_timestamp() + INTERVAL '60 seconds' FROM conversation_messages WHERE conversation_id = ? AND state = 'STREAMING'",
            ).param(conversation).query(Boolean::class.java)
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (!left.single() && System.nanoTime() < deadline) Thread.sleep(100)
            assertTrue(left.single())
            assertEquals("STREAMING", detail(conversation)["messages"].values().last().at("/answer/state").asString())
            text.awaitCall().emit(TextEvent.Completed)
            assertEquals("finished", running.rest().last().first)
        }
    }

    /** 다른 요청이 먼저 끝냈으면 스트리밍하던 쪽은 덮어쓰지 않고 물러난다. */
    @Test
    fun `answer ended by another request is not overwritten`() {
        text.reset(TextEvent.Delta("부분"))
        openAnswer(port, session, conversation).use { running ->
            repeat(2) { running.next() }
            val ended = jdbc.sql(
                """
                UPDATE conversation_messages
                SET state = 'INTERRUPTED', reason = 'SERVER_STOPPED', alive_until = NULL, finished_at = clock_timestamp()
                WHERE conversation_id = ? AND state = 'STREAMING'
                """,
            ).param(conversation).update()
            assertEquals(1, ended)
            assertEquals(emptyList<Any>(), running.rest(), "finished 를 보내지 않는다")
        }
        assertTrue(text.awaitCall().awaitClosed())
        assertEquals("SERVER_STOPPED", awaitEnd().at("/answer/reason").asString())
    }

    @Test
    fun `reached limit pauses new messages and stores nothing`() {
        text.reset(TextEvent.Failed(TextFailure.LIMIT_REACHED, TextLimit(LimitKind.USAGE_LIMIT, Duration.ofMinutes(2))))
        val failed = ended(sendMessage(port, session, conversation))
        assertEquals(listOf("FAILED", "LIMIT_REACHED"), failed.strings("state", "reason"))

        val refused = sendMessage(port, session, conversation, key)
        assertError(429, "PROVIDER_LIMIT_REACHED", refused)
        assertTrue(refused.headers().firstValue("Retry-After").orElseThrow().toInt() in 60..120)
        assertEquals(2, messageCount())
        assertEquals(0, jdbc.count("idempotent_requests WHERE idempotency_key = ?", key))
        assertEquals(1, text.requests.size)

        val past = "limited_at = now() - INTERVAL '2 hours', paused_until = now() - INTERVAL '1 hour'"
        jdbc.sql("UPDATE text_provider_pauses SET $past").update()
        text.reset(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversation, key))["state"].asString())
    }

    @Test
    fun `a later pause never shortens an earlier one`() {
        limits.pause(TextProvider.CHATGPT, LimitKind.USAGE_LIMIT, Duration.ofHours(24))
        limits.pause(TextProvider.CHATGPT, LimitKind.RATE_LIMIT, Duration.ofMinutes(1))
        assertTrue(limits.remainingPause(TextProvider.CHATGPT)!! > Duration.ofHours(23))
        assertEquals("USAGE_LIMIT", jdbc.sql("SELECT reason FROM text_provider_pauses").query(String::class.java).single())
        assertNull(limits.remainingPause(TextProvider.FAKE), "다른 공급사는 멈추지 않는다")
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversation))["state"].asString())
    }

    @Test
    fun `messages left out of the context are counted and shown`() {
        text.reset(TextEvent.Delta("가".repeat(35_000)), TextEvent.Completed)
        sendMessage(port, session, conversation)
        text.reset(TextEvent.Delta("답"), TextEvent.Completed)
        val sent = readEvents(sendMessage(port, session, conversation, text = "나".repeat(10_000)).body())
        assertEquals(2, sent.first().second!!.at("/answer/answer/omittedMessages").asInt())
        assertEquals(1, text.requests.single().messages.size)
        assertEquals(2, detail(conversation).at("/messages/3/answer/omittedMessages").asInt())
    }

    @Test
    fun `conversations and messages are read in pages`() {
        val content = newContent(port, session, newTopic(port, session, channel))
        val second = newConversation(port, session, channel)
        val third = createConversation(port, session, channel, contentId = content)
            .json("Conversation")["conversationId"].asString()
        val base = "/api/v1/channels/$channel/conversations"
        val page = get("$base?limit=2").json("ConversationPage")
        assertEquals(listOf(third, "$second"), page["items"].values().map { it["conversationId"].asString() })
        val last = get("$base?limit=2&cursor=${page["nextCursor"].asString()}").json("ConversationPage")
        assertEquals(listOf("$conversation"), last["items"].values().map { it["conversationId"].asString() })
        assertTrue(last["nextCursor"].isNull)
        val about = get("$base?contentId=$content").json("ConversationPage")
        assertEquals(listOf(third), about["items"].values().map { it["conversationId"].asString() })

        repeat(2) { sendMessage(port, session, conversation, text = "질문 $it") }
        val newest = get("/api/v1/conversations/$conversation?limit=3").json("ConversationDetail")
        assertEquals(listOf(2, 3, 4), newest["messages"].values().map { it["seq"].asInt() })
        val oldest = get("/api/v1/conversations/$conversation?limit=3&cursor=${newest["nextCursor"].asString()}")
            .json("ConversationDetail")
        assertEquals(listOf(1), oldest["messages"].values().map { it["seq"].asInt() })
        assertTrue(oldest["nextCursor"].isNull)
    }

    /** 답변이 DB 연결을 잡고 있으면 연결 풀(4)이 바로 바닥난다. */
    @Test
    fun `running answers hold no database connection and are limited`() {
        text.reset(TextEvent.Delta("부분"))
        val conversations = List(9) { newConversation(port, session, channel) }
        val running = conversations.take(8).map { openAnswer(port, session, it) }
        running.forEach { stream -> repeat(2) { stream.next() } }
        val idle = List(50) {
            Thread.sleep(2)
            pool.hikariPoolMXBean.activeConnections
        }
        assertTrue(idle.count { it == 0 } > 40, "저장할 때만 잠깐 잡는다: $idle")
        assertEquals(200, get("/api/v1/conversations/$conversation").statusCode())

        val refused = sendMessage(port, session, conversations[8], key)
        assertError(409, "ANSWER_IN_PROGRESS", refused)
        assertTrue("서버에서 만드는 답변이 많습니다" in refused.body(), refused.body())
        repeat(8) { text.awaitCall().emit(TextEvent.Completed) }
        running.forEach { assertEquals("finished", it.rest().last().first) }
        text.reset(TextEvent.Delta("답"), TextEvent.Completed)
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversations[8], key))["state"].asString())
    }

    @Test
    fun `stopping server ends running answers with the received text`() {
        text.reset(TextEvent.Delta("부분"))
        openAnswer(port, session, conversation).use { running ->
            repeat(2) { running.next() }
            try {
                shutdown.stop()
                val message = running.rest().single().second["message"]
                assertEquals(listOf("INTERRUPTED", "SERVER_STOPPED"), message["answer"].strings("state", "reason"))
                assertEquals("부분", message["text"].asString())
            } finally {
                shutdown.start()
            }
        }
    }

    /** 받은 글이 남지 않은 채 끝났다고 알리지 않는다. */
    @Test
    fun `answer that cannot be saved ends without finished and without an error body`(output: CapturedOutput) {
        val condition = "NEW.conversation_id = '$conversation' AND NEW.state = 'COMPLETED'"
        text.reset(TextEvent.Delta("비밀 답변"), TextEvent.Completed)
        val sent = jdbc.whileFailing("UPDATE", "conversation_messages", condition) {
            sendMessage(port, session, conversation, text = "비밀 질문")
        }
        assertEquals(listOf("accepted", "delta"), readEvents(sent.body()).map { it.first })
        assertEquals("STREAMING", detail(conversation).at("/messages/1/answer/state").asString())
        assertEquals(1, text.requests.size)
        assertFalse("비밀" in output.all, output.all)
    }

    /** PostgreSQL 은 제약이 거절한 행을 오류 문장에 그대로 적는다. 제목은 글의 첫 줄에서 딴다. */
    @ParameterizedTest
    @CsvSource("conversation_messages, body", "conversations, title")
    fun `message that cannot be stored is not sent and not logged`(table: String, column: String, output: CapturedOutput) {
        val constraint = "refuse_${randomKey().filter(Char::isLetterOrDigit)}"
        jdbc.sql("ALTER TABLE $table ADD CONSTRAINT $constraint CHECK ($column <> '비밀 질문') NOT VALID").update()
        val sent = try {
            sendMessage(port, session, conversation, key, text = "비밀 질문")
        } finally {
            jdbc.sql("ALTER TABLE $table DROP CONSTRAINT $constraint").update()
        }
        assertError(500, "INTERNAL_ERROR", sent)
        assertEquals(0, messageCount())
        assertEquals(0, text.requests.size)
        assertFalse("비밀" in output.all, output.all)
        assertEquals("COMPLETED", ended(sendMessage(port, session, conversation, key, text = "비밀 질문"))["state"].asString())
    }

    /** 답변과 재전송 키를 돌려준다. */
    private fun leaveDead(id: UUID): Pair<UUID, String> {
        val (answer, sentKey) = UUID.randomUUID() to randomKey()
        val creator = jdbc.sql("SELECT created_by FROM conversations WHERE id = ?").param(id).query(UUID::class.java).single()
        jdbc.sql(
            """
            INSERT INTO conversation_messages
                (id, channel_id, conversation_id, seq, role, body, state, provider, model, omitted_messages, alive_until)
            VALUES (gen_random_uuid(), :channel, :id, 1, 'USER', '질문', NULL, NULL, NULL, NULL, NULL),
                (:answer, :channel, :id, 2, 'ASSISTANT', '저장한 부분',
                 'STREAMING', 'FAKE', 'scripted-text-1', 0, now() - INTERVAL '1 second')
            """,
        ).param("channel", channel).param("id", id).param("answer", answer).update()
        jdbc.sql("UPDATE conversations SET message_count = 2, last_message_at = now() WHERE id = ?").param(id).update()
        val hash = requestHash("POST", "/api/v1/conversations/$id/messages", mapOf("text" to "질문"))
        jdbc.sql(
            """
            INSERT INTO idempotent_requests
                (id, actor_id, channel_id, operation, idempotency_key, request_hash, response_status, response_body)
            VALUES (gen_random_uuid(), ?, ?, 'sendMessage', ?, ?, 200, ?)
            """,
        ).params(creator, channel, sentKey, hash, "$answer").update()
        return answer to sentKey
    }

    private fun awaitEnd(): JsonNode {
        repeat(100) {
            val answer = detail(conversation)["messages"].values().last()
            if (answer.at("/answer/state").asString() != "STREAMING") return answer
            Thread.sleep(50)
        }
        error("답변이 끝나지 않았다")
    }

    private fun messageCount() = jdbc.count("conversation_messages WHERE conversation_id = ?", conversation)

    private fun get(path: String) = request(port, "GET", path, *session.headers)

    private fun titleBody(title: String) = Contracts.json.writeValueAsString(mapOf("title" to title))

    private fun rename(title: String) =
        request(port, "PATCH", "/api/v1/conversations/$conversation", *session.headers, body = titleBody(title))

    private fun archive(method: String, id: UUID = conversation) =
        request(port, method, "/api/v1/conversations/$id/archive", *session.headers)

    private fun setArchive(method: String, id: UUID = conversation) {
        val response = archive(method, id)
        assertEquals(204, response.statusCode(), response.body())
        assertEquals("", response.body())
    }

    private fun importTurn(key: String) = request(
        port, "POST", "/api/v1/conversations/$conversation/imports", *session.headers, "Idempotency-Key", key,
        body = """{"importedFrom":"GEMINI","question":"외부 질문","answer":"가져온 답"}""",
    )

    private fun detail(id: UUID) = get("/api/v1/conversations/$id").json("ConversationDetail")

    private fun answerId(sent: HttpResponse<String>) =
        UUID.fromString(readEvents(sent.body()).first().second!!.at("/answer/messageId").asString())

    /** 스트림의 마지막 사건인 `finished` 의 답변 상태. */
    private fun ended(sent: HttpResponse<String>): JsonNode {
        assertEquals(200, sent.statusCode(), sent.body())
        val (name, data) = readEvents(sent.body()).last()
        assertEquals("finished", name)
        return data!!.valid("AnswerFinishedEvent").at("/message/answer")
    }

    private fun HttpResponse<String>.json(schema: String): JsonNode {
        assertTrue(statusCode() in 200..201, body())
        return Contracts.json.readTree(body()).valid(schema)
    }

    private fun JsonNode.valid(schema: String): JsonNode = also {
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), it), schema)
    }

    private fun JsonNode.strings(vararg fields: String) = fields.map { this[it].asString() }
}
