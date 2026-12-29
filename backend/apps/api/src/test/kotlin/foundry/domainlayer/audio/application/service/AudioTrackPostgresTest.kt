package foundry.domainlayer.audio.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.concurrently
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.effect
import foundry.support.errorWithoutTraceId
import foundry.support.music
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
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** 음악과 효과음의 등록과 조회. */
@PostgresApiTest
class AudioTrackPostgresTest @Autowired constructor(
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
    fun `track is stored as it was written and waits for its rights`() {
        val asset = jdbc.addAsset(channel, durationMs = 61_234)
        val title = "😀".repeat(100)
        val response = createAudioTrack(port, session, channel, asset, music("title" to title, "mood" to "a".repeat(32)))
        val track = response.audioTrack(201)
        val expected = Contracts.json.readTree(
            """
            {"trackId": "${track.trackId}", "channelId": "$channel", "assetId": "$asset", "kind": "MUSIC",
             "title": "$title", "mood": "${"a".repeat(32)}", "bpm": 90, "loudnessLufs": -17, "effectPurpose": null,
             "durationMs": 61234, "rightsStatus": "REVIEW_REQUIRED", "rights": null, "createdAt": ${track["createdAt"]}}
            """,
        )
        assertEquals(expected, track)
        assertEquals("/api/v1/audio-tracks/${track.trackId}", response.headers().firstValue("Location").orElseThrow())
        assertEquals(track, get("/api/v1/audio-tracks/${track.trackId}").audioTrack(200))
        val audit = "audit_log WHERE action = 'AUDIO_TRACK_REGISTERED' AND entity_type = 'AUDIO_TRACK' " +
            "AND entity_id = ? AND actor_id = ? AND channel_id = ?"
        assertEquals(1, jdbc.count(audit, track.trackId, owner.id, channel))

        val shortest = jdbc.addAsset(channel, durationMs = 5000)
        val effect = createAudioTrack(port, session, channel, shortest, effect("EMPHASIS")).audioTrack(201)
        assertEquals("EMPHASIS", effect["effectPurpose"].asString())
        assertTrue(listOf("mood", "bpm", "loudnessLufs").all { effect[it].isNull })
        createAudioTrack(port, session, channel, jdbc.addAsset(channel), music("bpm" to null)).audioTrack(201)
        assertCommitted(3)
    }

    /** 파일이 왜 안 되는지는 알려 주지 않는다. 다른 채널의 파일이 있는지 알 수 있게 된다. */
    @Test
    fun `only a finished audio file of the channel can be registered`() {
        val refused = listOf(
            UUID.randomUUID(),
            jdbc.addAsset(newChannel(port, session)),
            jdbc.addAsset(channel, kind = "IMAGE"),
            jdbc.addAsset(channel, status = "PENDING"),
            jdbc.addAsset(channel, status = "EXPIRED"),
        ).map { createAudioTrack(port, session, channel, it, key = key) }
        refused.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/assetId") }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertCommitted(0)
        // 거절한 요청은 저장하지 않아 같은 키를 다시 쓸 수 있다
        createAudioTrack(port, session, channel, jdbc.addAsset(channel), key = key).audioTrack(201)
        assertCommitted(1)
    }

    @Test
    fun `effects are short`() {
        val long = jdbc.addAsset(channel, durationMs = 5001)
        val refused = createAudioTrack(port, session, channel, long, effect("TRANSITION"))
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "/assetId")
        assertCommitted(0)
        createAudioTrack(port, session, channel, long).audioTrack(201)
    }

    @Test
    fun `one file is registered once`() {
        val asset = jdbc.addAsset(channel)
        val responses = concurrently(8) { createAudioTrack(port, session, channel, asset) }
        assertEquals(mapOf(201 to 1, 422 to 7), responses.groupingBy { it.statusCode() }.eachCount())
        responses.filter { it.statusCode() == 422 }.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/assetId") }
        assertCommitted(1)
    }

    @Test
    fun `same key returns the first response and another body is a conflict`() {
        val asset = jdbc.addAsset(channel)
        val first = createAudioTrack(port, session, channel, asset, key = key)
        first.audioTrack(201)
        val again = createAudioTrack(port, session, channel, asset, key = key)
        assertEquals(first.body(), again.body())
        assertEquals(first.headers().firstValue("Location"), again.headers().firstValue("Location"))
        val other = createAudioTrack(port, session, channel, asset, music("title" to "다른 제목"), key)
        assertError(409, "IDEMPOTENCY_CONFLICT", other)
        assertCommitted(1)
    }

    @ParameterizedTest
    @CsvSource(
        "MUSIC, false, mood loudnessLufs",
        "MUSIC, false, loudnessLufs",
        "MUSIC, true, effectPurpose",
        "EFFECT, false, effectPurpose",
        "EFFECT, true, mood bpm loudnessLufs",
    )
    fun `fields follow the kind`(kind: String, added: Boolean, names: String) {
        val values = mapOf("mood" to "calm", "bpm" to 90, "loudnessLufs" to -17, "effectPurpose" to "EMPHASIS")
        // 다른 종류의 필드를 더하거나, 필요한 필드를 뺀다
        val changes = names.split(' ').associateWith { if (added) values[it] else null }
        val fields = (if (kind == "MUSIC") music() else effect("TRANSITION")) + changes
        val response = createAudioTrack(port, session, channel, jdbc.addAsset(channel, durationMs = 1000), fields)
        assertError(422, "UNPROCESSABLE_REQUEST", response, *names.split(' ').map { "/$it" }.toTypedArray())
        assertCommitted(0)
    }

    /** 행을 쓴 직후 실패시켜, 그 행과 앞에서 쓴 행이 함께 사라지는지 본다. */
    @ParameterizedTest
    @CsvSource("INSERT, audio_tracks", "INSERT, audit_log", "UPDATE, idempotent_requests")
    fun `failure of any write leaves nothing and the key can be reused`(event: String, table: String) {
        val asset = jdbc.addAsset(channel)
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", createAudioTrack(port, session, channel, asset, key = key))
        }
        assertCommitted(0)
        createAudioTrack(port, session, channel, asset, key = key).audioTrack(201)
        assertCommitted(1)
    }

    /** 등록한 시각이 같으면 ID 로 가른다. 쪽의 경계가 같은 시각 안에 있어도 빠지거나 겹치지 않아야 한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `pages go from the newest without gaps or repeats`(sameTime: Boolean) {
        val created = if (sameTime) {
            List(5) { UUID.randomUUID() }.onEach { insertTrack(it, "'2026-12-25T00:00:00.123456Z'") }
        } else {
            List(5) { createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201).trackId }
        }
        newChannel(port, session).let { createAudioTrack(port, session, it, jdbc.addAsset(it)).audioTrack(201) }

        val pages = generateSequence(list("?limit=2")) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { list("?limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        val seen = pages.flatMap { it.trackIds() }
        // UUID.compareTo 는 부호 있는 비교라 PostgreSQL 의 순서와 다르다
        assertEquals(if (sameTime) created.map { "$it" }.sortedDescending() else created.reversed().map { "$it" }, seen)
        assertEquals(seen, list().trackIds())
    }

    @Test
    fun `list is filtered by kind`() {
        val music = createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201).trackId
        val short = jdbc.addAsset(channel, durationMs = 400)
        val effect = createAudioTrack(port, session, channel, short, effect("TRANSITION")).audioTrack(201).trackId
        assertEquals(listOf("$music"), list("?kind=MUSIC").trackIds())
        assertEquals(listOf("$effect"), list("?kind=EFFECT").trackIds())
        assertEquals(listOf("$effect", "$music"), list().trackIds())
    }

    private fun insertTrack(id: UUID, createdAt: String) {
        jdbc.sql(
            """
            INSERT INTO audio_tracks (id, channel_id, asset_id, kind, title, mood, loudness_lufs, created_at)
            VALUES (?, ?, ?, 'MUSIC', '음악', 'calm', -17, $createdAt)
            """,
        ).params(id, channel, jdbc.addAsset(channel)).update()
    }

    private fun get(path: String) = request(port, "GET", path, *session.headers)

    private fun list(query: String = ""): JsonNode {
        val response = get("/api/v1/channels/$channel/audio-tracks$query")
        assertEquals(200, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("AudioTrackPage"), body))
        return body
    }

    private fun JsonNode.trackIds() = this["items"].values().map { it["trackId"].asString() }

    /** 이 채널에 커밋된 행. 등록마다 감사와 멱등 기록이 하나씩 있다. */
    private fun assertCommitted(tracks: Int) {
        val expected = mapOf(
            "audio_tracks WHERE channel_id = ?" to tracks,
            "audit_log WHERE channel_id = ? AND action = 'AUDIO_TRACK_REGISTERED'" to tracks,
            "idempotent_requests WHERE channel_id = ? AND operation = 'createAudioTrack' AND response_status = 201" to tracks,
            "idempotent_requests WHERE channel_id = ?" to tracks,
        )
        assertEquals(expected, expected.mapValues { (sql, _) -> jdbc.count(sql, channel) })
    }
}
