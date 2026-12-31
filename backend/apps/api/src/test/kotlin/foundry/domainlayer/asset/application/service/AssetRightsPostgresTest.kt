package foundry.domainlayer.asset.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addUser
import foundry.support.addVideo
import foundry.support.addVideoRightsUntil
import foundry.support.assertError
import foundry.support.asset
import foundry.support.assetRights
import foundry.support.clearedVideo
import foundry.support.concurrently
import foundry.support.confirmAssetRights
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.getAssetRights
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.rightsId
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 가져온 영상의 권리 확인 기록. 기록과 `assets.rights_status` 는 함께 바뀐다. */
@PostgresApiTest
class AssetRightsPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var video: UUID
    private lateinit var evidence: UUID
    private val key = randomKey()

    @BeforeEach
    fun createVideo() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        video = jdbc.addVideo(channel)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
    }

    @Test
    fun `record is stored as it was written and moves the file with it`() {
        val before = current()
        assertEquals("$video REVIEW_REQUIRED", "${before["assetId"].asString()} ${before["rightsStatus"].asString()}")
        assertTrue(before["rights"].isNull)

        val fields = clearedVideo(evidence, "attributionText" to "영상: 시험 도구", "note" to "이용 조건을\n확인했다")
        val confirmed = confirm(fields).assetRights(201)
        val rights = confirmed["rights"]
        assertEquals(fields, fields.mapValues { (name, _) -> rights[name].asString() })
        assertTrue(rights["expiresAt"].isNull)
        assertEquals("${owner.id}", rights["confirmedBy"].asString())
        assertEquals(false, rights["expired"].asBoolean())
        assertEquals("CLEARED", confirmed["rightsStatus"].asString())
        assertEquals(confirmed, current())
        val audit = "audit_log WHERE entity_id = ? AND actor_id = ? AND channel_id = ? " +
            "AND action = 'ASSET_RIGHTS_RECORDED' AND entity_type = 'ASSET_RIGHTS'"
        assertEquals(1, jdbc.count(audit, confirmed.rightsId, owner.id, channel))
        assertRecorded(1, "CLEARED")

        // 거두기와 다시 확인도 기록을 더한다
        val revoked = confirm(mapOf("decision" to "NOT_PUBLISHABLE", "note" to "조건이 바뀌었다")).assetRights(201)
        assertEquals("NOT_PUBLISHABLE", revoked["rightsStatus"].asString())
        val unused = listOf("toolName", "licenseName", "source", "attributionText", "evidenceAssetId", "expiresAt")
        assertTrue(unused.all { revoked["rights"][it].isNull })
        assertRecorded(2, "NOT_PUBLISHABLE")
        confirm(clearedVideo(evidence, "lastRightsId" to "${revoked.rightsId}")).assetRights(201)
        assertRecorded(3, "CLEARED")
    }

    /** 파일의 `rightsStatus` 만 보는 쪽은 만료를 모른다. */
    @Test
    fun `dated rights are cleared here but never on the file`() {
        val until = "2126-01-02T03:04:05.123456Z"
        val dated = confirm(clearedVideo(evidence, "expiresAt" to until)).assetRights(201)
        assertEquals("CLEARED", dated["rightsStatus"].asString())
        assertEquals(until, dated.at("/rights/expiresAt").asString())
        assertRecorded(1, "REVIEW_REQUIRED")

        val open = confirm(clearedVideo(evidence, "lastRightsId" to "${dated.rightsId}")).assetRights(201)
        assertRecorded(2, "CLEARED")
        confirm(clearedVideo(evidence, "expiresAt" to until, "lastRightsId" to "${open.rightsId}")).assetRights(201)
        assertRecorded(3, "REVIEW_REQUIRED")
    }

    @Test
    fun `expired rights need another review`() {
        jdbc.addVideoRightsUntil(video, evidence, owner, "now() - interval '1 microsecond'")
        val expired = current()
        assertEquals("REVIEW_REQUIRED", expired["rightsStatus"].asString())
        assertEquals(true, expired.at("/rights/expired").asBoolean())
        assertEquals("CLEARED", expired.at("/rights/decision").asString())
        confirm(clearedVideo(evidence, "lastRightsId" to "${expired.rightsId}")).assetRights(201)
        assertEquals("CLEARED", current()["rightsStatus"].asString())
        assertRecorded(2, "CLEARED", audited = 1)
    }

    /** 순번이 겹치거나 비지 않고, 파일은 순번이 가장 큰 기록을 따른다. */
    @Test
    fun `concurrent records are ordered and the last one decides the file`() {
        val responses = concurrently(12) { index ->
            when (index % 3) {
                0 -> confirm()
                1 -> confirm(clearedVideo(evidence, "lastRightsId" to lastSeen()))
                else -> confirm(clearedVideo(evidence, "expiresAt" to "2126-01-01T00:00:00Z", "lastRightsId" to lastSeen()))
            }
        }
        responses.filterIndexed { index, _ -> index % 3 == 0 }.forEach { it.assetRights(201) }
        val (saved, refused) = responses.partition { it.statusCode() == 201 }
        refused.forEach { assertError(409, "APPROVAL_STALE", it) }

        val last = jdbc.sql("SELECT decision, expires_at IS NULL FROM asset_rights WHERE asset_id = ? ORDER BY seq DESC LIMIT 1")
            .param(video).query { rs, _ -> rs.getString(1) to rs.getBoolean(2) }.single()
        assertRecorded(saved.size, fileStatus(last))
        assertEquals(last.first, current()["rightsStatus"].asString())
        // 잠금을 기다린 기록도 앞 기록보다 이른 시각으로 남지 않는다
        val swapped = "asset_rights a JOIN asset_rights b ON b.asset_id = a.asset_id AND b.seq = a.seq + 1 " +
            "WHERE a.asset_id = ? AND b.confirmed_at < a.confirmed_at"
        assertEquals(0, jdbc.count(swapped, video))
    }

    @Test
    fun `only one of the confirmations that saw the same state is recorded`() {
        val (saved, refused) = concurrently(8) { confirm(clearedVideo(evidence)) }.partition { it.statusCode() == 201 }
        saved.single().assetRights(201)
        refused.forEach { assertError(409, "APPROVAL_STALE", it) }
        assertRecorded(1, "CLEARED")
    }

    /** 확인과 거두기가 겹치면 어느 쪽이 먼저여도 거둔 것이 남는다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a withdrawal that races a confirmation stays`(withdrawnFirst: Boolean) {
        val withdraw = { confirm() }
        val clear = { confirm(clearedVideo(evidence)) }
        val order = if (withdrawnFirst) listOf(withdraw, clear) else listOf(clear, withdraw)
        val (first, second) = inOrder(order)
        first.assetRights(201)
        if (withdrawnFirst) assertError(409, "APPROVAL_STALE", second) else second.assetRights(201)
        assertRecorded(if (withdrawnFirst) 1 else 2, "NOT_PUBLISHABLE")
    }

    @Test
    fun `a confirmation that did not see the last record is refused`() {
        val first = confirm(clearedVideo(evidence)).assetRights(201).rightsId
        // 본 것이 없다고 하거나, 다른 파일의 기록을 봤다
        val other = jdbc.addVideo(channel)
        val elsewhere = confirmAssetRights(port, session, other).assetRights(201).rightsId
        listOf(null, elsewhere, UUID.randomUUID()).forEach {
            assertError(409, "APPROVAL_STALE", confirm(clearedVideo(evidence, "lastRightsId" to it?.toString())))
        }
        // 거두기는 무엇을 봤는지 묻지 않는다
        confirm(mapOf("decision" to "NOT_PUBLISHABLE", "lastRightsId" to "$elsewhere")).assetRights(201)
        assertError(409, "APPROVAL_STALE", confirm(clearedVideo(evidence, "lastRightsId" to "$first")))
        assertRecorded(2, "NOT_PUBLISHABLE", audited = 3)
    }

    /** 기록과 파일의 상태가 한쪽만 바뀌면 화면과 승인이 어긋난다. */
    @ParameterizedTest
    @CsvSource(
        "INSERT, asset_rights",
        "UPDATE, assets",
        "INSERT, audit_log",
        "UPDATE, idempotent_requests",
    )
    fun `failure of any write leaves nothing and the key can be reused`(event: String, table: String) {
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", confirm(clearedVideo(evidence), key))
        }
        assertRecorded(0, "REVIEW_REQUIRED")
        confirm(clearedVideo(evidence), key).assetRights(201)
        assertRecorded(1, "CLEARED")
    }

    @Test
    fun `same key records once and another body is a conflict`() {
        val responses = concurrently(8) { confirm(clearedVideo(evidence), key) }
        responses.forEach { it.assetRights(201) }
        assertEquals(1, responses.map { it.body() }.toSet().size)
        // null 은 보내지 않은 것과 같은 요청이다
        val explicit = Contracts.json.writeValueAsString(clearedVideo(evidence, "lastRightsId" to null, "note" to null))
        val again = request(port, "POST", "/api/v1/assets/$video/rights", *session.headers, "Idempotency-Key", key, body = explicit)
        assertEquals(responses[0].body(), again.body())
        assertError(409, "IDEMPOTENCY_CONFLICT", confirm(key = key))
        assertRecorded(1, "CLEARED")

        // 마지막 기록이 바뀐 뒤에도 같은 요청에는 저장된 응답으로 답한다
        confirm().assetRights(201)
        assertEquals(responses[0].body(), confirm(clearedVideo(evidence), key).body())
        assertError(409, "APPROVAL_STALE", confirm(clearedVideo(evidence)))
        assertRecorded(2, "NOT_PUBLISHABLE")
    }

    @Test
    fun `fields follow the decision`() {
        fun assertRefused(fields: Map<String, Any?>, vararg names: String) =
            assertError(422, "UNPROCESSABLE_REQUEST", confirm(fields), *names.map { "/$it" }.toTypedArray())
        assertRefused(mapOf("decision" to "CLEARED"), "toolName", "licenseName", "source", "evidenceAssetId")
        assertRefused(
            clearedVideo(
                evidence, "decision" to "NOT_PUBLISHABLE", "attributionText" to "a", "expiresAt" to "2126-01-01T00:00:00Z",
            ),
            "toolName", "licenseName", "source", "evidenceAssetId", "attributionText", "expiresAt",
        )
        // 자모로 풀어 쓴 한글
        assertRefused(clearedVideo(evidence, "attributionText" to "\u1100\u1161"), "attributionText")
        assertRefused(clearedVideo(evidence, "expiresAt" to "2026-01-01T00:00:00Z"), "expiresAt")
        assertRecorded(0, "REVIEW_REQUIRED")
    }

    @Test
    fun `malformed bodies are refused before anything is read`() {
        listOf(
            "decision" to "REVIEW_REQUIRED", "toolName" to "\u3000", "toolName" to "두\n줄", "toolName" to "가".repeat(101),
            "licenseName" to "가".repeat(101), "source" to "가".repeat(501), "attributionText" to "가".repeat(301),
            // 검수하는 사람이 보지 못한 글자가 설명란으로 나가지 않는다
            "toolName" to "가\u202E나", "licenseName" to "가\u2066나", "source" to "가\u202E나",
            "attributionText" to "가\uDB40\uDC41", "note" to "가\u2069나",
            "note" to "탭\t", "note" to "가".repeat(501), "evidenceAssetId" to "1", "lastRightsId" to "$video".uppercase(),
            "expiresAt" to "2126-02-30T00:00:00Z", "expiresAt" to "2126-01-01T00:00:00+09:00",
            // 확인한 사람과 시각은 서버가 적는다
            "confirmedBy" to "${owner.id}", "confirmedAt" to "2026-01-01T00:00:00Z",
        ).forEach { change ->
            assertError(400, "VALIDATION_FAILED", confirm(clearedVideo(evidence, change)), "/${change.first}")
        }
        assertRecorded(0, "REVIEW_REQUIRED")
    }

    @Test
    fun `evidence is an imported and finished image of the channel`() {
        val refused = listOf(
            UUID.randomUUID(),
            jdbc.addAsset(newChannel(port, session), kind = "IMAGE"),
            jdbc.addAsset(channel, kind = "IMAGE", status = "PENDING"),
            jdbc.addAsset(channel, kind = "IMAGE", sourceMode = "MOCK"),
            jdbc.addAsset(channel, kind = "IMAGE", sourceMode = "LOCAL"),
            jdbc.addAsset(channel, kind = "IMAGE", sourceMode = "OFFICIAL_API"),
            video,
        ).map { confirm(clearedVideo(it)) }
        refused.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/evidenceAssetId") }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertRecorded(0, "REVIEW_REQUIRED")
    }

    @Test
    fun `only an imported and finished video takes a record`() {
        val files = mapOf(
            jdbc.addVideo(channel, sourceMode = "MOCK") to "NOT_PUBLISHABLE",
            jdbc.addVideo(channel, sourceMode = "LOCAL") to "REVIEW_REQUIRED",
            jdbc.addVideo(channel, status = "PENDING") to "REVIEW_REQUIRED",
            jdbc.addVideo(channel, status = "EXPIRED") to "REVIEW_REQUIRED",
            jdbc.addAsset(channel) to "REVIEW_REQUIRED",
            jdbc.addAsset(channel, kind = "IMAGE") to "REVIEW_REQUIRED",
        )
        files.forEach { (file, status) ->
            listOf(clearedVideo(evidence), mapOf("decision" to "NOT_PUBLISHABLE")).forEach {
                assertError(409, "ASSET_STATE_CONFLICT", confirmAssetRights(port, session, file, it))
            }
            val shown = getAssetRights(port, session, file).assetRights(200)
            assertEquals(status, shown["rightsStatus"].asString())
            assertTrue(shown["rights"].isNull)
        }
        assertEquals(0, jdbc.count("asset_rights WHERE channel_id = ?", channel))
    }

    /** [requests] 를 순서대로 같은 영상에서 기다리게 한다. */
    private fun inOrder(requests: List<() -> HttpResponse<String>>): List<HttpResponse<String>> =
        jdbc.whileLocked(video, "assets") { waiting ->
            requests.mapIndexed { index, request -> CompletableFuture.supplyAsync(request).also { waiting(index + 1) } }
        }.map { it.get(10, TimeUnit.SECONDS) }

    private fun confirm(
        fields: Map<String, Any?> = mapOf("decision" to "NOT_PUBLISHABLE"), key: String = randomKey(),
    ): HttpResponse<String> = confirmAssetRights(port, session, video, fields, key)

    private fun current(): JsonNode = getAssetRights(port, session, video).assetRights(200)

    private fun lastSeen(): String? = current().takeUnless { it["rights"].isNull }?.let { "${it.rightsId}" }

    private fun fileStatus(last: Pair<String, Boolean>) = when {
        last.first == "NOT_PUBLISHABLE" -> "NOT_PUBLISHABLE"
        last.second -> "CLEARED"
        else -> "REVIEW_REQUIRED"
    }

    /** 기록이 순번 1 부터 [records] 까지 있고, 파일의 상태가 [fileStatus] 다. [audited] 는 채널의 감사 기록 수다. */
    private fun assertRecorded(records: Int, fileStatus: String, audited: Int = records) {
        val seqs = jdbc.sql("SELECT seq FROM asset_rights WHERE asset_id = ? ORDER BY seq")
            .param(video).query(Int::class.java).list()
        assertEquals((1..records).toList(), seqs)
        val asset = request(port, "GET", "/api/v1/assets/$video", *session.headers).asset(200)
        assertEquals(fileStatus, asset["rightsStatus"].asString())
        assertEquals(audited, jdbc.count("audit_log WHERE channel_id = ? AND action = 'ASSET_RIGHTS_RECORDED'", channel))
    }
}
