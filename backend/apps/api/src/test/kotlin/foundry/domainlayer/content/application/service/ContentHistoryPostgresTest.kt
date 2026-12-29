package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.adapter.out.persistence.FIND_CONTENT_HISTORY_SQL
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.OffsetDateTime
import java.util.UUID

private const val SAFE_DETAIL = "planted-safe-detail"

/** 콘텐츠의 제작 과정 조회. P5-06 */
@PostgresApiTest
class ContentHistoryPostgresTest @Autowired constructor(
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
    private lateinit var topic: UUID
    private lateinit var content: UUID

    @BeforeEach
    fun createContent() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        topic = newTopic(port, session, channel)
        content = newContent(port, session, topic)
    }

    @Test
    fun `history goes from the oldest and holds no content`() {
        val revisions = listOf(
            save(expectedVersion = 1),
            save(sampleDraft.withScene(1) { copy(durationMs = 7001) }, expectedVersion = 2),
        )
        addAudit(channel, "CONTENT", content, "2099-01-01T00:00:00Z", action = "SOMETHING_NEW")

        val response = history()
        val items = response.page()["items"].values().toList()
        val expected = listOf("CONTENT_CREATED" to null, REVISION to 1, REVISION to 2, "SOMETHING_NEW" to null)
        assertEquals(expected, items.map { it["type"].asString() to it["revisionNo"].takeUnless(JsonNode::isNull)?.asInt() })
        assertEquals("2099-01-01T00:00:00Z", items.last()["occurredAt"].asString())
        val stored = (listOf(content) + revisions).map { id ->
            jdbc.sql("SELECT id || ' ' || trace_id FROM audit_log WHERE entity_id = ? ORDER BY created_at LIMIT 1")
                .param(id).query(String::class.java).single()
        }
        assertEquals(stored, items.take(3).map { "${it["eventId"].asString()} ${it["traceId"].asString()}" })

        val fields = setOf("eventId", "occurredAt", "type", "traceId", "revisionNo")
        items.forEach { assertEquals(fields, it.propertyNames().toSet()) }
        val scene = sampleDraft.scenes.first()
        listOf(sampleDraft.title, scene.narration, scene.imagePrompt, SAFE_DETAIL, "${owner.id}").forEach {
            assertFalse(checkNotNull(it) in response.body(), it)
        }
    }

    /** 같은 시각의 기록이 쪽의 경계에 걸쳐도 빠지거나 겹치지 않아야 한다. */
    @Test
    fun `pages have no gaps or repeats within one instant`() {
        val revision = save(expectedVersion = 1)
        val time = "2026-01-01T00:00:00.123456Z"
        val sameTime = List(3) { addAudit(channel, "CONTENT", content, time) } +
            List(3) { addAudit(channel, "CONTENT_REVISION", revision, time) }
        val before = addAudit(channel, "CONTENT", content, "2026-01-01T00:00:00.123455Z")

        val pages = generateSequence(history("?limit=2").page()) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { history("?limit=2&cursor=${it.asString()}").page() }
        }.toList()
        assertEquals(listOf(2, 2, 2, 2, 1), pages.map { it["items"].size() })
        val seen = pages.flatMap { it.eventIds() }
        // UUID.compareTo 는 부호 있는 비교라 PostgreSQL 의 순서와 다르다
        assertEquals(listOf("$before") + sameTime.map { "$it" }.sorted(), seen.take(7))
        assertEquals(seen.size, seen.toSet().size)
        assertEquals(seen, history().page().eventIds())
        assertTrue(history("?limit=9").page()["nextCursor"].isNull, "남은 기록이 없으면 null 이다")
    }

    @Test
    fun `records of other contents and channels are left out`() {
        val revision = save(expectedVersion = 1)
        val expected = history().page().eventIds()
        val sibling = newContent(port, session, topic)
        save(content = sibling, expectedVersion = 1)

        // 같은 ID 를 가리켜도 다른 채널의 기록이면 보이지 않는다
        val other = newChannel(port, session)
        addAudit(other, "CONTENT", content)
        addAudit(other, "CONTENT_REVISION", revision)
        addAudit(null, "CONTENT", content)
        addAudit(channel, "JOB", content)
        assertEquals(2, expected.size)
        assertEquals(expected, history().page().eventIds())
    }

    /** P1-15. 관리자여도 멤버가 아니면 남의 콘텐츠와 없는 콘텐츠를 구분할 수 없다. */
    @Test
    fun `only members read and others see a missing content`() {
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val responses = listOf(history(session = stranger), history(session = stranger, content = UUID.randomUUID()))
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)

        val viewer = jdbc.addUser(passwords)
        jdbc.addMember(channel, viewer, "VIEWER")
        assertEquals(1, history(session = viewer.openSession(port)).page()["items"].size())
    }

    @Test
    fun `content without records has an empty history`() {
        val bare = UUID.randomUUID()
        jdbc.sql("INSERT INTO contents (id, channel_id, topic_id, state) VALUES (?, ?, ?, 'DRAFT')")
            .params(bare, channel, topic).update()
        val page = history(content = bare).page()
        assertEquals(0, page["items"].size())
        assertTrue(page["nextCursor"].isNull)
    }

    @ParameterizedTest
    @CsvSource(
        "cursor, ?cursor=1",
        "cursor, ?cursor=1_00000000-0000-0000-0000-00000000000g",
        "limit, ?limit=0",
        "limit, ?limit=101",
    )
    fun `malformed query is rejected`(field: String, query: String) =
        assertError(400, "VALIDATION_FAILED", history(query), field)

    @Test
    fun `malformed content id is rejected`() = assertError(
        400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/contents/1/history", *session.headers), "contentId",
    )

    /** 감사 기록이 쌓여도 이 콘텐츠의 행만 읽는다. 채운 행은 되돌린다. */
    @Test
    fun `history uses the entity index`() {
        save(expectedVersion = 1)
        val plan = transaction.execute { status ->
            status.setRollbackOnly()
            jdbc.sql(
                """
                INSERT INTO audit_log (id, channel_id, action, entity_type, entity_id, trace_id)
                SELECT gen_random_uuid(), ?, 'FILLER', type, gen_random_uuid(), 'filler'
                FROM generate_series(1, 5000), (VALUES ('CONTENT'), ('CONTENT_REVISION')) t (type)
                """,
            ).param(channel).update()
            jdbc.sql("ANALYZE audit_log").update()
            jdbc.sql("EXPLAIN $FIND_CONTENT_HISTORY_SQL")
                .param("channelId", channel).param("contentId", content)
                .param("afterCreatedAt", OffsetDateTime.parse("2026-01-01T00:00:00Z")).param("afterId", UUID(0, 0))
                .param("limit", 21)
                .query(String::class.java).list().joinToString("\n")
        }
        assertEquals(2, Regex("audit_log_entity_idx").findAll(plan).count(), plan)
        assertFalse("Seq Scan on audit_log" in plan, plan)
    }

    /** 저장한 revision 의 ID. */
    private fun save(draft: RevisionDraft = sampleDraft, expectedVersion: Int, content: UUID = this.content): UUID {
        val saved = transaction.execute {
            contents.addRevision(channel, content, expectedVersion, draft, owner.id, "trace-${UUID.randomUUID()}")
        }
        return checkNotNull(saved.currentRevision).id
    }

    /** 넣은 기록의 ID. */
    private fun addAudit(
        channel: UUID?,
        entityType: String,
        entityId: UUID,
        createdAt: String = "2026-06-01T00:00:00Z",
        action: String = "PLANTED",
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO audit_log
                (id, actor_id, channel_id, action, entity_type, entity_id, trace_id, safe_details, created_at)
            VALUES (?, ?, ?, ?, ?, ?, 'planted', jsonb_build_object('note', ?), CAST(? AS timestamptz))
            """,
        ).params(listOf(id, owner.id, channel, action, entityType, entityId, SAFE_DETAIL, createdAt)).update()
        return id
    }

    private fun history(query: String = "", session: TestSession = this.session, content: UUID = this.content) =
        request(port, "GET", "/api/v1/contents/$content/history$query", *session.headers)

    private fun HttpResponse<String>.page(): JsonNode {
        assertEquals(200, statusCode(), body())
        val body = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ContentHistoryPage"), body))
        return body
    }

    private fun JsonNode.eventIds() = this["items"].values().map { it["eventId"].asString() }

    private companion object {
        const val REVISION = "CONTENT_REVISION_CREATED"
    }
}
