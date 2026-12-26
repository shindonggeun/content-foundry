package foundry

import foundry.application.auth.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.createContent
import foundry.support.createTopic
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/** 주제 등록과 콘텐츠 생성, 조회. P1-12, P1-15 의 콘텐츠 부분, P1-23 */
@PostgresApiTest
class TopicContentPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private val key = randomKey()

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `topic is stored as it was written`() {
        // 이모지는 UTF-16 으로 두 글자지만 한 자로 센다. 길이 상한에서도 VARCHAR 를 넘지 않는다
        val (title, brief) = "😀".repeat(200) to "가\n".repeat(2000)
        val topic = createTopic(port, session, channel, key, title, brief).created("Topic")
        assertEquals(listOf("$channel", title, brief, "TRIAGED"), topic.strings("channelId", "title", "brief", "status"))
        assertEquals(1, jdbc.count("topics WHERE channel_id = ? AND title = ? AND brief = ?", channel, title, brief))
        assertAudited("TOPIC_CREATED", "TOPIC", topic["topicId"].asString())

        assertTrue(createTopic(port, session, channel).created("Topic")["brief"].isNull)
        assertCommitted(topics = 2)
    }

    @Test
    fun `content starts as a draft without a revision`() {
        val topic = newTopic(port, session, channel)
        val response = createContent(port, session, topic)
        val content = response.created("Content")
        val id = content["contentId"].asString()
        assertEquals("/api/v1/contents/$id", response.headers().firstValue("Location").orElseThrow())
        assertEquals(listOf("$channel", "DRAFT"), content.strings("channelId", "state"))
        assertEquals("$topic", content.at("/topic/topicId").asString())
        assertEquals(1, content["version"].asInt())
        assertTrue(content["currentRevision"].isNull)
        assertAudited("CONTENT_CREATED", "CONTENT", id)

        val detail = get("/api/v1/contents/$id")
        assertEquals(content, detail.ok("Content"))
        assertEquals("\"1\"", detail.headers().firstValue("ETag").orElseThrow())
        assertError(404, "RESOURCE_NOT_FOUND", get("/api/v1/contents/$id/revisions/1"))
    }

    @Test
    fun `same key returns the first response and another body is a conflict`() {
        val topic = createTopic(port, session, channel, key)
        assertEquals(topic.body(), createTopic(port, session, channel, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", createTopic(port, session, channel, key, title = "다른 제목"))
        assertError(409, "IDEMPOTENCY_CONFLICT", createTopic(port, session, channel, key, brief = "설명"))

        // 요청 종류가 달라 같은 키를 다시 쓸 수 있다
        val topicId = UUID.fromString(topic.created("Topic")["topicId"].asString())
        val content = createContent(port, session, topicId, key)
        jdbc.sql("UPDATE contents SET state = 'CANCELLED', version = 2 WHERE channel_id = ?").param(channel).update()
        val again = createContent(port, session, topicId, key)
        assertEquals(content.created("Content"), again.created("Content"))
        assertEquals(content.headers().firstValue("Location"), again.headers().firstValue("Location"))
        assertCommitted(topics = 1, contents = 1)

        // 경로의 주제가 다르면 다른 요청이다
        assertError(409, "IDEMPOTENCY_CONFLICT", createContent(port, session, newTopic(port, session, channel), key))
        assertCommitted(topics = 2, contents = 1)
    }

    @Test
    fun `another key makes another content of the same topic`() {
        val topic = newTopic(port, session, channel)
        assertNotEquals(newContent(port, session, topic), newContent(port, session, topic))
        assertCommitted(topics = 1, contents = 2)
    }

    @Test
    fun `concurrent requests with one key commit once`() {
        // 연결 풀(4)보다 많이 보낸다
        val topics = concurrently(8) { createTopic(port, session, channel, key) }.map { it.created("Topic") }
        assertEquals(1, topics.toSet().size)
        val topic = topics.first()["topicId"].asString()
        val contents = concurrently(8) { createContent(port, session, topic, key) }.map { it.created("Content") }
        assertEquals(1, contents.toSet().size)
        assertCommitted(topics = 1, contents = 1)
    }

    /** P1-23. 행을 쓴 직후 실패시켜, 그 행과 앞에서 쓴 행이 함께 사라지는지 본다. */
    @ParameterizedTest
    @CsvSource(
        "INSERT, idempotent_requests",
        "INSERT, topics",
        "INSERT, contents",
        "INSERT, audit_log",
        // 응답을 저장하는 마지막 쓰기
        "UPDATE, idempotent_requests",
    )
    fun `failure of any write leaves nothing and the key can be reused`(event: String, table: String) {
        val failing = "NEW.channel_id = '$channel'"
        if (table != "contents") {
            jdbc.whileFailing(event, table, failing) {
                assertError(500, "INTERNAL_ERROR", createTopic(port, session, channel, key))
            }
            assertCommitted()
        }
        val topic = createTopic(port, session, channel, key).created("Topic")["topicId"].asString()
        if (table != "topics") {
            jdbc.whileFailing(event, table, failing) {
                assertError(500, "INTERNAL_ERROR", createContent(port, session, topic, key))
            }
            assertCommitted(topics = 1)
        }
        createContent(port, session, topic, key).created("Content")
        assertCommitted(topics = 1, contents = 1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["HOLD", "REJECTED"])
    fun `held or rejected topic takes no content`(status: String) {
        val topic = newTopic(port, session, channel)
        setTopicStatus(topic, status)
        assertError(422, "UNPROCESSABLE_REQUEST", createContent(port, session, topic, key), "/topicId")
        assertCommitted(topics = 1)
        setTopicStatus(topic, "TRIAGED")
        createContent(port, session, topic, key).created("Content")
    }

    /** P1-15. 관리자여도 멤버가 아니면 남의 자원과 없는 자원을 구분할 수 없다. */
    @Test
    fun `other channels and their contents look like missing ones`() {
        val topic = newTopic(port, session, channel)
        val content = newContent(port, session, topic)
        val stranger = jdbc.addUser(passwords, admin = true)
        val theirs = stranger.openSession(port)

        val responses = listOf(Triple(channel, topic, content), Triple(randomId(), randomId(), randomId()))
            .flatMap { (channel, topic, content) ->
                listOf(
                    createTopic(port, theirs, channel),
                    createContent(port, theirs, topic),
                    get("/api/v1/channels/$channel/contents", theirs),
                    get("/api/v1/contents/$content", theirs),
                    get("/api/v1/contents/$content/revisions/1", theirs),
                )
            }
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
        assertCommitted(topics = 1, contents = 1)
        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ?", stranger.id))
    }

    @ParameterizedTest
    @CsvSource("VIEWER, false", "EDITOR, true", "REVIEWER, true")
    fun `role decides who writes and every member reads`(role: String, writes: Boolean) {
        val topic = newTopic(port, session, channel)
        val content = newContent(port, session, topic)
        val member = jdbc.addUser(passwords)
        jdbc.addMember(channel, member, role)
        val theirs = member.openSession(port)

        val responses = listOf(createTopic(port, theirs, channel), createContent(port, theirs, topic))
        responses.forEach {
            if (writes) assertEquals(201, it.statusCode(), it.body()) else assertError(403, "CHANNEL_ACCESS_DENIED", it)
        }
        val expected = if (writes) 2 else 1
        assertCommitted(topics = expected, contents = expected)
        assertEquals("$content", get("/api/v1/contents/$content", theirs).ok("Content")["contentId"].asString())
        assertEquals(expected, list(session = theirs)["items"].size())
    }

    /** 저장된 응답이 있어도 권한을 먼저 본다. */
    @Test
    fun `lost permission hides the stored response`() {
        val topic = createTopic(port, session, channel, key).created("Topic")["topicId"].asString()
        createContent(port, session, topic, key).created("Content")
        fun again() = listOf(createTopic(port, session, channel, key), createContent(port, session, topic, key))

        jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ?").param(channel).update()
        again().forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it) }
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ?").param(channel).update()
        again().forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertCommitted(topics = 1, contents = 1)
    }

    /** 만든 시각이 같으면 ID 로 가른다. 쪽의 경계가 같은 시각 안에 있어도 빠지거나 겹치지 않아야 한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `pages go from the newest without gaps or repeats`(sameTime: Boolean) {
        val topic = newTopic(port, session, channel)
        val created = List(5) { newContent(port, session, topic) }
        newChannel(port, session).let { newContent(port, session, newTopic(port, session, it)) }
        if (sameTime) {
            jdbc.sql("UPDATE contents SET created_at = '2026-12-25T00:00:00.123456Z' WHERE channel_id = ?")
                .param(channel).update()
        }

        val pages = generateSequence(list("?limit=2")) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { list("?limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        val seen = pages.flatMap { it.contentIds() }
        // UUID.compareTo 는 부호 있는 비교라 PostgreSQL 의 순서와 다르다
        assertEquals(if (sameTime) created.map { "$it" }.sortedDescending() else created.reversed().map { "$it" }, seen)
        assertTrue(list("?limit=5")["nextCursor"].isNull, "남은 콘텐츠가 없으면 null 이다")
        assertEquals(seen, list().contentIds())
    }

    @Test
    fun `list is filtered by state`() {
        val topic = newTopic(port, session, channel)
        val ids = List(3) { newContent(port, session, topic) }
        jdbc.sql("UPDATE contents SET state = 'BLOCKED' WHERE id = ?").param(ids[1]).update()
        assertEquals(listOf(ids[2], ids[0]).map { "$it" }, list("?state=DRAFT").contentIds())
        assertEquals(listOf("${ids[1]}"), list("?state=BLOCKED").contentIds())
        assertEquals(emptyList<String>(), list("?state=PUBLISHED").contentIds())

        val first = list("?state=DRAFT&limit=1")
        val next = list("?state=DRAFT&limit=1&cursor=${first["nextCursor"].asString()}")
        assertEquals(listOf("${ids[0]}"), next.contentIds())
        assertTrue(next["nextCursor"].isNull)
    }

    private fun randomId(): UUID = UUID.randomUUID()

    private fun setTopicStatus(topic: UUID, status: String) {
        jdbc.sql("UPDATE topics SET status = ? WHERE id = ?").params(status, topic).update()
    }

    private fun get(path: String, session: TestSession = this.session) = request(port, "GET", path, *session.headers)

    private fun list(query: String = "", session: TestSession = this.session): JsonNode =
        get("/api/v1/channels/$channel/contents$query", session).ok("ContentPage")

    private fun JsonNode.contentIds() = this["items"].values().map { it["contentId"].asString() }

    private fun JsonNode.strings(vararg names: String) = names.map { this[it].asString() }

    private fun HttpResponse<String>.created(schema: String) = read(201, schema)

    private fun HttpResponse<String>.ok(schema: String) = read(200, schema)

    private fun HttpResponse<String>.read(status: Int, schema: String): JsonNode {
        assertEquals(status, statusCode(), body())
        val body = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
        return body
    }

    private fun assertAudited(action: String, type: String, id: String) = assertEquals(
        1,
        jdbc.count(
            "audit_log WHERE action = ? AND entity_type = ? AND entity_id = CAST(? AS uuid) AND actor_id = ? AND channel_id = ?",
            action, type, id, owner.id, channel,
        ),
    )

    /** 이 채널에 커밋된 행. 주제와 콘텐츠마다 감사와 멱등 기록이 하나씩 있다. */
    private fun assertCommitted(topics: Int = 0, contents: Int = 0) {
        val expected = mapOf(
            "topics WHERE channel_id = ?" to topics,
            "contents WHERE channel_id = ?" to contents,
            "audit_log WHERE channel_id = ? AND action = 'TOPIC_CREATED'" to topics,
            "audit_log WHERE channel_id = ? AND action = 'CONTENT_CREATED'" to contents,
            "idempotent_requests WHERE channel_id = ? AND operation = 'createTopic' AND response_status = 201" to topics,
            "idempotent_requests WHERE channel_id = ? AND operation = 'createContent' AND response_status = 201" to contents,
            "idempotent_requests WHERE channel_id = ?" to topics + contents,
        )
        assertEquals(expected, expected.mapValues { (sql, _) -> jdbc.count(sql, channel) })
    }
}
