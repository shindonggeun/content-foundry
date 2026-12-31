package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.domainlayer.job.domain.model.ProductionStep
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 예약도 요청 기록도 없는 외부 요청이 보내기 직전에 보는 정지. 구독으로 글을 받는 요청이 그렇다. 예산을 예약하는 요청은
 * `ProviderCalls` 가 본다. 정지했으면 그쪽과 같이 `PRODUCTION_PAUSED` 로 다시 시도를 기다린다.
 */
@Service
class SubmitGate(private val pauses: ProductionPauseStore) {
    /**
     * 전체와 채널의 정지 전환을 커밋까지 막고 판정한다. 보낼 것을 저장하는 트랜잭션에서 작업을 잠근 다음에 부른다.
     * 커밋한 뒤에 온 정지는 그 요청 하나를 막지 못한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockAndCheck(channelId: UUID, provider: String): Boolean = pauses.lockStart(channelId).blocks(channelId, provider)

    /** 이미 보낸 요청이 다음 왕복을 보내기 전에 본다. 잠그지 않는다. */
    fun isPaused(channelId: UUID, provider: String): Boolean =
        ProductionPausePolicy(pauses.active()).blocks(channelId, provider)

    private fun ProductionPausePolicy.blocks(channelId: UUID, provider: String) =
        blockers(channelId, ProductionStep.Submit(ProductionPause.Provider(provider))).isNotEmpty()
}
