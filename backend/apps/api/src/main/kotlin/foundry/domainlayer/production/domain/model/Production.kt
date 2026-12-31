package foundry.domainlayer.production.domain.model

import java.util.UUID

/** 제작이 묶은 승인 네 건의 ID. */
data class ProductionApprovals(val topic: UUID, val evidence: UUID, val script: UUID, val production: UUID)

/** 1차 확인 한 번을 접수한 제작. 저장한 제작은 바뀌지 않는다(ADR-083). */
class Production(
    val id: UUID,
    val channelId: UUID,
    val contentId: UUID,
    val revisionId: UUID,
    /** 콘텐츠마다 1부터 오른다. 가장 큰 것이 지금 제작이다. */
    val productionNo: Int,
    val approvals: ProductionApprovals,
)

/** 접수한 제작을 더 진행하지 못하는 이유. 이름을 작업의 오류 코드로 쓴다. 바꾼 것을 되돌려 다시 유효해질 수 있지만 멈춘 작업을 재시도하지는 않는다. */
enum class ProductionStop {
    /** 제작이 묶은 대본 승인이 지금 유효한 승인이 아니다. 새 대본을 저장했거나, 반려했거나, 다시 승인했다. */
    APPROVAL_STALE,

    /** 새 제작이 있거나, 나머지 세 승인 가운데 하나가 지금 대상의 유효한 마지막 결정이 아니거나, 주제를 보류하거나 반려했다. */
    PRODUCTION_SUPERSEDED,
}
