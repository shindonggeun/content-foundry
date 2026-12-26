package foundry.application.content

/** 지금 상태에서는 새 revision 을 저장할 수 없다. */
class ContentStateConflictException(val state: ContentState) :
    RuntimeException("지금 콘텐츠 상태에서는 할 수 없습니다: $state")

/** `contracts/openapi.yaml` 의 `ContentState` 와 같다. 전이 표는 `docs/contracts.md` 에 있다. */
enum class ContentState {
    DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW,
    ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED,
    UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
    BLOCKED, CANCELLED, CORRECTION_REQUIRED;

    /** 다음 단계로 갈 수 있는가. 되돌아가는 전이는 [afterNewRevision] 뿐이다. */
    fun canMoveTo(next: ContentState): Boolean = next in when (this) {
        DRAFT -> setOf(RESEARCH_READY)
        RESEARCH_READY -> setOf(CLAIMS_VERIFIED)
        CLAIMS_VERIFIED -> setOf(SCRIPT_READY)
        SCRIPT_READY -> setOf(AWAITING_SCRIPT_REVIEW)
        AWAITING_SCRIPT_REVIEW -> setOf(ASSETS_PENDING)
        ASSETS_PENDING -> setOf(RENDER_READY)
        RENDER_READY -> setOf(RENDERING)
        RENDERING -> setOf(REVIEW_REQUIRED)
        REVIEW_REQUIRED -> setOf(APPROVED)
        APPROVED -> setOf(UPLOAD_PRIVATE_PENDING)
        UPLOAD_PRIVATE_PENDING -> setOf(PRIVATE_UPLOADED)
        PRIVATE_UPLOADED -> setOf(PUBLISH_APPROVAL_REQUIRED)
        PUBLISH_APPROVAL_REQUIRED -> setOf(SCHEDULED, PUBLISHED)
        SCHEDULED -> setOf(PUBLISHED)
        PUBLISHED, BLOCKED, CANCELLED, CORRECTION_REQUIRED -> emptySet()
    }

    /**
     * 새 revision 을 저장한 뒤의 상태. 저장할 수 없는 상태면 null.
     *
     * 앞으로 밀지 않는다. 검수를 요청한 뒤였다면 [SCRIPT_READY] 로 되돌려, 바뀐 대본을 다시 검수하게 한다.
     */
    fun afterNewRevision(): ContentState? = when (this) {
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY -> this
        AWAITING_SCRIPT_REVIEW, ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED -> SCRIPT_READY
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> null
    }
}
