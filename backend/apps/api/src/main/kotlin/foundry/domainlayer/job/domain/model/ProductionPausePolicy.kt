package foundry.domainlayer.job.domain.model

import java.util.UUID

/** 한 시점에 적용 중인 정지 범위. 공급사와 공개 정지는 채널을 가로질러 적용한다. */
sealed interface ProductionPause {
    data object Global : ProductionPause
    data class Channel(val id: UUID) : ProductionPause
    data class Provider(val code: String) : ProductionPause {
        init {
            // V18 provider_accounts.provider와 같은 식별자. 계정 ID나 표시 이름으로 대체하지 않는다.
            require(CODE_PATTERN.matches(code)) { "공급사 코드 형식이 올바르지 않습니다" }
        }

        internal companion object {
            val CODE_PATTERN = Regex("[A-Z][A-Z0-9_]{0,39}")
        }
    }
    data object Publication : ProductionPause
}

/** 공개 예약을 거는 요청과 즉시 공개는 모두 [Publish]다. 기존 요청의 재제출은 [FollowUp]이 아니다. */
sealed interface ProductionStep {
    /** 시작할 때 공급사를 아직 고르지 않았다면 제출 직전에 실제 공급사로 다시 판정한다. */
    data class Start(val provider: ProductionPause.Provider? = null, val publication: Boolean = false) : ProductionStep
    data class Submit(val provider: ProductionPause.Provider) : ProductionStep
    data class Publish(val provider: ProductionPause.Provider) : ProductionStep

    /** 이미 보낸 요청의 조회, 결과 수집, 정산과 대조만 해당한다. */
    data object FollowUp : ProductionStep
}

/** 정지 목록이 바뀌면 새로 구성한다. 이 판정은 작업 수락이나 외부 제출 권한을 부여하지 않는다. */
class ProductionPausePolicy(active: Set<ProductionPause>) {
    private val paused = active.toSet()

    /** 첫 항목이 대표 사유다. 하나를 풀어도 나머지는 계속 적용된다. */
    fun blockers(channelId: UUID, step: ProductionStep): List<ProductionPause> {
        val channel = ProductionPause.Channel(channelId)
        val scopes = when (step) {
            is ProductionStep.Start -> listOfNotNull(
                ProductionPause.Global, channel, step.provider, ProductionPause.Publication.takeIf { step.publication },
            )
            is ProductionStep.Submit -> listOf(ProductionPause.Global, channel, step.provider)
            is ProductionStep.Publish -> listOf(ProductionPause.Global, channel, step.provider, ProductionPause.Publication)
            ProductionStep.FollowUp -> emptyList()
        }
        return scopes.filter { it in paused }
    }
}
