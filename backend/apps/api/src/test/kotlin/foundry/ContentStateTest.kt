package foundry

import foundry.application.content.ApprovalDecision
import foundry.application.content.ContentState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** `docs/contracts.md` 의 콘텐츠 상태 표와 같아야 한다. */
class ContentStateTest {
    /** 현재 | 다음 | 새 revision 을 저장하면(빈칸은 저장할 수 없음) */
    private val table = """
        DRAFT                     | RESEARCH_READY            | DRAFT
        RESEARCH_READY            | CLAIMS_VERIFIED           | RESEARCH_READY
        CLAIMS_VERIFIED           | SCRIPT_READY              | CLAIMS_VERIFIED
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

    @Test
    fun `script is decided only while it waits for the review`() {
        val decided = ContentState.entries.associateWith { state -> ApprovalDecision.entries.map(state::afterScriptDecision) }
        assertEquals(
            mapOf(ContentState.AWAITING_SCRIPT_REVIEW to listOf(ContentState.ASSETS_PENDING, ContentState.SCRIPT_READY)),
            decided.filterValues { it != listOf(null, null) },
        )
        decided.forEach { (state, next) -> assertTrue(next.filterNotNull().all(state::canMoveTo), "$state") }
    }
}
