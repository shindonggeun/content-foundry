package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.global.error.ApprovalStaleException
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.PostgresSettings
import foundry.support.ScriptedText
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.createConversation
import foundry.support.decideScript
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.openAnswer
import foundry.support.randomKey
import foundry.support.readEvents
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.sendMessage
import foundry.support.setContentState
import foundry.support.toBody
import foundry.support.whileFailing
import foundry.support.withScene
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ContextConfiguration
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * P2-15~19: 고른 답변을 콘텐츠의 새 revision 으로 저장한다. 답변은 [ScriptedText] 가 만든다.
 * 설정을 적은 이유는 [ManualAnswerPostgresTest] 와 같다.
 */
@PostgresApiTest
@ContextConfiguration(
    classes = [ConversationPostgresTest.ScriptedProvider::class],
    initializers = [PostgresSettings::class],
)
@Import(ConversationPostgresTest.ScriptedProvider::class)
class DraftPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val approvals: ScriptApprovals,
    private val text: ScriptedText,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private val changed = sampleDraft.copy(title = "다른 제목")
    private val scene = SceneDraft(4000, "수리선이 케이블을 잇습니다.", "수리선이 잇습니다")
    private val sceneJson = """{"durationMs":4000,"narration":"${scene.narration}","caption":"${scene.caption}"}"""
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var content: UUID
    private lateinit var conversation: UUID

    @BeforeEach
    fun openConversation() {
        jdbc.sql("DELETE FROM text_provider_pauses").update()
        text.reset()
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        content = newContent(port, session, newTopic(port, session, channel))
        conversation = newConversation(port, session, channel)
    }

    @Test
    fun `edited Markdown keeps the selected source and replays only the same draft`() {
        val original = "# 바닷속 케이블\n\n**첫 장면** 수리선이 케이블을 잇습니다."
        val (template, id) = answerWithTemplate(TextEvent.Delta(original), TextEvent.Completed)
        val editor = member("EDITOR").openSession(port)
        val key = randomKey()
        val draft = sampleDraft.toBody()
        assertRefused(save(id), "/answer")
        val saved = save(id, session = editor, key = key, draft = draft)
        saved.json("DraftSaved", 201)
        val other = """{"scenes":[$sceneJson],"title":"다른 제목"}"""
        val scenes = Contracts.json.writeValueAsString(sampleDraft.scenes)
        val reordered = """{"scenes":$scenes,"title":"${sampleDraft.title}"}"""
        assertEquals(saved.body(), save(id, session = editor, key = key, draft = reordered).body())
        assertEquals(saved.body(), save(id, session = editor, key = key, draft = draft).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", save(id, session = editor, key = key, draft = other))
        assertError(409, "IDEMPOTENCY_CONFLICT", save(id, session = editor, key = key))
        assertError(409, "VERSION_CONFLICT", save(id, draft = other))
        assertFalse(save(id, version = 2, draft = draft).json("DraftSaved")["created"].asBoolean())
        assertRevisions(1)
        val stored = revision(1)
        assertEquals(sampleDraft, stored.toDraft())
        assertEquals(id, stored.at("/source/messageId").asString())
        assertEquals("$template", stored.at("/source/template/templateId").asString())
        val sourceText = jdbc.sql("SELECT body FROM conversation_messages WHERE id = ?")
            .param(UUID.fromString(id)).query(String::class.java).single()
        assertEquals(original, sourceText)
        assertEquals(1, text.requests.size)
    }

    @Test
    fun `edited imported text invalidates the prior approval without creating work`() {
        editContent(port, session, content, sampleDraft.toBody()).json("Content")
        val first = revision(1)
        assertTrue(first["source"].isNull)
        approve(first)
        val id = importDraft("수리선이 케이블을 잇습니다.", "TEXT").at("/answer/messageId").asString()
        val saved = save(id, version = 3, draft = changed.toBody()).json("DraftSaved", 201)
        assertEquals("SCRIPT_READY", saved["state"].asString())
        val next = revision(2)
        assertEquals(changed, next.toDraft())
        assertEquals(id, next.at("/source/messageId").asString())
        assertEquals("GEMINI", next.at("/source/importedFrom").asString())
        assertEquals(null, effective(first))
        assertEquals(null, effective(next))
        assertError(409, "APPROVAL_STALE", decide(first))
        assertRevisions(2, sources = 1)
        assertEquals(1, jdbc.count("approvals WHERE channel_id = ?", channel))
        listOf("jobs", "outbox_events").forEach { assertEquals(0, jdbc.count("$it WHERE channel_id = ?", channel), it) }
        assertTrue(text.requests.isEmpty())
    }

    @Test
    fun `submitted errors point into the draft and never fall back to the answer`() {
        val id = answer(sampleDraft.toBody())
        fun invalid(value: String, vararg paths: String) =
            assertError(400, "VALIDATION_FAILED", save(id, draft = value), *paths)
        invalid("null", "/draft")
        invalid("""{"scenes":[$sceneJson]}""", "/draft/title")
        invalid("""{"title":"제목","scenes":[{"durationMs":1,"caption":"글"}]}""", "/draft/scenes/0/narration")
        val long = scene.copy(caption = "가".repeat(501), durationMs = 60001)
        val bad = sampleDraft.copy(scenes = listOf(long)).toBody()
        invalid(bad, "/draft/scenes/0/caption", "/draft/scenes/0/durationMs")
        assertError(400, "VALIDATION_FAILED", editContent(port, session, content, bad), "/scenes/0/caption", "/scenes/0/durationMs")
        assertError(400, "VALIDATION_FAILED", save(id, scene = UUID.randomUUID(), draft = bad), "/draft")
        assertUnsaved()
    }

    @Test
    fun `edited drafts require access and a source answer in this conversation`() {
        val failed = answer(TextEvent.Failed(TextFailure.NOT_CONNECTED))
        val draft = sampleDraft.toBody()
        assertRefused(save(failed, draft = draft), "/answer")
        val id = answer("케이블을 잇습니다.")
        assertRefused(save(id, conversation = newConversation(port, session, channel), draft = draft), "/messageId")
        val viewer = member("VIEWER").openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", save(id, session = viewer, draft = draft))
        assertError(403, "CHANNEL_ACCESS_DENIED", save(id, session = viewer, draft = "null"))
        val body = """{"messageId":"$id","contentId":"$content","draft":$draft}"""
        val noCsrf = request(
            port, "POST", "/api/v1/conversations/$conversation/drafts", "Cookie", session.cookie,
            "Idempotency-Key", randomKey(), "If-Match", "\"1\"", body = body,
        )
        assertEquals(403, noCsrf.statusCode())
        assertUnsaved()
    }

    @Test
    fun `confirmed drafts larger than 64 KiB use the same scene limits as direct edits`() {
        val id = answer("일반 글")
        val draft = sampleDraft.copy(scenes = List(30) { scene.copy(narration = "가".repeat(1000)) })
        save(id, draft = draft.toBody()).json("DraftSaved", 201)
        assertEquals(draft, revision(1).toDraft())
    }

    @Test
    fun `picked answer becomes the next revision`() {
        val (template, answer) = answerWithTemplate(
            TextEvent.Delta("결과입니다.\n```json\n${sampleDraft.toBody()}\n```"), TextEvent.Completed,
        )

        val response = save(answer)
        val saved = response.json("DraftSaved", 201)
        assertEquals("/api/v1/contents/$content/revisions/1", response.headers().firstValue("Location").orElseThrow())
        assertTrue(saved["created"].asBoolean())
        val read = request(port, "GET", "/api/v1/contents/$content", *session.headers)
        assertEquals("\"${saved["version"].asInt()}\"", read.headers().firstValue("ETag").orElseThrow())
        val stored = read.json("Content")
        listOf("contentId", "version", "state").forEach { assertEquals(stored[it], saved[it], it) }
        listOf("revisionId", "revisionNo", "contentHash").forEach { assertEquals(stored["currentRevision"][it], saved[it], it) }
        assertEquals("DRAFT", saved["state"].asString(), "상태를 앞으로 옮기지 않는다")

        val revision = revision(1)
        assertEquals(sampleDraft, revision.toDraft())
        val source = revision["source"]
        assertEquals(listOf("$conversation", answer), listOf("conversationId", "messageId").map { source[it].asString() })
        assertEquals(listOf("$template", "1"), source["template"].values().map { it.asString() })
        assertEquals(listOf("FAKE", text.model), listOf("provider", "model").map { source[it].asString() })
        assertTrue(source["sceneSeq"].isNull && source["importedFrom"].isNull)
        assertEquals(1, jdbc.count("audit_log WHERE action = 'CONTENT_REVISION_CREATED' AND channel_id = ?", channel))
        assertEquals(1, jdbc.count("conversations WHERE id = ? AND content_id IS NULL", conversation))
        assertEquals(1, text.requests.size, "저장은 공급사를 부르지 않는다")
    }

    @Test
    fun `imported answer is saved with its service`() {
        val imported = importDraft(sampleDraft.toBody())
        val answer = imported.at("/answer/messageId").asString()
        save(answer).json("DraftSaved", 201)
        val source = revision(1)["source"]
        assertEquals("$conversation", source["conversationId"].asString())
        assertEquals(answer, source["messageId"].asString())
        assertEquals("GEMINI", source["importedFrom"].asString())
        listOf("provider", "model", "sceneSeq", "template").forEach { assertTrue(source[it].isNull, it) }
    }

    @Test
    fun `archive preserves both draft sources and allows saving from them`() {
        val generatedText = "생성한 답변\n```json\n${sampleDraft.toBody()}\n```\n"
        val (_, generated) = answerWithTemplate(TextEvent.Progress, TextEvent.Delta(generatedText), TextEvent.Completed)
        val importedText = "가져온 답변\t\n```json\n${changed.toBody()}\n```\n"
        val imported = importDraft(importedText).at("/answer/messageId").asString()
        val path = "/api/v1/conversations/$conversation"
        fun detail() = request(port, "GET", path, *session.headers).json("ConversationDetail")
        val before = detail()
        assertEquals(generatedText, before.at("/messages/1/text").asString())
        assertEquals(importedText, before.at("/messages/3/text").asString())

        val answers = listOf(generated, imported)
        val drafts = listOf(sampleDraft, changed)
        val revisions = answers.mapIndexed { i, answer ->
            save(answer, version = i + 1).json("DraftSaved", 201)
            revision(i + 1)
        }

        assertEquals(204, request(port, "PUT", "$path/archive", *session.headers).statusCode())
        assertEquals(before["messages"], detail()["messages"])
        answers.forEachIndexed { i, answer ->
            val prior = revisions[i]
            assertEquals(prior, revision(i + 1))
            save(answer, version = i + 3).json("DraftSaved", 201)
            val archivedSave = revision(i + 3)
            assertEquals(prior["source"], archivedSave["source"])
            assertEquals(prior["contentHash"], archivedSave["contentHash"])
            assertEquals(drafts[i], archivedSave.toDraft())
        }
        assertEquals(204, request(port, "DELETE", "$path/archive", *session.headers).statusCode())
        assertEquals(before, detail())
        assertEquals(1, text.requests.size)
    }

    @Test
    fun `wrong answers are refused where they are wrong`() {
        val good = sampleDraft.toBody()
        val wrong = mapOf(
            "초안이 없는 답" to "/answer",
            "$good\n$good" to "/answer",
            "```json\n[$good]\n```" to "/answer",
            good.replaceFirst("\"narration\"", "\"seq\"") to "/answer/scenes/0/seq,/answer/scenes/0/narration",
            changed.copy(title = "\u1100\u1161").toBody() to "/answer/title",
        )
        wrong.forEach { (answer, paths) -> assertRefused(save(answer(answer)), *paths.split(",").toTypedArray()) }
        // 장면 하나짜리 답변과 초안 전체를 서로 바꿔 읽지 않는다
        assertRefused(save(answer(sceneJson)), "/answer/title", "/answer/scenes", *sceneFields("durationMs", "narration", "caption"))
        assertRefused(
            save(answer(good), scene = UUID.randomUUID()),
            "/answer/title", "/answer/scenes", *sceneFields("durationMs", "narration", "caption"),
        )
        val failed = answer(TextEvent.Failed(TextFailure.NOT_CONNECTED))
        val cut = answer(TextEvent.Delta(good.dropLast(1)), TextEvent.Failed(TextFailure.PROVIDER_ERROR))
        listOf(failed, cut).forEach { assertRefused(save(it), "/answer") }
        assertUnsaved()
    }

    /** 끊긴 답변도 객체가 닫혀 있으면 온전한 초안이다. 받던 서버가 죽었으면 먼저 끝낸다. */
    @Test
    fun `answer that ended early is saved when its draft is whole`() {
        val cut = answer(TextEvent.Delta("${sampleDraft.toBody()}\n설명은"), TextEvent.Failed(TextFailure.PROVIDER_ERROR))
        save(cut).json("DraftSaved", 201)

        val abandoned = newConversation(port, session, channel)
        val answer = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO conversation_messages
                (id, channel_id, conversation_id, seq, role, body, state, provider, model, omitted_messages, alive_until)
            VALUES
                (gen_random_uuid(), :channel, :id, 1, 'USER', '질문', NULL, NULL, NULL, NULL, NULL),
                (:answer, :channel, :id, 2, 'ASSISTANT', :body, 'STREAMING', 'FAKE', 'm', 0, now() - INTERVAL '1 second')
            """,
        ).param("channel", channel).param("id", abandoned).param("answer", answer).param("body", changed.toBody()).update()
        save(answer, conversation = abandoned, version = 2).json("DraftSaved", 201)
        assertEquals(1, jdbc.count("conversation_messages WHERE id = ? AND state = 'INTERRUPTED'", answer))
    }

    @Test
    fun `answer still being received is saved after it ends`() {
        val key = randomKey()
        text.reset(TextEvent.Delta(sampleDraft.toBody()))
        openAnswer(port, session, conversation).use { running ->
            val answer = running.next()!!.second.at("/answer/messageId").asString()
            running.next()
            assertError(409, "ANSWER_IN_PROGRESS", save(answer, key = key))
            assertUnsaved()
            text.awaitCall().emit(TextEvent.Completed)
            running.rest()
            save(answer, key = key).json("DraftSaved", 201)
        }
    }

    /** 다른 대화의 메시지는 없는 메시지와, 다른 채널의 콘텐츠는 없는 콘텐츠와 같다. 버전이 지났어도 먼저 알린다. */
    @Test
    fun `message and content are checked before the version`() {
        val answer = answer(sampleDraft.toBody())
        val question = jdbc.sql("SELECT id FROM conversation_messages WHERE conversation_id = ? AND role = 'USER'")
            .param(conversation).query(UUID::class.java).single()
        val other = newConversation(port, session, channel)
        val messages = listOf(save(question), save(answer, conversation = other), save(UUID.randomUUID()))
        messages.forEach { assertRefused(it, "/messageId") }
        assertEquals(1, messages.map(::errorWithoutTraceId).toSet().size)

        val foreign = newContent(port, session, newTopic(port, session, newChannel(port, session)))
        val sceneAnswer = answer(sceneJson)
        val contents = listOf(foreign, UUID.randomUUID()).flatMap {
            listOf(
                save(answer, content = it), save(answer, content = it, version = 9),
                save(sceneAnswer, content = it, version = 9, scene = UUID.randomUUID()),
            )
        }
        contents.forEach { assertRefused(it, "/contentId") }
        assertEquals(1, contents.map(::errorWithoutTraceId).toSet().size)
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = 1", foreign))

        val linked = createConversation(port, session, channel, contentId = content).json("Conversation", 201)
        val about = UUID.fromString(linked["conversationId"].asString())
        val sibling = newContent(port, session, newTopic(port, session, channel))
        val linkedAnswer = answer(sampleDraft.toBody(), conversation = about)
        listOf(sibling, foreign).forEach {
            assertRefused(save(linkedAnswer, conversation = about, content = it, version = 9), "/contentId")
            assertRefused(save(linkedAnswer, conversation = about, content = it, draft = changed.toBody()), "/contentId")
        }
        assertUnsaved()
        save(linkedAnswer, conversation = about).json("DraftSaved", 201)
    }

    @Test
    fun `same key saves once`() {
        val key = randomKey()
        val answer = answer(sampleDraft.toBody())
        val other = answer(changed.toBody())
        assertError(409, "VERSION_CONFLICT", save(answer, version = 2, key = key))
        val bodies = concurrently(4) { save(answer, key = key) }.onEach { it.json("DraftSaved", 201) }
        assertRevisions(1)
        // 그 사이 콘텐츠가 바뀌어도 처음의 응답이다
        editContent(port, session, content, changed.toBody(), "\"2\"").json("Content")
        val again = save(answer, key = key)
        assertEquals(1, (bodies + again).map { listOf(it.statusCode(), it.body(), it.headers().firstValue("Location")) }.toSet().size)
        assertError(409, "IDEMPOTENCY_CONFLICT", save(other, key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", save(answer, version = 3, key = key))

        assertError(409, "VERSION_CONFLICT", save(answer, version = 2))
        val same = save(other, version = 3)
        assertFalse(same.json("DraftSaved")["created"].asBoolean())
        assertTrue(same.headers().firstValue("Location").isEmpty)
        assertRevisions(2, sources = 1)
    }

    @Test
    fun `content changed in between is not overwritten`() {
        val answer = answer(sampleDraft.toBody())
        editContent(port, session, content, changed.toBody()).json("Content")
        assertError(409, "VERSION_CONFLICT", save(answer))
        // 승인은 내용을 그대로 두고 version 만 올린다
        approve(revision(1))
        assertError(409, "VERSION_CONFLICT", save(answer, version = 2))
        assertEquals(changed, revision(1).toDraft())
        assertRevisions(1, sources = 0)

        val drafts = listOf("하나", "둘").map { answer(sampleDraft.copy(title = it).toBody()) }
        val results = concurrently(2) { save(drafts[it], version = 3) }
        assertEquals(listOf(201, 409), results.map { it.statusCode() }.sorted())
        assertError(409, "VERSION_CONFLICT", results.single { it.statusCode() == 409 })
        assertRevisions(2, sources = 1)
    }

    @Test
    fun `new draft ends the approval and cannot be approved yet`() {
        val answer = answer(sampleDraft.toBody())
        save(answer).json("DraftSaved", 201)
        val first = revision(1)
        val approved = approve(first)["approvalId"].asString()
        assertFalse(save(answer, version = 3).json("DraftSaved")["created"].asBoolean())
        assertEquals(approved, effective(first))

        val draft = answer(changed.toBody())
        val asked = text.requests.size
        assertEquals("SCRIPT_READY", save(draft, version = 3).json("DraftSaved", 201)["state"].asString())
        val second = revision(2)
        listOf(first, second).forEach { assertEquals(null, effective(it)) }
        assertThrows(ApprovalStaleException::class.java) {
            transaction.executeWithoutResult { approvals.requireEffective(channel, content) }
        }
        assertError(409, "APPROVAL_STALE", decide(first))
        assertError(409, "CONTENT_STATE_CONFLICT", decide(second))
        assertEquals(1, jdbc.count("approvals WHERE channel_id = ?", channel))
        listOf("jobs", "outbox_events").forEach { assertEquals(0, jdbc.count("$it WHERE channel_id = ?", channel), it) }
        assertEquals(asked, text.requests.size)

        jdbc.setContentState(content, ContentState.PUBLISHED)
        assertError(409, "CONTENT_STATE_CONFLICT", save(answer, version = 4))
        assertRevisions(2)
    }

    @Test
    fun `one scene is replaced and the rest stay`() {
        val answer = answer("바꾼 장면입니다.\n${sceneJson}")
        assertRefused(save(answer, scene = UUID.randomUUID()), "/sceneId")
        editContent(port, session, content, sampleDraft.toBody()).json("Content")
        val old = revision(1)["scenes"][1]["sceneId"].asString()

        val key = randomKey()
        val response = save(answer, version = 2, scene = old, key = key)
        assertEquals("/api/v1/contents/$content/revisions/2", response.headers().firstValue("Location").orElseThrow())
        assertEquals(2, response.json("DraftSaved", 201)["revisionNo"].asInt())
        val replaced = revision(2)
        assertEquals(sampleDraft.withScene(1) { scene }, replaced.toDraft(), "답변에 없는 프롬프트는 남지 않는다")
        assertEquals(2, replaced["source"]["sceneSeq"].asInt())
        assertEquals(answer, replaced["source"]["messageId"].asString())
        val diff = request(port, "GET", "/api/v1/contents/$content/revisions/2/diff?from=1", *session.headers)
        assertEquals(listOf("UNCHANGED", "CHANGED"), diff.json("RevisionDiff")["scenes"].values().map { it["change"].asString() })

        assertEquals(response.body(), save(answer, version = 2, scene = old, key = key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", save(answer, version = 2, scene = UUID.randomUUID(), key = key))
        // 자리가 같아도 지난 revision 의 장면은 바꾸지 않는다
        assertError(409, "VERSION_CONFLICT", save(answer, version = 2, scene = old))
        assertRefused(save(answer, version = 3, scene = old), "/sceneId")
        val current = replaced["scenes"][1]["sceneId"].asString()
        assertFalse(save(answer, version = 3, scene = current).json("DraftSaved")["created"].asBoolean())
        assertRevisions(2, sources = 1)
    }

    @Test
    fun `editors save and others are refused`() {
        val key = randomKey()
        val answer = answer(sampleDraft.toBody())
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(conversation, UUID.randomUUID()).map { save(answer, conversation = it, session = stranger) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertError(403, "CHANNEL_ACCESS_DENIED", save(answer, session = member("VIEWER").openSession(port)))
        assertUnsaved()

        val editor = member("EDITOR")
        val editing = editor.openSession(port)
        save(answer, session = editing, key = key).json("DraftSaved", 201)
        val audit = "audit_log WHERE action = 'CONTENT_REVISION_CREATED' AND channel_id = ? AND actor_id = ?"
        assertEquals(1, jdbc.count(audit, channel, editor.id))
        // 권한을 잃으면 저장된 응답도 받지 못한다
        changeRole(editor, "VIEWER")
        assertError(403, "CHANNEL_ACCESS_DENIED", save(answer, session = editing, key = key))
    }

    /** 첫 요청은 콘텐츠를, 같은 키의 둘째 요청은 첫 요청을 기다린다. 둘 다 권한을 확인한 뒤에 멈춘다. */
    @ParameterizedTest
    @CsvSource("false, VIEWER", "false,", "true, VIEWER", "true,")
    fun `role lost while waiting saves nothing`(replacing: Boolean, role: String?) {
        editContent(port, session, content, changed.toBody()).json("Content")
        val scene = if (replacing) revision(1)["scenes"][0]["sceneId"].asString() else null
        val answer = answer(if (replacing) sceneJson else sampleDraft.toBody())
        val editor = member("EDITOR")
        val editing = editor.openSession(port)
        val key = randomKey()
        val results = TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().execute("SELECT 1 FROM contents WHERE id = '$content' FOR UPDATE")
            val sent = List(2) {
                CompletableFuture.supplyAsync { save(answer, version = 2, scene = scene, session = editing, key = key) }
            }
            await().atMost(Duration.ofSeconds(8)).until {
                val waiting = "pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
                holder.blocksAnother() && jdbc.count(waiting) == sent.size
            }
            changeRole(editor, role)
            holder.commit()
            sent.map { it.get(20, TimeUnit.SECONDS) }
        }
        results.forEach {
            if (role == null) assertError(404, "RESOURCE_NOT_FOUND", it) else assertError(403, "CHANNEL_ACCESS_DENIED", it)
        }
        assertRevisions(1, sources = 0)
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = 2", content))
    }

    @ParameterizedTest
    @ValueSource(strings = ["content_revision_sources", "audit_log", "idempotent_requests"])
    fun `failure of any write leaves nothing`(table: String) {
        val key = randomKey()
        val answer = answer(sampleDraft.toBody())
        val event = if (table == "idempotent_requests") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", save(answer, key = key))
        }
        assertUnsaved()
        save(answer, key = key).json("DraftSaved", 201)
    }

    @Test
    fun `headers and fields are checked`() {
        val drafts = "/api/v1/conversations/$conversation/drafts"
        val valid = """{"messageId":"$channel","contentId":"$content"}"""
        val key = arrayOf("Idempotency-Key", randomKey())
        val headers = key + arrayOf("If-Match", "\"1\"")
        fun assertInvalid(headers: Array<String>, vararg paths: String, path: String = drafts, body: String = valid) =
            assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, *headers, body = body), *paths)
        assertInvalid(key, "If-Match")
        listOf("W/\"1\"", "*", "\"0\"").forEach { assertInvalid(key + arrayOf("If-Match", it), "If-Match") }
        assertInvalid(arrayOf("If-Match", "\"1\""), "Idempotency-Key")
        assertInvalid(headers, "conversationId", path = drafts.replace("$conversation", "1"))
        val wrong = """{"messageId":"1","sceneId":"$channel"}"""
        assertInvalid(headers, "/messageId", "/contentId", "/sceneId", body = wrong)
        assertInvalid(headers, "/sceneId", path = drafts.replace("/drafts", "/scene-drafts"))
    }

    private fun answer(text: String, conversation: UUID = this.conversation) =
        answer(TextEvent.Delta(text), TextEvent.Completed, conversation = conversation)

    private fun answerWithTemplate(vararg events: TextEvent): Pair<UUID, String> {
        val template = UUID.randomUUID()
        jdbc.sql("INSERT INTO prompt_templates (id, channel_id) VALUES (?, ?)").params(template, channel).update()
        jdbc.sql(
            """
            INSERT INTO prompt_template_versions (channel_id, template_id, version, name, body)
            VALUES (?, ?, 1, '이름', '{{주제}} 대본')
            """,
        ).params(channel, template).update()
        text.opening = events.toList()
        val path = "/api/v1/conversations/$conversation/messages"
        val question = """{"template":{"templateId":"$template","version":1,"variables":{"주제":"해저 케이블"}}}"""
        val response = request(port, "POST", path, *session.headers, "Idempotency-Key", randomKey(), body = question)
        return template to answerId(response)
    }

    private fun importDraft(answer: String, format: String = "SCRIPT_DRAFT"): JsonNode {
        val body = mapOf("importedFrom" to "GEMINI", "question" to "질문", "answer" to answer, "format" to format)
        return request(
            port, "POST", "/api/v1/conversations/$conversation/imports", *session.headers, "Idempotency-Key", randomKey(),
            body = Contracts.json.writeValueAsString(body),
        ).json("ImportedTurn", 201)
    }

    /** 공급사가 [events] 로 답한 답변의 ID. */
    private fun answer(vararg events: TextEvent, conversation: UUID = this.conversation): String {
        text.opening = events.toList()
        return answerId(sendMessage(port, session, conversation))
    }

    private fun answerId(sent: HttpResponse<String>): String {
        assertEquals(200, sent.statusCode(), sent.body())
        return readEvents(sent.body()).last().second!!.at("/message/messageId").asString()
    }

    /** [scene] 이 있으면 그 장면만 바꾼다. */
    private fun save(
        message: Any,
        version: Int = 1,
        scene: Any? = null,
        content: UUID = this.content,
        conversation: UUID = this.conversation,
        session: TestSession = this.session,
        key: String = randomKey(),
        draft: String? = null,
    ): HttpResponse<String> = request(
        port, "POST", "/api/v1/conversations/$conversation/${if (scene == null) "drafts" else "scene-drafts"}",
        *session.headers, "Idempotency-Key", key, "If-Match", "\"$version\"",
        body = Contracts.json.writeValueAsString(
            buildMap<String, Any> {
                put("messageId", "$message")
                put("contentId", "$content")
                scene?.let { put("sceneId", "$it") }
                draft?.let { put("draft", Contracts.json.readTree(it)) }
            },
        ),
    )

    private fun revision(no: Int): JsonNode =
        request(port, "GET", "/api/v1/contents/$content/revisions/$no", *session.headers).json("Revision")

    private fun JsonNode.toDraft() = RevisionDraft(
        this["title"].asString(),
        this["scenes"].values().map {
            SceneDraft(
                it["durationMs"].asInt(), it["narration"].asString(), it["caption"].asString(),
                it["imagePrompt"].stringValue(null), it["videoPrompt"].stringValue(null),
            )
        },
    )

    /** 검수를 기다리게 만들고 승인한다. 상태를 바꾸는 API 는 아직 없다. */
    private fun approve(revision: JsonNode): JsonNode {
        jdbc.setContentState(content, ContentState.AWAITING_SCRIPT_REVIEW)
        return decide(revision).json("Approval", 201)
    }

    private fun decide(revision: JsonNode) = decideScript(
        port, session, revision["revisionId"].asString(),
        Contracts.json.writeValueAsString(
            mapOf(
                "decision" to "APPROVE", "subjectVersion" to revision["revisionNo"].asInt(),
                "subjectHash" to revision["scriptSubjectHash"].asString(),
            ),
        ),
    )

    private fun effective(revision: JsonNode): String? =
        request(port, "GET", "/api/v1/revisions/${revision["revisionId"].asString()}/script-approvals", *session.headers)
            .json("ScriptApprovalHistory")["effectiveApprovalId"].stringValue(null)

    private fun member(role: String): TestUser = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }

    /** [role] 이 null 이면 채널에서 뺀다. */
    private fun changeRole(user: TestUser, role: String?) {
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, user.id).update()
        if (role != null) jdbc.addMember(channel, user, role)
    }

    private fun sceneFields(vararg names: String) = names.map { "/answer/$it" }.toTypedArray()

    private fun assertRefused(response: HttpResponse<String>, vararg paths: String) =
        assertError(422, "UNPROCESSABLE_REQUEST", response, *paths)

    private fun assertRevisions(expected: Int, sources: Int = expected) {
        assertEquals(expected, jdbc.count("content_revisions WHERE channel_id = ?", channel))
        assertEquals(sources, jdbc.count("content_revision_sources WHERE channel_id = ?", channel))
        assertEquals(expected, jdbc.count("audit_log WHERE action = 'CONTENT_REVISION_CREATED' AND channel_id = ?", channel))
    }

    private fun assertUnsaved() {
        assertRevisions(0)
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = 1", content))
    }
}
