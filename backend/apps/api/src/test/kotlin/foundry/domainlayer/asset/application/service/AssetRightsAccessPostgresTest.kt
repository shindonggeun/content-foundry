package foundry.domainlayer.asset.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.addVideo
import foundry.support.assertError
import foundry.support.assetRights
import foundry.support.clearedVideo
import foundry.support.confirmAssetRights
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.getAssetRights
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 다른 채널의 영상은 있는지도 알 수 없고(ADR-020), 권리는 검수자가 확인한다. */
@PostgresApiTest
class AssetRightsAccessPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var video: UUID
    private lateinit var evidence: UUID

    @BeforeEach
    fun createVideo() {
        session = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, session)
        video = jdbc.addVideo(channel)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
    }

    @Test
    fun `videos of another channel look like missing ones`() {
        val stranger = jdbc.addUser(passwords, admin = true)
        val theirs = stranger.openSession(port)
        newChannel(port, theirs)
        val responses = listOf(video, UUID.randomUUID()).flatMap {
            listOf(getAssetRights(port, theirs, it), confirmAssetRights(port, theirs, it, clearedVideo(evidence)))
        }
        responses.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, responses.map(::errorWithoutTraceId).toSet().size)
        assertEquals(0, jdbc.count("asset_rights WHERE channel_id = ?", channel))
        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ? AND operation = 'confirmAssetRights'", stranger.id))
    }

    @ParameterizedTest
    @CsvSource("VIEWER, false", "EDITOR, false", "REVIEWER, true", "OWNER, true")
    fun `role decides who confirms rights and every member reads them`(role: String, confirms: Boolean) {
        val member = jdbc.addUser(passwords)
        jdbc.addMember(channel, member, role)
        val theirs = member.openSession(port)
        val confirmed = confirmAssetRights(port, theirs, video, clearedVideo(evidence))
        val withdrawn = confirmAssetRights(port, theirs, video)
        listOf(confirmed, withdrawn).forEach {
            if (confirms) it.assetRights(201) else assertError(403, "CHANNEL_ACCESS_DENIED", it)
        }
        assertEquals(if (confirms) 2 else 0, jdbc.count("asset_rights WHERE channel_id = ? AND confirmed_by = ?", channel, member.id))
        val expected = if (confirms) "NOT_PUBLISHABLE" else "REVIEW_REQUIRED"
        assertEquals(expected, getAssetRights(port, theirs, video).assetRights(200)["rightsStatus"].asString())
    }

    /** 저장된 응답이 있어도 권한을 먼저 본다. */
    @Test
    fun `lost permission hides the stored response`() {
        val key = randomKey()
        fun again() = confirmAssetRights(port, session, video, clearedVideo(evidence), key)
        again().assetRights(201)
        jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ?").param(channel).update()
        assertError(403, "CHANNEL_ACCESS_DENIED", again())
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ?").param(channel).update()
        assertError(404, "RESOURCE_NOT_FOUND", again())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a role lost while waiting for the video is refused`(removed: Boolean) {
        val reviewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val theirs = reviewer.openSession(port)
        val change = if (removed) "DELETE FROM channel_members" else "UPDATE channel_members SET role = 'VIEWER'"
        val refused = jdbc.whileLocked(video, "assets") { waiting ->
            val sent = CompletableFuture.supplyAsync { confirmAssetRights(port, theirs, video, clearedVideo(evidence)) }
            waiting(1)
            jdbc.sql("$change WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
            sent
        }.get(10, TimeUnit.SECONDS)
        if (removed) assertError(404, "RESOURCE_NOT_FOUND", refused) else assertError(403, "CHANNEL_ACCESS_DENIED", refused)
        assertEquals(0, jdbc.count("asset_rights WHERE channel_id = ?", channel))
    }

    @Test
    fun `writing needs the csrf token and an idempotency key`() {
        val path = "/api/v1/assets/$video/rights"
        val body = """{"decision":"NOT_PUBLISHABLE"}"""
        val forged = request(port, "POST", path, "Cookie", session.cookie, "Idempotency-Key", randomKey(), body = body)
        assertError(403, "CSRF_TOKEN_INVALID", forged)
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, body = body), "Idempotency-Key")
        assertEquals(401, request(port, "GET", path).statusCode())
        assertEquals(0, jdbc.count("asset_rights WHERE channel_id = ?", channel))
    }
}
