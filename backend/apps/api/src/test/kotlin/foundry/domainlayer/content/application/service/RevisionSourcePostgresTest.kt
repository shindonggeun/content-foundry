package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSource
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.count
import foundry.support.editContent
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newConversation
import foundry.support.newTopic
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.toBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.util.UUID

/** 새 대화에 질문과 끝난 답변을 넣는다. 공급사는 부르지 않는다. */
internal fun JdbcClient.answerOf(port: Int, session: TestSession, channel: UUID): RevisionSource {
    val conversation = newConversation(port, session, channel)
    val answer = UUID.randomUUID()
    sql(
        """
        INSERT INTO conversation_messages
            (id, channel_id, conversation_id, seq, role, body, state, provider, model, omitted_messages, finished_at)
        VALUES
            (gen_random_uuid(), :channel, :conversation, 1, 'USER', '질문', NULL, NULL, NULL, NULL, NULL),
            (:answer, :channel, :conversation, 2, 'ASSISTANT', '답', 'COMPLETED', 'CHATGPT', 'gpt-test-1', 0, now())
        """,
    ).param("channel", channel).param("conversation", conversation).param("answer", answer).update()
    return RevisionSource(conversation, answer, provider = "CHATGPT", model = "gpt-test-1")
}

/** P2-19: 대화의 답변으로 만든 revision 의 출처. 서비스를 직접 부른다. 답변을 고르는 API 는 `DraftPostgresTest` 가 본다. */
@PostgresApiTest
class RevisionSourcePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val contents: ContentService,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var content: UUID
    private lateinit var source: RevisionSource

    @BeforeEach
    fun createContent() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        content = newContent(port, session, newTopic(port, session, channel))
        source = answerOf(channel)
    }

    @Test
    fun `answer is recorded with the revision it made`() {
        val template = UUID.randomUUID()
        save(source = source.copy(templateId = template, templateVersion = 3))
        val saved = savedSource(1)
        assertEquals("${source.conversationId}", saved["conversationId"].asString())
        assertEquals("${source.messageId}", saved["messageId"].asString())
        assertEquals(listOf("$template", "3"), saved["template"].values().map { it.asString() })
        assertEquals(listOf("CHATGPT", "gpt-test-1"), listOf(saved["provider"], saved["model"]).map { it.asString() })
        assertTrue(saved["sceneSeq"].isNull && saved["importedFrom"].isNull)
    }

    @Test
    fun `imported answer names only its service`() {
        save(source = source.copy(provider = null, model = null, importedFrom = "GEMINI"))
        val saved = savedSource(1)
        assertEquals("GEMINI", saved["importedFrom"].asString())
        listOf("provider", "model", "template", "sceneSeq").forEach { assertTrue(saved[it].isNull, it) }
    }

    /** 저장한 답변의 revision 을 편집해도 앞 revision 의 출처는 그대로고 새 revision 으로 이어지지 않는다. */
    @Test
    fun `direct edit has no source`() {
        save(source = source)
        val edited = sampleDraft.copy(title = "고친 제목").toBody()
        assertEquals(200, editContent(port, session, content, edited, ifMatch = "\"2\"").statusCode())
        assertTrue(savedSource(2).isNull)
        assertEquals("${source.messageId}", savedSource(1)["messageId"].asString())
        assertSources(1)
    }

    /** 같은 내용을 다른 답변에서 다시 저장해도 revision 과 출처는 처음 것 하나다. */
    @Test
    fun `equal content leaves no source`() {
        save(source = null)
        assertEquals(2, save(expectedVersion = 2, source = source).version)
        assertTrue(savedSource(1).isNull)
        assertSources(0)

        save(sampleDraft.copy(title = "다른 제목"), expectedVersion = 2, source = source)
        save(sampleDraft.copy(title = "다른 제목"), expectedVersion = 3, source = answerOf(channel))
        assertEquals("${source.messageId}", savedSource(2)["messageId"].asString())
        assertSources(1)
    }

    @Test
    fun `replaced scene is recorded by its place`() {
        save(source = source)
        val scene = sampleDraft.scenes[1].copy(caption = "새 자막")
        val updated = transaction.execute {
            contents.replaceScene(channel, content, 2, sceneId(1, seq = 2), scene, owner.id, "trace", answerOf(channel))
        }
        assertEquals(2, updated.currentRevision?.revisionNo)
        assertEquals(2, savedSource(2)["sceneSeq"].asInt())
        assertTrue(savedSource(1)["sceneSeq"].isNull)
        // 같은 장면을 다시 저장하면 revision 도 출처도 생기지 않는다
        transaction.execute {
            contents.replaceScene(channel, content, 3, sceneId(2, seq = 2), scene, owner.id, "trace", source)
        }
        assertSources(2)
    }

    /** 부르는 쪽이 틀려도 다른 채널의 답변이나 다른 대화의 메시지를 출처로 적지 못하고, revision 도 함께 사라진다. */
    @Test
    fun `answer of another channel or conversation cannot be a source`() {
        val foreign = answerOf(newChannel(port, session))
        listOf(foreign, source.copy(messageId = answerOf(channel).messageId)).forEach {
            assertThrows(DataIntegrityViolationException::class.java) { save(source = it) }
        }
        assertEquals(0, jdbc.count("content_revisions WHERE content_id = ?", content))
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = 1", content))
        assertSources(0)
    }

    private fun save(
        draft: RevisionDraft = sampleDraft,
        expectedVersion: Int = 1,
        source: RevisionSource?,
    ): Content = transaction.execute {
        contents.addRevision(channel, content, expectedVersion, draft, owner.id, traceId = "trace", source = source)
    }

    private fun answerOf(channel: UUID) = jdbc.answerOf(port, session, channel)

    private fun revision(no: Int): JsonNode =
        request(port, "GET", "/api/v1/contents/$content/revisions/$no", *session.headers).json("Revision")

    /** 필드가 빠지지 않고 null 로 온다. */
    private fun savedSource(revisionNo: Int): JsonNode = checkNotNull(revision(revisionNo)["source"])

    private fun sceneId(revisionNo: Int, seq: Int): UUID =
        UUID.fromString(revision(revisionNo)["scenes"][seq - 1]["sceneId"].asString())

    private fun assertSources(expected: Int) = assertEquals(
        expected,
        jdbc.count("content_revision_sources s JOIN content_revisions r ON r.id = s.revision_id WHERE r.content_id = ?", content),
    )
}
