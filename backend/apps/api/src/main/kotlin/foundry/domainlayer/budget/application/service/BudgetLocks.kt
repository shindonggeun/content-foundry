package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.QuotaPool
import foundry.global.error.ResourceNotFoundException
import java.util.UUID

/** @throws ResourceNotFoundException 없는 요청이다 */
internal fun BudgetStore.lockAccountAndRequest(requestId: UUID): Pair<ProviderAccount, BudgetRequest> {
    val accountId = accountOf(requestId) ?: throw ResourceNotFoundException()
    return checkNotNull(lockAccount(accountId)) to checkNotNull(lockRequest(requestId))
}

/** @throws ResourceNotFoundException 없는 한도다 */
internal fun BudgetStore.lockAccountAndPool(poolId: UUID): Pair<ProviderAccount, QuotaPool> {
    val accountId = findPool(poolId)?.accountId ?: throw ResourceNotFoundException()
    return checkNotNull(lockAccount(accountId)) to checkNotNull(findPool(poolId))
}

/** 미리보기와 일괄 예약이 요청 순서와 무관하게 같은 순서로 계정을 잠근다. */
internal fun BudgetStore.lockAccounts(ids: List<UUID>): Map<UUID, ProviderAccount?> =
    ids.distinct().sorted().associateWith(::lockAccount)
