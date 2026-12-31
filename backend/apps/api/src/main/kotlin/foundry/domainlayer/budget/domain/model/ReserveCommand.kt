package foundry.domainlayer.budget.domain.model

import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import java.math.BigDecimal
import java.util.UUID

/**
 * 작업이 낼 요청 하나. [provider], [sourceMode], [model] 은 어댑터가 실제로 부르는 곳이다.
 * [replaces] 는 결과를 다시 받을 수 없다고 확인한 앞 요청이다. 이것이 없으면 이미 정산한 같은 입력의 요청이 있을 때
 * 새로 예약하지 않는다. [exclusiveInput] 이면 다른 작업이 같은 계정에 낸 같은 입력의 요청이 열려 있는 동안에도 예약하지 않는다.
 */
data class ReserveCommand(
    val requestKey: String,
    val jobId: UUID,
    val accountId: UUID,
    val provider: String,
    val sourceMode: SourceMode,
    val model: String,
    val capability: Capability,
    val unit: UsageUnit,
    val estimatedMax: BigDecimal,
    val inputHash: String,
    val replaces: UUID? = null,
    val exclusiveInput: Boolean = false,
) {
    init {
        require(estimatedMax.signum() > 0 && estimatedMax.isStorable()) { "예상 최대 사용량을 저장할 수 없습니다" }
    }
}

/** 정수 12자리와 소수 9자리 안의 0 이상인 값. 넘는 값은 DB 가 반올림하거나 거절한다. */
internal fun BigDecimal.isStorable(): Boolean {
    val plain = stripTrailingZeros()
    return signum() >= 0 && plain.scale() <= 9 && plain.precision().toLong() - plain.scale() <= 12
}
