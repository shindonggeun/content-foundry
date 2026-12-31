package foundry.domainlayer.publishing.domain.model

import foundry.domainlayer.asset.domain.model.AssetRightsBlockReason
import foundry.domainlayer.asset.domain.model.AssetRightsBlocker
import foundry.domainlayer.asset.domain.model.AssetRightsReport
import foundry.domainlayer.audio.domain.model.RightsBlockReason
import foundry.domainlayer.audio.domain.model.RightsBlocker
import foundry.domainlayer.audio.domain.model.SoundPlanCheck
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionApprovals
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RecordedSoundPlan
import foundry.domainlayer.render.domain.model.RenderFiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** P3-56: 최종 영상 승인이 묶이는 해시. */
class FinalVideoTest {
    private val render = UUID.fromString("3f2b9c1e-8a4d-4c5f-9b7a-1d2e3f405162")
    private val production = UUID.fromString("7c9a1f04-52d3-4e8b-a6c0-91b27f3e5d18")
    private val revision = UUID.fromString("b1d6e0a2-3c4f-4a5b-8c7d-6e5f40312213")
    private val soundPlan = "0e9c8b7a-6f5d-4c3b-a291-8071605f4e3d"
    private val rights = listOf("d2f1a0b9-c8e7-4d6c-b5a4-93827160f5e4", "4a5b6c7d-8e9f-4012-b345-6789abcdef01").map(UUID::fromString)

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸면 접두어를 올린다. 그 접두어의 승인이 모두 무효가 된다. */
    @Test
    fun `stored approvals stay valid`() {
        assertEquals("55f923dd1b49a5e80aebaf22c5f07cbeac9b536f12bc12c5d85abc3be0d8955a", hash())
        assertEquals("dcc4020c632025ceff88aefe2371401d8f7147a6aaa431b092a475a60406fbc7", hash(soundPlan = soundPlan))
        assertEquals("d6ff352bde77df011a558f63b3142464c5975b20d7effa91b68bc9e4db1ed4b5", hash(soundPlan = soundPlan, rights = emptyList()))
        assertEquals("ec9706879b0105efd29033bbb6befb7ec1ddfcab48694d158870af491a733873", hash(soundPlan = soundPlan, rights = rights))
        assertEquals("1e3d01b0681f43cc97395a83f2a935e7c9b62cc12d08cf77fadea8c17f0d582a", hash(videos = rights))
        assertEquals("3c73c810b70d7d6f2b8ad5cf4f3457202e0b9e03bfbf046cde4eae1361ccc25c", hash(soundPlan = soundPlan, rights = rights, videos = rights.take(1)))
    }

    @Test
    fun `every bound value changes the hash`() {
        val other = UUID.randomUUID()
        val hashes = listOf(
            hash(), hash(render = other), hash(production = other), hash(revision = other), hash(contentHash = "d"), hash(output = "d"),
            hash(timeline = "d"), hash(soundPlan = soundPlan), hash(soundPlan = "$other"), hash(soundPlan = ""),
            hash(soundPlan = soundPlan, rights = emptyList()), hash(soundPlan = soundPlan, rights = rights),
            hash(soundPlan = soundPlan, rights = rights.reversed()), hash(soundPlan = soundPlan, rights = rights.take(1)),
            hash(videos = emptyList()), hash(videos = rights), hash(videos = rights.reversed()), hash(videos = rights.take(1)),
            hash(soundPlan = soundPlan, videos = rights), hash(soundPlan = soundPlan, rights = rights, videos = rights),
        )
        assertEquals(hashes.size, hashes.toSet().size)
    }

    /** 막힌 계획이나 영상의 권리 기록은 빠진 것이 있을 수 있어 묶지 않는다. 승인할 수 없으므로 구별하지 않아도 된다. */
    @Test
    fun `the rights are bound only while everything may be published`() {
        val blocker = RightsBlocker(UUID.randomUUID(), UUID.randomUUID(), "소리", RightsBlockReason.EXPIRED, Instant.EPOCH)
        val production = Production(
            production, UUID.randomUUID(), UUID.randomUUID(), revision, 1,
            ProductionApprovals(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()),
        )
        val used = rights.take(1)
        fun video(sound: RightsBlocker? = null, clip: AssetRightsBlocker? = null, complete: Boolean = true) = FinalVideo(
            finished(soundPlan = soundPlan), production, summary(), SoundPlanCheck(listOfNotNull(sound), emptyList(), rights),
            RenderFiles(emptyList(), AssetRightsReport(listOfNotNull(clip), emptyList(), used), complete),
        )
        val expired = AssetRightsBlocker(UUID.randomUUID(), AssetRightsBlockReason.EXPIRED, Instant.EPOCH)
        assertEquals(hash(soundPlan = soundPlan, rights = rights, videos = used), video().subjectHash)
        assertEquals(hash(soundPlan = soundPlan, videos = used), video(sound = blocker).subjectHash)
        assertEquals(hash(soundPlan = soundPlan, rights = rights), video(clip = expired).subjectHash)
        assertEquals(hash(soundPlan = soundPlan, rights = rights), video(complete = false).subjectHash)
    }

    private fun hash(
        render: UUID = this.render, production: UUID = this.production, revision: UUID = this.revision, contentHash: String = "a",
        output: String = "b", timeline: String = "c", soundPlan: String? = null, rights: List<UUID>? = null,
        videos: List<UUID>? = null,
    ) = finalVideoSubjectHash(finished(render, production, output, timeline, soundPlan), summary(revision, contentHash), rights, videos)

    private fun finished(
        render: UUID = this.render, production: UUID = this.production, output: String = "b", timeline: String = "c", soundPlan: String?,
    ) = FinishedRender(
        render, UUID.randomUUID(), production, UUID.randomUUID(), output.repeat(64), 1, 1, mock = false, timeline.repeat(64),
        soundPlan?.let { RecordedSoundPlan(it, id = null, assetIds = emptySet()) }, inputIds = null, Instant.EPOCH,
    )

    private fun summary(revision: UUID = this.revision, contentHash: String = "a") =
        RevisionSummary(revision, 1, "제목", 2, contentHash.repeat(64), Instant.EPOCH, claims = null)
}
