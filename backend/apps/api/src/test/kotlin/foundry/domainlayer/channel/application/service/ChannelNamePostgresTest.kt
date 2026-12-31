package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.global.idempotency.requestHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.randomKey
import foundry.support.randomSlug
import foundry.support.request
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 채널의 표시 이름(#156). 형식은 `ChannelRequestTest`, DB 제약과 이전 schema 는 `PostgresMigrationTest` 가 본다. */
@PostgresApiTest
class ChannelNamePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession

    @BeforeEach
    fun login() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
    }

    @Test
    fun `names are answered and stored as sent`() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val flag = "\uD83C\uDDF0\uD83C\uDDF7"
        val names = listOf("오늘의 과학", " 앞뒤  공백 ", "$family 가족", "$flag 한국", "\uD83C\uDFAC".repeat(100))
        val created = names.map { create(name = it).json("Channel", 201) }
        assertEquals(names, created.map { it.name })
        assertEquals(names, created.map { storedName(it.id) })
        assertEquals(created.toSet(), listed().toSet(), "만들 때와 같은 채널이 목록에 나온다")

        val twins = List(2) { create(name = "같은 이름").json("Channel", 201) }
        assertEquals(listOf("같은 이름", "같은 이름"), twins.map { it.name })
    }

    /** 이름을 모르는 화면과 이전 버전이 보내고 저장한 것을 그대로 받는다. */
    @Test
    fun `requests and rows without a name use the slug`() {
        val created = listOf(emptyMap(), mapOf("name" to null)).map { more ->
            val (key, slug) = randomKey() to randomSlug()
            val channel = create(slug, key, more).json("Channel", 201)
            assertEquals(slug, channel.name)
            assertEquals(slug, storedName(channel.id))
            val hash = jdbc.sql("SELECT request_hash FROM idempotent_requests WHERE actor_id = ? AND idempotency_key = ?")
                .params(owner.id, key).query(String::class.java).single()
            assertEquals(hashWithoutName(slug), hash)
            channel
        }

        val (previous, slug) = UUID.randomUUID() to randomSlug()
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(previous, slug).update()
        jdbc.addMember(previous, owner, "OWNER")
        val expected = created.associate { it.id to it.name } + (previous to slug)
        assertEquals(expected, listed().associate { it.id to it.name })
    }

    @Test
    fun `response stored without a name is repeated as it is`() {
        val (key, slug) = randomKey() to randomSlug()
        val stored = """{"channelId":"${UUID.randomUUID()}","slug":"$slug","locale":"ko-KR","zoneId":"Asia/Seoul",""" +
            """"createdAt":"2026-12-29T00:00:00Z"}"""
        jdbc.sql(
            """
            INSERT INTO idempotent_requests
                (id, actor_id, operation, idempotency_key, request_hash, response_status, response_body)
            VALUES (?, ?, 'createChannel', ?, ?, 201, ?)
            """,
        ).params(UUID.randomUUID(), owner.id, key, hashWithoutName(slug), stored).update()

        val repeated = create(slug, key)
        repeated.json("Channel", 201)
        assertEquals(stored, repeated.body())
        assertError(409, "IDEMPOTENCY_CONFLICT", create(slug, key, mapOf("name" to "과학")))
        assertEquals(0, jdbc.count("channels WHERE slug = ?", slug))
    }

    @Test
    fun `owner changes only the name`() {
        val before = create(name = "과학").json("Channel", 201)
        val members = members(before.id)
        // 같은 이름을 다시 보내도 응답은 같고 기록은 늘지 않는다
        val after = List(2) { rename(before.id, "오늘의 과학").json("Channel") }
        after.forEach { assertEquals("오늘의 과학", it.name) }
        fun JsonNode.others() = properties().filter { it.key != "name" }.associate { it.key to it.value }
        after.forEach { assertEquals(before.others(), it.others()) }
        assertEquals("OWNER", after.last()["myRole"].asString())
        assertEquals(after.first(), listed().single())
        assertEquals(members, members(before.id))
        assertEquals(listOf("과학" to "오늘의 과학"), renames(before.id))
    }

    @Test
    fun `only an owner of the channel changes the name`() {
        val channel = create(name = "과학").json("Channel", 201).id
        listOf("VIEWER", "EDITOR", "REVIEWER").forEach { role ->
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
            assertError(403, "CHANNEL_ACCESS_DENIED", rename(channel, "새 이름", member))
        }
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val refused = listOf(channel, UUID.randomUUID()).map { rename(it, "새 이름", stranger) }
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertEquals("과학" to emptyList<Any>(), storedName(channel) to renames(channel))

        // 전역 관리자가 아니어도 그 채널의 OWNER 면 된다
        val another = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "OWNER") }.openSession(port)
        assertEquals("새 이름", rename(channel, "새 이름", another).json("Channel").name)
    }

    /** 서버가 받은 이름을 DB 의 `\S` 가 거절하면 500 이 된다. 보이지 않아도 공백이 아닌 글자는 둘 다 받는다. */
    @Test
    fun `every character the database sees as blank is refused first`() {
        val channel = create().json("Channel", 201).id
        // chr() 는 surrogate 를 받지 않는다
        val codes = "generate_series(1, 65535) n WHERE n NOT BETWEEN 55296 AND 57343"
        val blankInDatabase = jdbc.sql("SELECT chr(n) FROM $codes AND chr(n) !~ '\\S'")
            .query { rs, _ -> rs.getString(1) }.list()
        assertTrue("\u3000" in blankInDatabase, "$blankInDatabase")
        val whiteSpace = (1..0xFFFF).map { it.toChar().toString() }.filter(Regex("(?U)\\s")::matches)
        (blankInDatabase + whiteSpace).toSet().forEach {
            assertError(400, "VALIDATION_FAILED", rename(channel, it), "/name")
        }
        listOf("\u00AD", "\u180E", "\u200B", "\u200D", "\u2060", "\u2800", "\u3164", "\uFEFF").forEach {
            assertEquals(it, rename(channel, it).json("Channel").name)
        }
    }

    /** 순서를 고정한다: 다른 트랜잭션이 바꾸는 중인 이름을 기다렸다가 그 이름에서 이어 바꾼다. */
    @Test
    fun `concurrent changes are recorded as one chain`() {
        val channel = create(name = "처음").json("Channel", 201).id
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeUpdate("UPDATE channels SET name = '중간' WHERE id = '$channel'") }
            val responses = CompletableFuture.supplyAsync { concurrently(2) { rename(channel, "이름 $it") } }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            assertFalse(responses.isDone)
            holder.commit()
            responses.get(20, TimeUnit.SECONDS).forEach { it.json("Channel") }
        }
        val last = storedName(channel)
        val first = listOf("이름 0", "이름 1").single { it != last }
        assertEquals(setOf("중간" to first, first to last), renames(channel).toSet())
    }

    private fun create(name: String): HttpResponse<String> = create(more = mapOf("name" to name))

    private fun create(
        slug: String = randomSlug(),
        key: String = randomKey(),
        more: Map<String, String?> = emptyMap(),
    ): HttpResponse<String> = request(
        port, "POST", "/api/v1/channels", *session.headers, "Idempotency-Key", key,
        body = Contracts.json.writeValueAsString(withoutName(slug) + more),
    )

    private fun rename(channel: UUID, name: String, session: TestSession = this.session): HttpResponse<String> = request(
        port, "PATCH", "/api/v1/channels/$channel", *session.headers,
        body = Contracts.json.writeValueAsString(mapOf("name" to name)),
    )

    private fun listed(): List<JsonNode> =
        request(port, "GET", "/api/v1/channels", *session.headers).json("ChannelPage")["items"].values().toList()

    private val JsonNode.id: UUID get() = UUID.fromString(this["channelId"].asString())

    private val JsonNode.name: String get() = this["name"].asString()

    private fun withoutName(slug: String) = mapOf("slug" to slug, "locale" to "ko-KR", "zoneId" to "Asia/Seoul")

    /** 이름을 모르는 이전 버전이 만들던 요청 해시. */
    private fun hashWithoutName(slug: String) = requestHash("POST", "/api/v1/channels", withoutName(slug))

    private fun storedName(channel: UUID): String =
        jdbc.sql("SELECT name FROM channels WHERE id = ?").param(channel).query(String::class.java).single()

    private fun members(channel: UUID): List<Pair<UUID, String>> =
        jdbc.sql("SELECT user_id, role FROM channel_members WHERE channel_id = ?").param(channel)
            .query { rs, _ -> rs.getObject("user_id", UUID::class.java) to rs.getString("role") }.list()

    /** 감사 기록에 남은 변경의 앞뒤 이름. */
    private fun renames(channel: UUID): List<Pair<String, String>> = jdbc
        .sql(
            """
            SELECT safe_details->>'from' AS before, safe_details->>'to' AS after FROM audit_log
            WHERE channel_id = ? AND entity_id = ? AND actor_id = ?
              AND entity_type = 'CHANNEL' AND action = 'CHANNEL_RENAMED'
            """,
        )
        .params(channel, channel, owner.id)
        .query { rs, _ -> rs.getString("before") to rs.getString("after") }.list()
}
