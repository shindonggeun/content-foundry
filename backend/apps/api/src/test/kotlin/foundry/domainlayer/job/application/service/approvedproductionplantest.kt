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

    private fun line(scene: Int, text: String) = SpokenLine(id(scene), stableHash(text))
    private val narration = NarrationLines(id(40), (1..4).map { line(it, "문장 $it") })

    private fun review(
        rows: List<Scene> = scenes,
        routes: List<SceneProduction> = choices,
        digest: String = hash,
        revisionId: UUID = revision,
        expiresAt: Instant = at.plusSeconds(60),
        claims: ClaimSetDigest? = null,
        evidenceApproval: UUID? = null,
        lines: NarrationLines = narration,
    ) = ProductionReview(
        channel,
        Revision(channel, content, RevisionSummary(revisionId, 2, "제목", rows.size, digest, at, claims), rows, null, null),
        SubjectVersion(id(20), 1, stableHash("topic")),
        SubjectVersion(id(21), 2, stableHash("bundle")),
        evidenceApproval,
        SubjectVersion(id(22), 3, stableHash("generation")),
        expiresAt,
        routes,
        lines,
    )

    private val current = review()
    private val approvals = current.targets.map { (kind, target) ->
        FirstApproval(id(30 + kind.ordinal), channel, content, kind, target, ApprovalDecision.APPROVE)
    }

    private fun plan(input: ProductionReview = current, decisions: List<FirstApproval> = approvals) =
        ApprovedProductionPlan.build(input, decisions, at)

    /** 바뀐 검토를 같은 기록 ID로 승인한다. 키의 차이는 대상의 차이에서만 온다. */
    private fun approved(input: ProductionReview) =
        plan(input, approvals.map { it.copy(target = input.targets.getValue(it.subject)) })

    @Test
    fun `each approval must be present exactly once and match the current scope identity version and hash`() {
        val scriptHash = stableHash("approval-script-v1", "revisionId", "$revision", "contentHash", hash)
        assertEquals(scriptHash, current.targets.getValue(FirstSubject.SCRIPT).hash)
        // 연결이 바뀌면 앞의 대본 승인으로 제작하지 않는다
        val links = ClaimSetDigest(1, stableHash("links"), id(20), researchRevision = 2)
        val evidenceId = approvals.single { it.subject == FirstSubject.EVIDENCE }.approvalId
        val linked = review(claims = links, evidenceApproval = evidenceId)
        assertThrows<IllegalArgumentException> { plan(linked) }
        // 연결이 있으면 근거 승인이 있어야 하고, 검토한 근거가 연결한 회차여야 한다
        assertThrows<IllegalArgumentException> { review(claims = links) }
        assertThrows<IllegalArgumentException> {
            review(claims = links.copy(researchRevision = 1), evidenceApproval = evidenceId)
        }
        approved(linked)
        // 근거를 다시 승인하면 대본도 다시 승인하고, 근거 결정도 그 승인이어야 한다
        val renewed = review(claims = links, evidenceApproval = id(51))
        val linkedApprovals = approvals.map { it.copy(target = linked.targets.getValue(it.subject)) }
        assertThrows<IllegalArgumentException> { plan(renewed, linkedApprovals) }
        assertThrows<IllegalArgumentException> { approved(renewed) }
        // 연결이 없으면 근거 승인을 견주지 않는다
        plan(review(evidenceApproval = id(51)))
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
            val speech = ready.single { it.kind == SPEECH && it.lineKey == stableHash("문장 ${scene.seq}") }
            assertEquals(null, speech.sceneId)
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
        val plan = approved(automatic)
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
                val lineKey = stableHash("문장 ${scene.seq}")
                done += plan.tasks.filter { it.sceneId == scene.id || it.lineKey == lineKey }.map { it.key }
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

    @Test
    fun `every distinct line gets one speech and captions wait for all speech of their scene`() {
        // 장면 1은 세 줄이고 그 안에서 한 문구가 되풀이된다. 장면 3은 장면 1의 문구를 함께 쓴다.
        val lines = listOf(
            line(1, "가"), line(1, "나"), line(1, "가"), line(2, "다"), line(3, "나"), line(3, "라"), line(4, "마"),
        )
        val plan = approved(review(lines = NarrationLines(id(40), lines)))
        val speeches = plan.tasks.filter { it.kind == SPEECH }
        assertEquals(listOf("가", "나", "다", "라", "마").map { stableHash(it) }, speeches.map { it.lineKey })
        assertTrue(speeches.all { it.sceneId == null && it.dependencies.isEmpty() })
        assertTrue(plan.tasks.filter { it.kind != SPEECH }.all { it.lineKey == null })
        assertEquals(plan.tasks.size, plan.tasks.map { it.key }.distinct().size)
        for (speech in speeches) {
            assertEquals(stableHash("production-step-v2", plan.key, "SPEECH", "", speech.lineKey!!), speech.key)
        }

        fun speech(text: String) = speeches.single { it.lineKey == stableHash(text) }.key
        val captions = plan.tasks.filter { it.kind == CAPTIONS }.associate { it.sceneId to it.dependencies }
        assertEquals(
            mapOf(
                id(1) to setOf(speech("가"), speech("나")),
                id(2) to setOf(speech("다")),
                id(3) to setOf(speech("나"), speech("라")),
                id(4) to setOf(speech("마")),
            ),
            captions,
        )

        fun openCaptions(vararg done: String) =
            plan.ready(done.map { speech(it) }.toSet()).filter { it.kind == CAPTIONS }.map { it.sceneId }
        assertEquals(emptyList<UUID>(), openCaptions("가", "라"))
        assertEquals(listOf(id(1)), openCaptions("가", "나"))
        assertEquals(listOf(id(3)), openCaptions("나", "라"))
        assertEquals(listOf(id(1), id(3)), openCaptions("가", "나", "라"))
    }

    @Test
    fun `changing only the narration lines invalidates the approval and every step key`() {
        val before = plan()
        val lines = narration.lines
        for (changed in listOf(
            narration.copy(trackId = id(41)),
            narration.copy(lines = lines.dropLast(1) + line(4, "다르게 읽기")),
            narration.copy(lines = lines + line(4, "더한 줄")),
            narration.copy(lines = lines + lines.last()),
            narration.copy(lines = lines.reversed()),
        )) {
            val input = review(lines = changed)
            for (subject in FirstSubject.entries - FirstSubject.PRODUCTION) {
                assertEquals(current.targets.getValue(subject), input.targets.getValue(subject))
            }
            assertThrows<IllegalArgumentException> { plan(input) }
            val after = approved(input)
            assertNotEquals(before.key, after.key)
            assertTrue(before.tasks.map { it.key }.intersect(after.tasks.map { it.key }.toSet()).isEmpty())
        }
    }

    @Test
    fun `scenes without lines and lines of unknown scenes are rejected`() {
        val lines = narration.lines
        for (invalid in listOf(emptyList(), lines.dropLast(1), lines + line(99, "모르는 장면"), lines.dropLast(1) + line(99, "문장 4"))) {
            assertThrows<IllegalArgumentException> { review(lines = NarrationLines(id(40), invalid)) }
        }
        assertThrows<IllegalArgumentException> { SpokenLine(id(1), "wrong") }
    }
}
