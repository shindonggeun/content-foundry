package foundry.domainlayer.job.application.service

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimSetDigest
import foundry.domainlayer.content.domain.model.Revision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.Scene
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.SceneTool
import foundry.domainlayer.content.domain.model.contentHash
import foundry.domainlayer.job.application.service.ProductionStepKind.CAPTIONS
import foundry.domainlayer.job.application.service.ProductionStepKind.IMAGE
import foundry.domainlayer.job.application.service.ProductionStepKind.MANUAL_VIDEO
import foundry.domainlayer.job.application.service.ProductionStepKind.QC
import foundry.domainlayer.job.application.service.ProductionStepKind.RENDER
import foundry.domainlayer.job.application.service.ProductionStepKind.SPEECH
import foundry.domainlayer.job.application.service.ProductionStepKind.VIDEO
import foundry.global.hash.stableHash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.UUID

class ApprovedProductionPlanTest {
    private fun id(n: Int) = UUID(0, n.toLong())
    private val at = Instant.parse("2026-12-30T00:00:00Z")
    private val channel = id(10)
    private val content = id(11)
    private val revision = id(12)
    private val scenes = (1..4).map { Scene(id(it), it, SceneDraft(5000, "문장 $it", "자막 $it", "그림", "영상")) }
    private val tool = SceneTool(id(4), VideoTool.MUSE, 0, 1)
    private val choices = listOf(
        SceneProduction(id(1), VisualRoute.IMAGE),
        SceneProduction(id(2), VisualRoute.VIDEO),
        SceneProduction(id(3), VisualRoute.IMAGE_TO_VIDEO),
        SceneProduction(id(4), VisualRoute.MANUAL_VIDEO, tool),
    )
    private val hash = contentHash(RevisionDraft("제목", scenes.map { it.content }))

    private fun review(
        rows: List<Scene> = scenes,
        routes: List<SceneProduction> = choices,
        digest: String = hash,
        revisionId: UUID = revision,
        expiresAt: Instant = at.plusSeconds(60),
        claims: ClaimSetDigest? = null,
    ) = ProductionReview(
        channel,
        Revision(content, RevisionSummary(revisionId, 2, "제목", rows.size, digest, at, claims), rows, null, null),
        SubjectVersion(id(20), 1, stableHash("topic")),
        SubjectVersion(id(21), 2, stableHash("bundle")),
        SubjectVersion(id(22), 3, stableHash("generation")),
        expiresAt,
        routes,
    )

    private val current = review()
    private val approvals = current.targets.map { (kind, target) ->
        FirstApproval(id(30 + kind.ordinal), channel, content, kind, target, ApprovalDecision.APPROVE)
    }

    private fun plan(input: ProductionReview = current, decisions: List<FirstApproval> = approvals) =
        ApprovedProductionPlan.build(input, decisions, at)

    @Test
    fun `each approval must be present exactly once and match the current scope identity version and hash`() {
        val scriptHash = stableHash("approval-script-v1", "revisionId", "$revision", "contentHash", hash)
        assertEquals(scriptHash, current.targets.getValue(FirstSubject.SCRIPT).hash)
        // 연결이 바뀌면 앞의 대본 승인으로 제작하지 않는다
        assertThrows<IllegalArgumentException> { plan(review(claims = ClaimSetDigest(1, stableHash("links")))) }
        for (original in approvals) {
            val rest = approvals - original
            val target = original.target
            assertThrows<IllegalArgumentException> { plan(decisions = rest) }
            for (invalid in listOf(
                rest.first(),
                original.copy(approvalId = rest.first().approvalId),
                original.copy(decision = ApprovalDecision.REJECT),
                original.copy(channelId = id(99)),
                original.copy(contentId = id(99)),
                original.copy(target = target.copy(id = id(99))),
                original.copy(target = target.copy(version = target.version + 1)),
                original.copy(target = target.copy(hash = stableHash("changed"))),
            )) {
                assertThrows<IllegalArgumentException> { plan(decisions = rest + invalid) }
            }
        }
        assertThrows<IllegalArgumentException> { plan(decisions = approvals + approvals.first()) }
        assertThrows<IllegalArgumentException> { SubjectVersion(id(1), 0, hash) }
        assertThrows<IllegalArgumentException> { SubjectVersion(id(1), 1, "wrong") }
    }

    @Test
    fun `empty repeated missing or altered scenes are rejected before planning`() {
        assertThrows<IllegalArgumentException> { review(emptyList(), emptyList(), contentHash(RevisionDraft("제목", emptyList()))) }
        val first = scenes.first()
        for (invalid in listOf(
            Scene(id(2), 1, first.content),
            Scene(id(1), 2, first.content),
            Scene(id(1), 5, first.content),
            Scene(id(1), 1, first.content.copy(narration = "수정")),
        )) {
            assertThrows<IllegalArgumentException> { review(listOf(invalid) + scenes.drop(1)) }
        }
        assertThrows<IllegalArgumentException> { review(routes = choices.dropLast(1)) }
        assertThrows<IllegalArgumentException> { review(routes = choices.dropLast(1) + choices.first()) }
        assertThrows<IllegalArgumentException> { review(routes = choices.dropLast(1) + choices.first().copy(sceneId = id(99))) }
        assertThrows<IllegalArgumentException> { plan(review(revisionId = id(99))) }
    }

