package foundry.domainlayer.audio.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.confirmRights
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.trackId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/** 다른 채널의 음악과 효과음은 있는지도 알 수 없고(ADR-020), 권리는 검수자가 확인한다. */
@PostgresApiTest
class AudioTrackAccessPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var evidence: UUID

    @BeforeEach
    fun createChannel() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
    }

    @Test
    fun `tracks of another channel look like missing ones`() {
        val track = newTrack()
        val stranger = jdbc.addUser(passwords, admin = true)
        val theirs = stranger.openSession(port)
        newChannel(port, theirs)

        val responses = listOf(channel to track, UUID.randomUUID() to UUID.randomUUID()).flatMap { (channel, track) ->
            listOf(
                get("/api/v1/audio-tracks/$track", theirs),
                get("/api/v1/channels/$channel/audio-tracks", theirs),
                createAudioTrack(port, theirs, channel, jdbc.addAsset(this.channel)),
                confirmRights(port, theirs, track, cleared(evidence)),
            )
        }
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
        assertEquals(1, jdbc.count("audio_tracks WHERE channel_id = ?", channel))
        assertEquals(0, jdbc.count("audio_track_rights WHERE channel_id = ?", channel))
        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ? AND operation LIKE '%AudioTrack%'", stranger.id))
    }

    @ParameterizedTest
    @CsvSource("VIEWER, false, false", "EDITOR, true, false", "REVIEWER, true, true", "OWNER, true, true")
    fun `role decides who registers and who confirms rights`(role: String, registers: Boolean, confirms: Boolean) {
        val track = newTrack()
        val member = jdbc.addUser(passwords)
        jdbc.addMember(channel, member, role)
        val theirs = member.openSession(port)

        assertEquals(track, get("/api/v1/audio-tracks/$track", theirs).audioTrack(200).trackId)
        assertEquals(200, get("/api/v1/channels/$channel/audio-tracks", theirs).statusCode())
        listOf(
            registers to createAudioTrack(port, theirs, channel, jdbc.addAsset(channel)),
            confirms to confirmRights(port, theirs, track, cleared(evidence)),
        ).forEach { (allowed, response) ->
            if (allowed) response.audioTrack(201) else assertError(403, "CHANNEL_ACCESS_DENIED", response)
        }
        assertEquals(if (registers) 2 else 1, jdbc.count("audio_tracks WHERE channel_id = ?", channel))
        assertEquals(if (confirms) 1 else 0, jdbc.count("audio_track_rights WHERE channel_id = ?", channel))
    }

    /** 저장된 응답이 있어도 권한을 먼저 본다. */
    @Test
    fun `lost permission hides the stored response`() {
        val (createKey, rightsKey) = randomKey() to randomKey()
        val asset = jdbc.addAsset(channel)
        val track = createAudioTrack(port, session, channel, asset, key = createKey).audioTrack(201).trackId
        confirmRights(port, session, track, cleared(evidence), rightsKey).audioTrack(201)
        fun again() = listOf(
            createAudioTrack(port, session, channel, asset, key = createKey),
            confirmRights(port, session, track, cleared(evidence), rightsKey),
        )

        jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ?").param(channel).update()
        again().forEach { assertError(403, "CHANNEL_ACCESS_DENIED", it) }
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ?").param(channel).update()
        again().forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
    }

    private fun newTrack(): UUID =
        createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201).trackId

    private fun get(path: String, session: TestSession) = request(port, "GET", path, *session.headers)
}
