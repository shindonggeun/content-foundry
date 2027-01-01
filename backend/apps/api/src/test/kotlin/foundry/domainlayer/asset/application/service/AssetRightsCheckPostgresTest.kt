package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.domain.model.AssetRightsBlockReason
import foundry.domainlayer.asset.domain.model.AssetRightsReport
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addUser
import foundry.support.addVideo
import foundry.support.addVideoRightsUntil
import foundry.support.assetRights
import foundry.support.clearedVideo
import foundry.support.confirmAssetRights
import foundry.support.newChannel
import foundry.support.rightsId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** 승인과 공개가 부르는 판정. 사람이 확인한 기록만 본다. */
@PostgresApiTest
class AssetRightsCheckPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val check: AssetRightsCheck,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var evidence: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
    }

    @Test
    fun `cleared videos give their records and credits in the order asked`() {
        val (first, second, third) = List(3) { jdbc.addVideo(channel) }
        val credit = "attributionText" to "영상: 시험 도구"
        val records = mapOf(
            third to cleared(third, credit),
            first to cleared(first, credit, "expiresAt" to "2126-01-01T00:00:00Z"),
            second to cleared(second, "attributionText" to "영상: 다른 도구"),
        )
        val report = check.check(channel, listOf(second, third, first, second))
        assertEquals(emptyMap<UUID, AssetRightsBlockReason>(), report.reasons())
        assertEquals(listOf(second, third, first).map(records::getValue), report.rightsRecordIds)
        assertEquals(listOf("영상: 다른 도구", "영상: 시험 도구"), report.attributions)
        assertEquals(emptyList<UUID>(), check.check(channel, emptyList()).rightsRecordIds)
    }

    @Test
    fun `every file without a valid record is blocked`() {
        val (good, withdrawn, expired, untouched) = List(4) { jdbc.addVideo(channel) }
        cleared(good)
        cleared(withdrawn)
        confirmAssetRights(port, session, withdrawn).assetRights(201)
        jdbc.addVideoRightsUntil(expired, evidence, owner, "now()")
        // 파일의 상태만 CLEARED 다. 완성본은 입력에서 물려받는다
        val render = jdbc.addVideo(channel, sourceMode = "LOCAL")
        jdbc.sql("UPDATE assets SET rights_status = 'CLEARED' WHERE id IN (?, ?)").params(untouched, render).update()
        val mock = jdbc.addVideo(channel, sourceMode = "MOCK")
        val other = newChannel(port, session)
        val foreign = jdbc.addVideo(other)
        confirmAssetRights(port, session, foreign, clearedVideo(jdbc.addAsset(other, kind = "IMAGE"))).assetRights(201)

        val unconfirmed = listOf(untouched, render, mock, foreign, UUID.randomUUID())
        val report = check.check(channel, listOf(good, withdrawn, expired) + unconfirmed)
        assertEquals(
            mapOf(withdrawn to AssetRightsBlockReason.NOT_PUBLISHABLE, expired to AssetRightsBlockReason.EXPIRED) +
                unconfirmed.associateWith { AssetRightsBlockReason.UNCONFIRMED },
            report.reasons(),
        )
        assertEquals(listOf(expired), report.blockers.filter { it.expiredAt != null }.map { it.assetId })
    }

    /** 공개할 때 만료된 권리는 지금 유효해도 막는다. 지난 시각을 물어도 이미 만료된 것이 되살아나지 않는다. */
    @Test
    fun `rights are checked at the time of publication`() {
        val end = Instant.parse("2126-01-01T00:00:00Z")
        val (dated, open, over) = List(3) { jdbc.addVideo(channel) }
        cleared(dated, "expiresAt" to "$end")
        cleared(open)
        jdbc.addVideoRightsUntil(over, evidence, owner, "now()")
        fun blocked(file: UUID, at: Instant?) = check.check(channel, listOf(file), at).reasons()[file]

        listOf(null, end.minusNanos(1000), Instant.EPOCH).forEach { assertEquals(null, blocked(dated, it), "$it") }
        listOf(end, end.plusSeconds(1)).forEach { assertEquals(AssetRightsBlockReason.EXPIRED, blocked(dated, it), "$it") }
        assertEquals(end, check.check(channel, listOf(dated), end).blockers.single().expiredAt)
        assertEquals(null, blocked(open, end.plusSeconds(1)))
        listOf(null, Instant.EPOCH).forEach { assertEquals(AssetRightsBlockReason.EXPIRED, blocked(over, it), "$it") }
    }

    private fun cleared(video: UUID, vararg changes: Pair<String, Any?>): UUID =
        confirmAssetRights(port, session, video, clearedVideo(evidence, *changes)).assetRights(201).rightsId

    private fun AssetRightsReport.reasons() = blockers.associate { it.assetId to it.reason }
}
