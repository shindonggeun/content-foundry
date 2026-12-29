package foundry.domainlayer.provider.domain.model

import java.math.BigDecimal
import java.time.Instant

/**
 * `contracts/usage-receipt.schema.json` 과 같은 규칙. 금액은 `==` 대신 compareTo 로 비교한다(1.0 과 1 은 같다).
 * @throws InvalidReceiptException 규칙에 맞지 않는 값이다
 */
data class UsageReceipt(
    val requestKey: String,
    val provider: String,
    val capability: Capability,
    val unit: UsageUnit,
    val estimatedMax: BigDecimal,
    /** null 이면 아직 모른다는 뜻이고 0 이 아니다. */
    val actual: BigDecimal?,
    val outcome: UsageOutcome,
    val sourceMode: SourceMode,
    val observedAt: Instant,
    /** null 이면 아직 모른다는 뜻이고 0 이 아니다. */
    val cashAmount: BigDecimal?,
    val currency: String?,
) {
    init {
        val amounts = mapOf("estimatedMax" to estimatedMax, "actual" to actual, "cashAmount" to cashAmount)
        amounts.forEach { (field, amount) -> rule(field, amount == null || amount.signum() >= 0, "음수는 적지 않습니다") }
        rule("actual", (actual == null) == (outcome == UsageOutcome.UNKNOWN), "결과를 모를 때만 사용량을 비웁니다")
        rule(
            if (cashAmount == null) "cashAmount" else "currency", (cashAmount == null) == (currency == null),
            "현금과 통화는 함께 적습니다",
        )
        if (outcome == UsageOutcome.RELEASED) {
            rule("actual", actual?.signum() == 0, "해제한 예약의 사용량은 0 입니다")
            rule("cashAmount", (cashAmount?.signum() ?: 0) == 0, "해제한 예약의 현금은 0 입니다")
        }
        if (sourceMode == SourceMode.MOCK) {
            rule("cashAmount", cashAmount?.signum() == 0, "모의 요청의 현금은 0 입니다")
        } else {
            rule("cashAmount", outcome != UsageOutcome.UNKNOWN || cashAmount == null, "결과를 모르면 현금도 비웁니다")
        }
    }

    private fun rule(field: String, holds: Boolean, reason: String) {
        if (!holds) throw InvalidReceiptException(field, reason)
    }
}

/** 영수증의 값이 계약의 규칙에 맞지 않는다. [field] 는 틀린 항목이다. */
class InvalidReceiptException(val field: String, val reason: String) : IllegalArgumentException("$field: $reason")

enum class UsageUnit { USD, CREDITS, CHARACTERS, IMAGES, SECONDS, QUOTA_UNITS }

enum class UsageOutcome { SETTLED, RELEASED, UNKNOWN }

enum class SourceMode { MOCK, MANUAL_IMPORT, LOCAL, OFFICIAL_API }
