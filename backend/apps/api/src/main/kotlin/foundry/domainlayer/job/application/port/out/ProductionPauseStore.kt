package foundry.domainlayer.job.application.port.out

import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import java.util.UUID

data class PauseTransition(val id: UUID, val revision: Long)

/** 공급사 호출자가 쓰는 경계. 상태 변경이나 관리자 조회 권한은 노출하지 않는다. */
interface ProviderSubmissionGate {
    /** 정지 전환을 막고 예약 판정부터 최초 제출까지 잇는다. 제출은 예약 커밋 뒤 트랜잭션 밖에서만 부른다. */
    fun <T : Any> withSubmission(
        jobId: UUID,
        provider: String,
        reserve: (allowed: Boolean) -> T,
        submit: (T) -> Unit,
    ): T
}

interface ProductionPauseStore {
    /** 한 SQL 문에서 읽은 현재 정지 범위. */
    fun active(): Set<ProductionPause>

    /** 수락 트랜잭션이 끝날 때까지 전체와 해당 채널의 정지 전환을 막고, 잠근 뒤 읽은 정책을 반환한다. */
    fun lockStart(channelId: UUID): ProductionPausePolicy

    /** 실제 채널이면 커밋까지 삭제되지 않도록 키를 잠근다. */
    fun holdChannel(channelId: UUID): Boolean

    /** 커밋까지 같은 범위의 다른 변경을 막는다. 이미 시작한 접수와 제출이 끝나기를 기다리고, 새로 온 것은 뒤에 세운다. */
    fun lockChange(scope: ProductionPause)

    /** 같은 범위의 변경을 직렬화한다. 이미 요청한 상태면 null이다. */
    fun change(scope: ProductionPause, paused: Boolean): PauseTransition?
}

val ProductionPause.kind: String
    get() = when (this) {
        ProductionPause.Global -> "GLOBAL"
        is ProductionPause.Channel -> "CHANNEL"
        is ProductionPause.Provider -> "PROVIDER"
        ProductionPause.Publication -> "PUBLICATION"
    }
