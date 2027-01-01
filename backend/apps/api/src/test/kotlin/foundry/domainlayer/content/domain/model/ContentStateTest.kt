package foundry.domainlayer.content.domain.model

import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.support.defaultSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** `docs/contracts.md` 의 콘텐츠 상태 표와 같아야 한다. */
class ContentStateTest {
    /** 현재 | 다음 | 새 revision 을 저장하면(빈칸은 저장할 수 없음) */
    private val table = """
        DRAFT                     | RESEARCH_READY AWAITING_SCRIPT_REVIEW  | DRAFT
        RESEARCH_READY            | CLAIMS_VERIFIED AWAITING_SCRIPT_REVIEW | RESEARCH_READY
        CLAIMS_VERIFIED           | SCRIPT_READY AWAITING_SCRIPT_REVIEW    | CLAIMS_VERIFIED
        SCRIPT_READY              | AWAITING_SCRIPT_REVIEW    | SCRIPT_READY
        AWAITING_SCRIPT_REVIEW    | SCRIPT_READY ASSETS_PENDING | SCRIPT_READY
        ASSETS_PENDING            | RENDER_READY              | SCRIPT_READY
        RENDER_READY              | RENDERING                 | SCRIPT_READY
        RENDERING                 | REVIEW_REQUIRED           | SCRIPT_READY
        REVIEW_REQUIRED           | APPROVED                  | SCRIPT_READY
        APPROVED                  | UPLOAD_PRIVATE_PENDING    | SCRIPT_READY
        UPLOAD_PRIVATE_PENDING    | PRIVATE_UPLOADED          |
        PRIVATE_UPLOADED          | PUBLISH_APPROVAL_REQUIRED |
        PUBLISH_APPROVAL_REQUIRED | SCHEDULED PUBLISHED       |
        SCHEDULED                 | PUBLISHED                 |
        PUBLISHED                 |                           |
        BLOCKED                   |                           |
        CANCELLED                 |                           |
        CORRECTION_REQUIRED       |                           |
    """.trimIndent().lines().map { line -> line.split("|").map { it.trim() } }

    @Test
    fun `only the listed transitions are allowed`() {
        assertEquals(ContentState.entries.map { it.name }, table.map { it[0] })
        val expected = table.associate { it[0] to it[1].split(" ").filter(String::isNotEmpty) }
        val actual = ContentState.entries.associate { state ->
            state.name to ContentState.entries.filter(state::canMoveTo).map { it.name }
        }
        assertEquals(expected, actual)
    }

    @Test
    fun `new revision never moves the content forward`() {
        val expected = table.associate { it[0] to it[2].ifEmpty { null } }
        assertEquals(expected, ContentState.entries.associate { it.name to it.afterNewRevision()?.name })
        ContentState.entries.forEach { state ->
            val next = state.afterNewRevision() ?: return@forEach
            // 대본 반려만 새 revision 과 같은 자리로 돌아간다
            assertEquals(state == ContentState.AWAITING_SCRIPT_REVIEW, state.canMoveTo(next), "$state")
            // 다시 저장해도 같은 자리다
            assertEquals(next, next.afterNewRevision(), "$state")
        }
    }

    /** P3-51. 검수를 지난 대본은 요청하지 않고 다시 결정한다. */
    @Test
    fun `review is requested only before the script is reviewed`() {
        val requested = ContentState.entries.associateWith { it.afterReviewRequest() }.filterValues { it != null }
        val before = listOf("DRAFT", "RESEARCH_READY", "CLAIMS_VERIFIED", "SCRIPT_READY", "AWAITING_SCRIPT_REVIEW")
        assertEquals(before.associateWith { "AWAITING_SCRIPT_REVIEW" }, requested.entries.associate { "${it.key}" to "${it.value}" })
        // 표가 허용하는 전이이고, 이미 기다리면 제자리다. 새 대본을 저장할 수 있는 상태를 벗어나지 않는다
        requested.forEach { (state, next) ->
            assertTrue(next == state || state.canMoveTo(checkNotNull(next)), "$state")
            assertTrue(!state.canReviewScriptAgain() && state.afterNewRevision() != null, "$state")
        }
    }

    /** P3-64. 완성본을 보고 고르는 것이라 합성하는 동안과 업로드를 시작한 뒤에는 받지 않는다. */
    @Test
    fun `a scene is made again after the video is finished and before it is uploaded`() {
        val remade = ContentState.entries.associateWith { it.afterSceneRemake() }.filterValues { it != null }
        assertEquals(
            listOf("ASSETS_PENDING", "REVIEW_REQUIRED", "APPROVED").associateWith { "RENDER_READY" },
            remade.entries.associate { "${it.key}" to "${it.value}" },
        )
    }

