package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/** 작업이 쓸 공급사와 사용량. [sourceMode] 까지 맞는 계정만 쓴다. */
class AccountUse(
    val provider: String, val sourceMode: SourceMode, val model: String, val capability: Capability, val unit: UsageUnit,
)

/**
 * 작업을 접수할 때 고정할 계정을 정한다.
 *
 * 계정, 가격, 한도를 잠그지 않고 읽는다. 예약은 계정을 잠근 뒤 콘텐츠를 잠그므로, 콘텐츠를 잠근 접수가 계정을 잠그면 서로를
 * 기다린다. 그래서 정한 뒤에 바뀔 수 있고, 예약할 때 [BudgetLedger] 가 모두 다시 본다.
 */
@Service
class AccountSelection(private val store: BudgetStore) {
    /**
     * [use] 에 맞고 켜진 하나뿐인 계정. 둘 이상이면 고르지 않는다. 남은 한도와 차단은 보지 않는다.
     *
     * @throws UnprocessableRequestException 그런 계정이 없거나, 현금이 들지 않는 지금의 가격이나 이번 기간의 한도가 없다
     */
    fun requireOnly(use: AccountUse, now: Instant): UUID {
        val accounts = store.findAccounts().filter { it.enabled && it.provider == use.provider && it.sourceMode == use.sourceMode }
        val account = when (accounts.size) {
            0 -> refuse("켜진 공급사 계정이 없습니다")
            1 -> accounts.single()
            else -> refuse("켜진 공급사 계정이 둘 이상이라 하나로 정할 수 없습니다")
        }
        val price = store.findPrice(use.provider, use.model, use.capability, use.unit, now) ?: refuse("지금 적용되는 가격이 없습니다")
        if (price.currency != null) refuse("현금이 드는 가격이라 쓸 수 없습니다")
        val pools = store.findPools(account.id, use.unit, now)
        // 예약은 단위가 같은 한도 모두에 잡으므로 하나라도 이어지지 않으면 실행할 때 거절된다
        if (pools.isEmpty() || !pools.all { it.reaches(now) }) refuse("이번 기간에 쓸 수 있는 한도가 없습니다")
        return account.id
    }

    private fun refuse(reason: String): Nothing = throw UnprocessableRequestException(mapOf("providerAccount" to reason))
}
