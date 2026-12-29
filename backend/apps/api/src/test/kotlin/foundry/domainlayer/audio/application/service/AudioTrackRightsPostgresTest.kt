package foundry.domainlayer.audio.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addClearedUntil
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.asset
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.concurrently
import foundry.support.confirmRights
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.trackId
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** 이용 권리 확인 기록. 기록과 `assets.rights_status` 는 함께 바뀐다. */
@PostgresApiTest
class AudioTrackRightsPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var file: UUID
    private lateinit var evidence: UUID
    private lateinit var track: UUID
    private val key = randomKey()

    @BeforeEach
    fun createTrack() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        file = jdbc.addAsset(channel)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
        track = createAudioTrack(port, session, channel, file).audioTrack(201).trackId
    }

    @Test
    fun `record is stored as it was written and moves the file with it`() {
        val fields = cleared(
            evidence, "attributionText" to "음악: 작곡가 (CC BY 4.0)", "expiresAt" to "2126-01-02T03:04:05.123456Z",
            "note" to "이용 조건을\n확인했다",
        )
        val confirmed = confirmRights(port, session, track, fields).audioTrack(201)
        val rights = confirmed["rights"]
        assertEquals(fields, fields.mapValues { (name, _) -> rights[name].asString() })
        assertEquals("${owner.id}", rights["confirmedBy"].asString())
        assertEquals(false, rights["expired"].asBoolean())
        assertEquals("CLEARED", confirmed["rightsStatus"].asString())
        assertEquals(confirmed, current())
        val audit = "audit_log a JOIN audio_track_rights r ON r.id = a.entity_id WHERE r.track_id = ? AND a.actor_id = ? " +
            "AND a.channel_id = ? AND a.action = 'AUDIO_TRACK_RIGHTS_RECORDED' AND a.entity_type = 'AUDIO_TRACK_RIGHTS'"
        assertEquals(1, jdbc.count(audit, track, owner.id, channel))
        assertRecorded(1, "CLEARED")

        // 철회와 다시 확인도 기록을 더한다
        val revoked = confirmRights(port, session, track, mapOf("decision" to "NOT_PUBLISHABLE")).audioTrack(201)
        assertEquals("NOT_PUBLISHABLE", revoked["rightsStatus"].asString())
        val unused = listOf("licenseName", "source", "attributionText", "evidenceAssetId", "expiresAt", "note")
        assertTrue(unused.all { revoked["rights"][it].isNull })
        assertRecorded(2, "NOT_PUBLISHABLE")
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        assertRecorded(3, "CLEARED")
    }

    /** 파일의 `rightsStatus` 는 마지막 판정이고, 만료는 트랙의 `rightsStatus` 에만 보인다. */
    @Test
    fun `expired rights need another review`() {
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        jdbc.addClearedUntil(track, evidence, owner, "now() - interval '1 microsecond'")
        val expired = current()
        assertEquals("REVIEW_REQUIRED", expired["rightsStatus"].asString())
        assertEquals(true, expired.at("/rights/expired").asBoolean())
        assertEquals("CLEARED", expired.at("/rights/decision").asString())
        assertRecorded(2, "CLEARED", audited = 1)
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        assertEquals("CLEARED", current()["rightsStatus"].asString())
    }

    /** 순번이 겹치거나 비지 않고, 파일에는 순번이 가장 큰 기록의 판정이 남는다. */
    @Test
    fun `concurrent records are ordered and the last one stays on the file`() {
        concurrently(8) {
            val fields = if (it % 2 == 0) cleared(evidence) else mapOf("decision" to "NOT_PUBLISHABLE")
            confirmRights(port, session, track, fields)
        }.forEach { it.audioTrack(201) }
        val decisions = jdbc.sql("SELECT decision FROM audio_track_rights WHERE track_id = ? ORDER BY seq")
            .param(track).query { rs, _ -> rs.getString("decision") }.list()
        assertRecorded(8, decisions.last())
        assertEquals(decisions.last(), current()["rightsStatus"].asString())
        // 잠금을 기다린 기록도 앞 기록보다 이른 시각으로 남지 않는다
        val swapped = "audio_track_rights a JOIN audio_track_rights b ON b.track_id = a.track_id AND b.seq = a.seq + 1 " +
            "WHERE a.track_id = ? AND b.confirmed_at < a.confirmed_at"
        assertEquals(0, jdbc.count(swapped, track))
    }

    /** 기록과 파일의 판정이 한쪽만 바뀌면 렌더와 공개 검사가 어긋난다. */
    @ParameterizedTest
    @CsvSource(
        "INSERT, audio_track_rights",
        "UPDATE, assets",
        "INSERT, audit_log",
        "UPDATE, idempotent_requests",
    )
    fun `failure of any write leaves nothing and the key can be reused`(event: String, table: String) {
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", confirmRights(port, session, track, cleared(evidence), key))
        }
        assertRecorded(0, "REVIEW_REQUIRED")
        confirmRights(port, session, track, cleared(evidence), key).audioTrack(201)
        assertRecorded(1, "CLEARED")
    }

    @Test
    fun `same key records once and another body is a conflict`() {
        val responses = concurrently(8) { confirmRights(port, session, track, cleared(evidence), key) }
        responses.forEach { it.audioTrack(201) }
        assertEquals(1, responses.map { it.body() }.toSet().size)
        assertError(409, "IDEMPOTENCY_CONFLICT", confirmRights(port, session, track, key = key))
        assertRecorded(1, "CLEARED")

        // 저장된 응답은 뒤의 기록에 바뀌지 않는다
        confirmRights(port, session, track).audioTrack(201)
        assertEquals(responses[0].body(), confirmRights(port, session, track, cleared(evidence), key).body())
        assertRecorded(2, "NOT_PUBLISHABLE")
    }

    @Test
    fun `fields follow the decision`() {
        fun assertRefused(fields: Map<String, Any?>, vararg names: String) = assertError(
            422, "UNPROCESSABLE_REQUEST", confirmRights(port, session, track, fields), *names.map { "/$it" }.toTypedArray(),
        )
        assertRefused(mapOf("decision" to "CLEARED"), "licenseName", "source", "evidenceAssetId")
        assertRefused(
            cleared(evidence, "decision" to "NOT_PUBLISHABLE", "attributionText" to "a", "expiresAt" to "2126-01-01T00:00:00Z"),
            "licenseName", "source", "evidenceAssetId", "attributionText", "expiresAt",
        )
        // 자모로 풀어 쓴 한글
        assertRefused(cleared(evidence, "attributionText" to "\u1100\u1161"), "attributionText")
        assertRefused(cleared(evidence, "expiresAt" to "2026-01-01T00:00:00Z"), "expiresAt")
        assertRecorded(0, "REVIEW_REQUIRED")
        confirmRights(port, session, track, mapOf("decision" to "NOT_PUBLISHABLE", "note" to "출처 불명")).audioTrack(201)
    }

    @Test
    fun `evidence is a finished image of the channel`() {
        val refused = listOf(
            UUID.randomUUID(),
            jdbc.addAsset(newChannel(port, session), kind = "IMAGE"),
            jdbc.addAsset(channel, kind = "IMAGE", status = "PENDING"),
            jdbc.addAsset(channel, kind = "IMAGE", sourceMode = "MOCK"),
            file,
        ).map { confirmRights(port, session, track, cleared(it)) }
        refused.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/evidenceAssetId") }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertRecorded(0, "REVIEW_REQUIRED")
    }

    @Test
    fun `mock file is never cleared`() {
        file = jdbc.addAsset(channel, sourceMode = "MOCK")
        track = createAudioTrack(port, session, channel, file).audioTrack(201).trackId
        assertError(422, "UNPROCESSABLE_REQUEST", confirmRights(port, session, track, cleared(evidence)), "/decision")
        assertRecorded(0, "NOT_PUBLISHABLE")
        confirmRights(port, session, track).audioTrack(201)
        assertRecorded(1, "NOT_PUBLISHABLE")
    }

    private fun current(): JsonNode =
        request(port, "GET", "/api/v1/audio-tracks/$track", *session.headers).audioTrack(200)

    /** 기록이 순번 1 부터 [records] 까지 있고, 파일의 판정이 [fileStatus] 다. */
    private fun assertRecorded(records: Int, fileStatus: String, audited: Int = records) {
        val seqs = jdbc.sql("SELECT seq FROM audio_track_rights WHERE track_id = ? ORDER BY seq")
            .param(track).query(Int::class.java).list()
        assertEquals((1..records).toList(), seqs)
        val asset = request(port, "GET", "/api/v1/assets/$file", *session.headers).asset(200)
        assertEquals(fileStatus, asset["rightsStatus"].asString())
        assertEquals(audited, jdbc.count("audit_log WHERE channel_id = ? AND action = 'AUDIO_TRACK_RIGHTS_RECORDED'", channel))
    }
}