    @Test
    fun `expiry and visual selection changes invalidate the reviewed plan`() {
        assertThrows<IllegalArgumentException> { ApprovedProductionPlan.build(current, approvals, current.expiresAt) }
        assertThrows<IllegalArgumentException> { plan(review(expiresAt = at.plusSeconds(61))) }
        for (change in listOf(
            SceneProduction(id(4), VisualRoute.VIDEO),
            choices.last().copy(manual = tool.copy(tool = VideoTool.GOOGLE_FLOW)),
            choices.last().copy(manual = tool.copy(version = 1)),
            choices.last().copy(manual = tool.copy(settingsVersion = 2)),
        )) {
            assertThrows<IllegalArgumentException> { plan(review(routes = choices.dropLast(1) + change)) }
        }
        assertThrows<IllegalArgumentException> { choices.last().copy(manual = null) }
        assertThrows<IllegalArgumentException> { choices.last().copy(manual = tool.copy(sceneId = id(1))) }
    }

    @Test
    fun `replaying approvals is deterministic while reapproval isolates previous results`() {
        val first = plan()
        val replay = plan(review(scenes.reversed(), choices.reversed()), approvals.reversed())
        assertEquals(first.key, replay.key)
        assertEquals(first.tasks, replay.tasks)
        assertEquals(first.tasks.size, first.tasks.map { it.key }.distinct().size)
        val next = plan(decisions = approvals.map {
            if (it.subject == FirstSubject.SCRIPT) it.copy(approvalId = id(99)) else it
        })
        assertNotEquals(first.key, next.key)
        assertEquals(next.ready(emptySet()), next.ready(first.tasks.map { it.key }.toSet()))
    }

    @Test
    fun `manual video never dispatches and every caption needs its own speech`() {
        val plan = plan()
        val ready = plan.ready(emptySet())
        assertEquals(listOf(IMAGE, SPEECH, VIDEO, SPEECH, IMAGE, SPEECH, SPEECH), ready.map { it.kind })
        val waiting = plan.waitingForVideo(emptySet()).single()
        assertEquals(MANUAL_VIDEO, waiting.kind)
        assertEquals(id(4), waiting.sceneId)
        val completed = ready.map { it.key }.toSet()
        val next = plan.ready(completed)
        for (scene in scenes) {
            val speech = ready.single { it.sceneId == scene.id && it.kind == SPEECH }
            assertEquals(setOf(speech.key), next.single { it.sceneId == scene.id && it.kind == CAPTIONS }.dependencies)
        }
        val image = ready.single { it.sceneId == id(3) && it.kind == IMAGE }
        assertEquals(setOf(image.key), next.single { it.kind == VIDEO && it.sceneId == id(3) }.dependencies)
        val automatic = completed + next.map { it.key }
        assertTrue(plan.ready(automatic).isEmpty())
        assertTrue(plan.waitingForVideo(automatic + waiting.key).isEmpty())
        assertEquals(RENDER, plan.ready(automatic + waiting.key).single().kind)
    }

    @Test
    fun `automatic scenes reach one render then QC using only fake completion keys`() {
        val automatic = review(routes = choices.dropLast(1) + SceneProduction(id(4), VisualRoute.VIDEO))
        val decisions = approvals.map { it.copy(target = automatic.targets.getValue(it.subject)) }
        val plan = plan(automatic, decisions)
        val done = mutableSetOf<String>()
        assertTrue(plan.waitingForVideo(done).isEmpty())
        val rounds = buildList {
            repeat(4) {
                val ready = plan.ready(done)
                add(ready.map { it.kind })
                ready.reversed().forEach { assertTrue(done.add(it.key)) }
            }
        }
        assertEquals(listOf(IMAGE, SPEECH, VIDEO, SPEECH, IMAGE, SPEECH, VIDEO, SPEECH), rounds[0])
        assertEquals(listOf(CAPTIONS, CAPTIONS, VIDEO, CAPTIONS, CAPTIONS), rounds[1])
        assertEquals(listOf(RENDER), rounds[2])
        assertEquals(listOf(QC), rounds[3])
        assertEquals(plan.tasks.size, done.size)
        assertTrue(plan.ready(done).isEmpty())
    }

    @Test
    fun `scene completion order and duplicate notifications yield one render key then QC`() {
        val plan = plan()
        val render = plan.tasks.single { it.kind == RENDER }
        for (order in listOf(scenes, scenes.reversed())) {
            val done = mutableSetOf<String>()
            for (scene in order) {
                assertTrue(plan.ready(done).none { it.kind == RENDER })
                done += plan.tasks.filter { it.sceneId == scene.id }.map { it.key }
            }
            repeat(2) { assertEquals(listOf(render), plan.ready(done)) }
            assertTrue(plan.ready(done, setOf(render.key)).isEmpty())
            val qc = plan.ready(done + render.key).single()
            assertEquals(QC, qc.kind)
            assertTrue(plan.ready(done + render.key + qc.key).isEmpty())
            for (key in done) {
                assertTrue(plan.ready(done - key + render.key).none { it.kind == QC || it.kind == RENDER })
            }
        }
    }
}
