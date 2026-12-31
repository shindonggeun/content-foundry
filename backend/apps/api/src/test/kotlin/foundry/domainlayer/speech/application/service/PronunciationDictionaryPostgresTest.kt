package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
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
import foundry.support.newChannel
import foundry.support.request
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 채널의 발음 사전 API(P3-30). DB 제약은 [NarrationTablesPostgresTest], 줄 계획이 읽는 것은 [NarrationPlanPostgresTest] 가 본다. */
@PostgresApiTest
@ExtendWith(OutputCaptureExtension::class)
class PronunciationDictionaryPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val dictionaries: PronunciationDictionaryStore,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    /** 이름순이 아니다. 저장한 순서를 지키는지 본다. */
    private val api = listOf("Kafka" to "카프카", "API" to "에이피아이")
    private val edited = listOf("API" to "에이피")

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    /** 저장한 적이 없는 것과 처음 저장한 것을 버전 0 과 1 로 구분한다. */
    @Test
    fun `dictionary starts empty and adds a version for each change`() {
        val empty = get().dictionary(version = 0)
        assertTrue(empty["updatedAt"].isNull)
        assertEquals("[]", empty["entries"].toString())
        assertEquals(empty, put(0, emptyList()).dictionary(version = 0), "빈 채널을 비워도 아무것도 쓰지 않는다")
        assertCommitted(versions = 0)

        val saved = put(0, api).dictionary(version = 1)
        assertEquals("""[{"written":"Kafka","spoken":"카프카"},{"written":"API","spoken":"에이피아이"}]""", saved["entries"].toString())
        assertFalse(saved["updatedAt"].isNull)
        assertEquals(saved, get().dictionary(version = 1))
        assertEquals(saved, put(1, api).dictionary(version = 1), "같은 값은 버전을 올리지 않는다")
        assertCommitted(versions = 1)

        assertEquals("Kafka", put(1, api.reversed()).dictionary(version = 2)["entries"].last()["written"].asString(), "순서도 값이다")
        put(2, edited).dictionary(version = 3)
        assertEquals("[]", put(3, emptyList()).dictionary(version = 4)["entries"].toString())
        assertCommitted(versions = 4)
        val kept = jdbc.sql("SELECT entries = CAST(? AS jsonb) FROM pronunciation_dictionaries WHERE channel_id = ? AND version = 1")
            .params(saved["entries"].toString(), channel).query(Boolean::class.java).single()
        assertTrue(kept, "앞 버전은 그대로다")
    }

    @Test
    fun `unchanged dictionary answers 304`() {
        put(0, api).dictionary(version = 1)
        val cached = request(port, "GET", path(), *session.headers, "If-None-Match", "\"1\"")
        assertEquals(304 to "", cached.statusCode() to cached.body())
        request(port, "GET", path(), *session.headers, "If-None-Match", "\"0\"").dictionary(version = 1)
    }

    @Test
    fun `a save based on another version conflicts`() {
        assertError(409, "VERSION_CONFLICT", put(1, api))
        put(0, api).dictionary(version = 1)
        // 지금 값과 같아도 읽은 버전이 다르면 충돌이다
        listOf(put(0, edited), put(2, edited), put(0, api)).forEach { assertError(409, "VERSION_CONFLICT", it) }
        val missing = request(port, "PUT", path(), *session.headers, body = body(edited))
        assertError(400, "VALIDATION_FAILED", missing, "If-Match")
        assertCommitted(versions = 1)
    }

    @Test
    fun `one of several concurrent saves wins`() {
        val answers = concurrently(3) { put(0, listOf("API" to "읽기 $it")) }
        assertEquals(listOf(200, 409, 409), answers.map { it.statusCode() }.sorted())
        answers.filter { it.statusCode() == 409 }.forEach { assertError(409, "VERSION_CONFLICT", it) }
        assertEquals(answers.single { it.statusCode() == 200 }.dictionary(version = 1), get().dictionary(version = 1))
        assertCommitted(versions = 1)
    }

    /** 순서를 고정한다: 현재 버전을 읽은 뒤 같은 버전을 쓰는 다른 트랜잭션을 만나면 그 결과를 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `save waits for the transaction that writes the same version`(commits: Boolean) {
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeUpdate(insertFirst("[]")) }
            val response = CompletableFuture.supplyAsync { put(0, api) }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            assertFalse(response.isDone)

            if (commits) holder.commit() else holder.rollback()
            val saved = response.get(20, TimeUnit.SECONDS)
            if (commits) assertError(409, "VERSION_CONFLICT", saved) else saved.dictionary(version = 1)
        }
        assertCommitted(versions = 1, saves = if (commits) 0 else 1)
    }

    @Test
    fun `members read and only the owner saves`() {
        put(0, api).dictionary(version = 1)
        listOf("VIEWER", "EDITOR", "REVIEWER").forEach { role ->
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
            get(member).dictionary(version = 1)
            assertError(403, "CHANNEL_ACCESS_DENIED", put(1, edited, member))
        }
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val refused = listOf(channel, UUID.randomUUID()).flatMap { listOf(get(stranger, it), put(1, edited, stranger, it)) }
        refused.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertCommitted(versions = 1)
        // 다른 채널은 따로 센다
        assertEquals("[]", get(channel = newChannel(port, session)).dictionary(version = 0)["entries"].toString())
    }

    @Test
    fun `every broken entry is named`() {
        val (length, letters, nfc) = listOf("1~1000자여야 합니다", "공백만 있거나 쓸 수 없는 문자가 있습니다", "NFC 로 정규화한 글자여야 합니다")
        val bad = listOf(
            "" to length, "\uD83D\uDE00".repeat(1001) to length, "\u3000" to letters, "가\n나" to letters, "가\u202E나" to letters,
            "가\uDB40\uDC41" to letters, "\u1100\u1161" to nfc,
        )
        val entries = bad.flatMapIndexed { index, (text, _) -> listOf(text to "읽기", "표기 $index" to text) }
        val expected = bad.flatMapIndexed { index, (_, reason) ->
            listOf("/entries/${index * 2}/written" to reason, "/entries/${index * 2 + 1}/spoken" to reason)
        }
        assertEquals(expected, put(0, entries).problems())
        // 표기가 같으면 읽기가 같아도 받지 않는다. 대소문자가 다르면 다른 표기다
        val repeated = "앞의 항목과 표기가 같습니다"
        assertEquals(
            listOf("/entries/2/written" to repeated, "/entries/4/written" to repeated),
            put(0, api + listOf("API" to "에이피아이", "api" to "에이피아이", "API" to "에이피")).problems(),
        )
        assertCommitted(versions = 0)
        // 1000 은 UTF-16 길이가 아니라 글자 수다
        val longest = "\uD83D\uDE00".repeat(1000)
        assertEquals(longest, put(0, listOf(longest to longest)).dictionary(version = 1)["entries"][0]["spoken"].asString())
    }

    @Test
    fun `a body of another shape is refused`() {
        val cases = mapOf(
            "{}" to listOf("/entries"),
            """{"entries":null}""" to listOf("/entries"),
            """{"entries":{"API":"에이피아이"}}""" to listOf("/entries"),
            """{"entries":[],"version":0}""" to listOf("/version"),
            """{"entries":["API",{"written":"API"},{"written":1,"spoken":null,"note":"가"}]}""" to
                listOf("/entries/0", "/entries/1/spoken", "/entries/2/note", "/entries/2/written", "/entries/2/spoken"),
            "[]" to listOf(""),
        )
        cases.forEach { (body, paths) -> assertEquals(paths, send(0, body).problems().map { it.first }, body) }
        assertCommitted(versions = 0)
    }

    @Test
    fun `up to 500 entries in 64 KiB are saved`() {
        assertEquals(500, put(0, entries(500)).dictionary(version = 1)["entries"].size())
        assertEquals(listOf("/entries" to "500개까지 저장합니다"), put(1, entries(501)).problems())
        assertEquals(100, put(1, entries(500) { " " }).problems().size, "틀린 곳은 100개까지 답한다")
        // 항목마다의 한도 안이어도 본문이 먼저 넘친다
        assertEquals(listOf("" to "본문은 65536바이트까지입니다"), put(1, entries(500) { "가".repeat(40) }).problems())
        assertCommitted(versions = 1)
    }

    /**
     * 앱을 거치지 않고 넣은 사전으로 읽지 않는다. 행은 고칠 수 없으므로 새 버전을 저장해 벗어난다.
     * 조회는 저장된 그대로 답해 무엇이 틀렸는지와 If-Match 로 보낼 버전을 알려 준다.
     */
    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"written":"API","spoken":"에이피"},{"written":"API","spoken":"에이"}""", """{"written":"API","spoken":" "}""",
            """{"written":1}""", "null",
        ],
    )
    fun `a stored dictionary that breaks the rules is replaced by saving`(entries: String) {
        jdbc.sql(insertFirst("[$entries]")).update()
        assertThrows(IllegalArgumentException::class.java) { dictionaries.findLatest(channel)?.dictionary }
        val broken = get()
        assertEquals(200 to "\"1\"", broken.statusCode() to broken.headers().firstValue("ETag").orElse(null))
        fun text(entry: JsonNode, name: String) = entry.path(name).stringValue("")
        assertEquals(
            Contracts.json.readTree("[$entries]").values().map { text(it, "written") to text(it, "spoken") },
            Contracts.json.readTree(broken.body())["entries"].values().map { text(it, "written") to text(it, "spoken") },
        )
        put(1, api).dictionary(version = 2)
        assertEquals(api, dictionaries.findLatest(channel)?.dictionary?.entries?.map { it.written to it.spoken })
    }

    @Test
    fun `failed audit record leaves no version`() {
        val mine = "NEW.actor_id = '${owner.id}' AND NEW.action = 'PRONUNCIATION_DICTIONARY_CHANGED'"
        jdbc.whileFailing("INSERT", "audit_log", mine) { assertError(500, "INTERNAL_ERROR", put(0, api)) }
        assertCommitted(versions = 0)
        put(0, api).dictionary(version = 1)
        assertCommitted(versions = 1)
    }

    /** PostgreSQL 은 제약이 거절한 행을 오류에 붙인다. 드라이버 설정이 뺀다. */
    @Test
    fun `entries stay out of the log and the audit record`(output: CapturedOutput) {
        val secret = listOf("비밀 표기" to "비밀 읽기")
        val name = "refuse_${UUID.randomUUID().toString().replace("-", "")}"
        jdbc.sql("ALTER TABLE pronunciation_dictionaries ADD CONSTRAINT $name CHECK (channel_id <> '$channel') NOT VALID").update()
        try {
            assertError(500, "INTERNAL_ERROR", put(0, secret))
        } finally {
            jdbc.sql("ALTER TABLE pronunciation_dictionaries DROP CONSTRAINT $name").update()
        }
        put(0, secret).dictionary(version = 1)
        assertEquals(0, jdbc.count("audit_log a WHERE channel_id = ? AND a::text LIKE '%비밀%'", channel))
        assertFalse("비밀" in output.all, output.all)
        assertNotEquals("", output.all)
    }

    private fun path(channel: UUID = this.channel) = "/api/v1/channels/$channel/pronunciation-dictionary"

    private fun get(session: TestSession = this.session, channel: UUID = this.channel) =
        request(port, "GET", path(channel), *session.headers)

    private fun put(
        version: Int, entries: List<Pair<String, String>>, session: TestSession = this.session, channel: UUID = this.channel,
    ) = send(version, body(entries), session, channel)

    private fun send(version: Int, body: String, session: TestSession = this.session, channel: UUID = this.channel) =
        request(port, "PUT", path(channel), *session.headers, "If-Match", "\"$version\"", body = body)

    private fun body(entries: List<Pair<String, String>>) = Contracts.json.writeValueAsString(
        mapOf("entries" to entries.map { (written, spoken) -> mapOf("written" to written, "spoken" to spoken) }),
    )

    private fun entries(size: Int, spoken: (Int) -> String = { "읽기 $it" }) = List(size) { "표기 $it" to spoken(it) }

    private fun insertFirst(entries: String) = """
        INSERT INTO pronunciation_dictionaries (channel_id, version, entries, created_by, trace_id)
        VALUES ('$channel', 1, '$entries', '${owner.id}', 'other')
    """

    /** 200 이고 계약에 맞으며 본문과 ETag 가 [version] 이다. */
    private fun HttpResponse<String>.dictionary(version: Int): JsonNode {
        assertEquals(200, statusCode(), body())
        val dictionary = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("PronunciationDictionary"), dictionary))
        assertEquals("\"$version\"" to version, headers().firstValue("ETag").orElse(null) to dictionary["version"].asInt())
        return dictionary
    }

    /** 400 의 위치와 이유. 답한 순서다. */
    private fun HttpResponse<String>.problems(): List<Pair<String, String>> {
        assertEquals(400, statusCode(), body())
        val details = Contracts.json.readTree(body())["details"].values().map { it["path"].asString() to it["reason"].asString() }
        assertError(400, "VALIDATION_FAILED", this, *details.map { it.first }.toTypedArray())
        return details
    }

    /** API 로 저장한 만큼만 감사 기록이 있다. */
    private fun assertCommitted(versions: Int, saves: Int = versions) {
        assertEquals(versions, jdbc.count("pronunciation_dictionaries WHERE channel_id = ? AND created_by = ?", channel, owner.id))
        assertEquals(
            saves,
            jdbc.count(
                """
                audit_log WHERE channel_id = ? AND entity_id = ? AND actor_id = ?
                    AND action = 'PRONUNCIATION_DICTIONARY_CHANGED' AND entity_type = 'PRONUNCIATION_DICTIONARY'
                """,
                channel, channel, owner.id,
            ),
        )
    }
}
