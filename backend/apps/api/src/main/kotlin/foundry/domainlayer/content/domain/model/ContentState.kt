package foundry.domainlayer.content.domain.model

/** 지금 콘텐츠를 바꿀 수 없다. 상태가 맞지 않거나, 서버가 받는 큰 요청이 많다. [message] 로 구분한다. */
class ContentStateConflictException(override val message: String) : RuntimeException(message) {
    constructor(state: ContentState) : this("지금 콘텐츠 상태에서는 할 수 없습니다: $state")
}

/** `contracts/openapi.yaml` 의 `ContentState` 와 같다. 전이 표는 `docs/contracts.md` 에 있다. */
enum class ContentState {
    DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW,
    ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED,
    UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
    BLOCKED, CANCELLED, CORRECTION_REQUIRED;

    /** 다음 단계로 갈 수 있는가. 대본 반려도 여기에 있다. 나머지 되돌아가는 전이는 아래의 `after` 함수들이 정한다. */
    fun canMoveTo(next: ContentState): Boolean = next in when (this) {
        DRAFT -> setOf(RESEARCH_READY, AWAITING_SCRIPT_REVIEW)
        RESEARCH_READY -> setOf(CLAIMS_VERIFIED, AWAITING_SCRIPT_REVIEW)
        CLAIMS_VERIFIED -> setOf(SCRIPT_READY, AWAITING_SCRIPT_REVIEW)
        SCRIPT_READY -> setOf(AWAITING_SCRIPT_REVIEW)
        AWAITING_SCRIPT_REVIEW -> setOf(ASSETS_PENDING, SCRIPT_READY)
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

    /**
     * 대본 검수를 요청한 뒤의 상태. 요청할 수 없는 상태면 null. 검수를 지난 대본은 요청하지 않고 다시 결정한다([canReviewScriptAgain]).
     *
     * 근거를 조사하지 않은 대본도 바로 온다. 중간 상태를 거치면 하지 않은 조사를 했다고 적게 된다. 이 상태는 근거를 확인했다는
     * 뜻이 아니다.
     */
    fun afterReviewRequest(): ContentState? = when (this) {
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW -> AWAITING_SCRIPT_REVIEW
        ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED,
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> null
    }

    /** 장면 영상이 바뀌면 합성과 최종 검수를 다시 한다. 대본 검수는 그대로 둔다. */
    fun afterSceneVideoChange(): ContentState? = when (this) {
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW, ASSETS_PENDING -> this
        RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED -> ASSETS_PENDING
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> null
    }

    /** 1차 확인을 접수해 합성을 기다리는 상태. 접수할 수 없는 상태면 null. 합성했거나 합성하던 것이 무효가 됐으면 다시 접수한다. */
    fun afterFirstReview(): ContentState? = when (this) {
        ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED -> RENDER_READY
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW, APPROVED,
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> null
    }

    /**
     * 완성본의 장면 하나를 다시 만들기로 해 합성을 기다리는 상태. 합성하는 중이거나 업로드를 시작했으면 null.
     * 완성본을 반려하면 [ASSETS_PENDING] 이라 여기서도 받는다. 완성본이 있는지는 상태로 알 수 없어 부르는 쪽이 본다.
     * 최종 영상을 승인했어도 받는다. 그 승인은 지금 제작이 바뀌어 더 쓰지 않는다.
     */
    fun afterSceneRemake(): ContentState? = when (this) {
        ASSETS_PENDING, REVIEW_REQUIRED, APPROVED -> RENDER_READY
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW, RENDER_READY, RENDERING,
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> null
    }

    /** 대본 검수를 지났고 업로드는 시작하지 않았는지. 대본을 고치지 않고 다시 검수하는 것은 이때만 된다. */
    fun canReviewScriptAgain(): Boolean = when (this) {
        ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED, APPROVED -> true
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW,
        UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> false
    }

    /**
     * 대본을 승인하거나 반려한 뒤의 상태. 받을 수 없는 결정이면 null.
     * 검수를 기다리는 상태가 아니면 [again] 이 있어야 한다. 이 값은 [reapprovalReason] 으로만 정한다.
     */
    fun afterScriptDecision(decision: ApprovalDecision, again: ReapprovalReason?): ContentState? = when {
        this != AWAITING_SCRIPT_REVIEW && again == null -> null
        decision == ApprovalDecision.APPROVE -> ASSETS_PENDING
        // 유효한 승인을 거두는 요청은 없다(ADR-058)
        again == ReapprovalReason.VOICE_CHANGED -> null
        else -> SCRIPT_READY
    }

    /**
     * 완성본을 승인하거나 반려한 뒤의 상태. 완성본의 확인을 기다리는 상태가 아니면 null.
     * 반려하면 1차 확인을 다시 접수해 새 완성본을 만들 수 있는 자리로 간다. 여기 남기면 접수가 앞의 완성본을 그대로 답해 나갈 길이 없다.
     */
    fun afterFinalVideoDecision(decision: ApprovalDecision): ContentState? = when {
        this != REVIEW_REQUIRED -> null
        decision == ApprovalDecision.APPROVE -> APPROVED
        else -> ASSETS_PENDING
    }

    /** 최종 영상을 승인한 뒤인지. 앞 상태로 돌아갔거나 멈춘 콘텐츠의 승인은 남아 있어도 쓰지 않는다. */
    fun isFinalVideoApproved(): Boolean = when (this) {
        APPROVED, UPLOAD_PRIVATE_PENDING, PRIVATE_UPLOADED, PUBLISH_APPROVAL_REQUIRED, SCHEDULED, PUBLISHED -> true
        DRAFT, RESEARCH_READY, CLAIMS_VERIFIED, SCRIPT_READY, AWAITING_SCRIPT_REVIEW,
        ASSETS_PENDING, RENDER_READY, RENDERING, REVIEW_REQUIRED,
        BLOCKED, CANCELLED, CORRECTION_REQUIRED,
        -> false
    }
}
