package foundry.domainlayer.publishing.domain.model

import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.render.domain.model.FinishedRender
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

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 규칙을 바꾸면 접두어를 올린다. 그 접두어의 승인이 모두 무효가 된다. */
    @Test
    fun `stored approvals stay valid`() {
        assertEquals("55f923dd1b49a5e80aebaf22c5f07cbeac9b536f12bc12c5d85abc3be0d8955a", hash())
        assertEquals("dcc4020c632025ceff88aefe2371401d8f7147a6aaa431b092a475a60406fbc7", hash(soundPlan = soundPlan))
    }

    @Test
    fun `every bound value changes the hash`() {
        val other = UUID.randomUUID()
        val hashes = listOf(
            hash(), hash(render = other), hash(production = other), hash(revision = other), hash(contentHash = "d"), hash(output = "d"),
            hash(timeline = "d"), hash(soundPlan = soundPlan), hash(soundPlan = "$other"), hash(soundPlan = ""),
        )
        assertEquals(hashes.size, hashes.toSet().size)
    }

    private fun hash(
        render: UUID = this.render, production: UUID = this.production, revision: UUID = this.revision, contentHash: String = "a",
        output: String = "b", timeline: String = "c", soundPlan: String? = null,
    ) = finalVideoSubjectHash(
        FinishedRender(
            render, UUID.randomUUID(), production, UUID.randomUUID(), output.repeat(64), 1, 1, mock = false, timeline.repeat(64), soundPlan,
            inputIds = null, Instant.EPOCH,
        ),
        RevisionSummary(revision, 1, "제목", 2, contentHash.repeat(64), Instant.EPOCH, claims = null),
    )
}