    @Test
    fun `script is decided only while it waits for the review`() {
        val decided = ContentState.entries.associateWith { state ->
            ApprovalDecision.entries.map { state.afterScriptDecision(it, again = null) }
        }
        assertEquals(
            mapOf(ContentState.AWAITING_SCRIPT_REVIEW to listOf(ContentState.ASSETS_PENDING, ContentState.SCRIPT_READY)),
            decided.filterValues { it != listOf(null, null) },
        )
        decided.forEach { (state, next) -> assertTrue(next.filterNotNull().all(state::canMoveTo), "$state") }
    }

    /** P3-36. 검수를 지나고 업로드를 시작하기 전에만, 승인이 없거나 목소리가 달라졌을 때 다시 결정한다. */
    @Test
    fun `script that passed its review is decided again only without an approval or with another voice`() {
        val silent = defaultSettings
        val spoken = defaultSettings.copy(voiceId = "fake-ko")
        val none = null to listOf(null, null)
        val again = ReapprovalReason.NO_EFFECTIVE_APPROVAL to listOf(ContentState.ASSETS_PENDING, ContentState.SCRIPT_READY)
        val voice = ReapprovalReason.VOICE_CHANGED to listOf(ContentState.ASSETS_PENDING, null)
        val cases = listOf(null to again, approval(silent) to none, approval(spoken) to voice, approval(null) to voice)
        val reviewed = listOf("ASSETS_PENDING", "RENDER_READY", "RENDERING", "REVIEW_REQUIRED", "APPROVED")
        for (state in ContentState.entries - ContentState.AWAITING_SCRIPT_REVIEW) {
            for ((effective, expected) in cases) {
                val reason = content(state).reapprovalReason(effective, silent)
                val next = ApprovalDecision.entries.map { state.afterScriptDecision(it, reason) }
                assertEquals(if (state.name in reviewed) expected else none, reason to next, "$state")
                assertNull(content(state, archivedAt = Instant.EPOCH).reapprovalReason(effective, silent), "$state")
            }
        }
        // 첫 검수를 기다리면 다시 하는 것이 아니다
        cases.forEach { (effective, _) ->
            assertNull(content(ContentState.AWAITING_SCRIPT_REVIEW).reapprovalReason(effective, silent))
        }
    }

    /** P3-56. 반려하면 1차 확인을 다시 받을 수 있는 자리로 간다. 앞으로 가는 것이 아니라 전이 표에는 없다. */
    @Test
    fun `the final video is decided only while it waits for the review`() {
        val decided = ContentState.entries.associateWith { state -> ApprovalDecision.entries.map(state::afterFinalVideoDecision) }
        assertEquals(
            mapOf(ContentState.REVIEW_REQUIRED to listOf(ContentState.APPROVED, ContentState.ASSETS_PENDING)),
            decided.filterValues { it != listOf(null, null) },
        )
        assertTrue(ContentState.REVIEW_REQUIRED.canMoveTo(ContentState.APPROVED))
        assertEquals(ContentState.RENDER_READY, ContentState.ASSETS_PENDING.afterFirstReview())
    }

    /** P3-56. 이 밖의 상태에 남은 최종 영상 승인은 거둔 것이다. */
    @Test
    fun `the final video stays approved from its approval to the publication`() {
        val approved = listOf("APPROVED", "UPLOAD_PRIVATE_PENDING", "PRIVATE_UPLOADED", "PUBLISH_APPROVAL_REQUIRED", "SCHEDULED", "PUBLISHED")
        assertEquals(approved, ContentState.entries.filter { it.isFinalVideoApproved() }.map { it.name })
    }

    private val revision = RevisionSummary(UUID.randomUUID(), 1, "제목", 1, "0".repeat(64), Instant.EPOCH, claims = null)

    private fun content(state: ContentState, archivedAt: Instant? = null) = Content(
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "주제", state, version = 1, revision, Instant.EPOCH, Instant.EPOCH, archivedAt,
    )

    /** [settings] 로 승인한 결정. null 이면 제작 설정을 적지 않던 때의 승인이다. */
    private fun approval(settings: ProductionSettingsValues?) = ScriptApproval(
        UUID.randomUUID(), revision, scriptSubjectHash(revision, evidenceApprovalId = null), ApprovalDecision.APPROVE, notes = null, Instant.EPOCH,
        onCurrentRevision = true, settings?.let { ApprovedProductionSettings(1, it, "Asia/Seoul", usingDefaults = false) },
    )
}
