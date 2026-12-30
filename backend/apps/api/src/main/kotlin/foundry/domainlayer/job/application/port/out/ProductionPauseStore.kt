package foundry.domainlayer.job.application.port.out

import foundry.domainlayer.job.domain.model.ProductionPause
import java.util.UUID

data class PauseTransition(val id: UUID, val revision: Long)

interface ProductionPauseStore {
    /** 한 SQL 문에서 읽은 현재 정지 범위. */
    fun active(): Set<ProductionPause>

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
