package foundry.domainlayer.budget.adapter.`in`.web

import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.InvalidReceiptException
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.web.BooleanField
import foundry.global.web.ErrorDetail
import foundry.global.web.IntegerField
import foundry.global.web.TextField
import foundry.global.web.UTC_INSTANT
import foundry.global.web.invalid
import foundry.global.web.parseInstant
import foundry.global.web.unknownFields
import tools.jackson.databind.JsonNode

/** 계약의 10진 문자열. 지수, 부호, 뒤 0 이 없고 정수 12자리, 소수 9자리까지다. */
internal fun decimalField(name: String, required: Boolean = true, nullable: Boolean = false) =
    TextField(name, 1..22, Regex("(0|[1-9][0-9]{0,11})(\\.[0-9]{0,8}[1-9])?"), required, nullable)

private const val RECEIPT = "receipt"
private val CONFIRMED = BooleanField("confirmedNotAccepted", required = false)

private val REQUEST_KEY = TextField("requestKey", 1..200, Regex("[!-~]+"))
private val PROVIDER = TextField("provider", 0..Int.MAX_VALUE, Regex("[A-Z][A-Z0-9_]*"))

/** 계약은 모양만 정한다. 이 서버가 모르는 종류면 이 서버가 낸 요청의 영수증이 아니다. */
private val CAPABILITY = TextField("capability", 1..32, Regex(Capability.entries.joinToString("|")))
private val UNIT = TextField("unit", 1..16, Regex(UsageUnit.entries.joinToString("|")))
private val ESTIMATED_MAX = decimalField("estimatedMax")
private val ACTUAL = decimalField("actual", nullable = true)

/** 닫지 못하는 UNKNOWN 은 받지 않는다. */
private val OUTCOME = TextField("outcome", 1..16, Regex("${UsageOutcome.SETTLED}|${UsageOutcome.RELEASED}"))
private val SOURCE_MODE = TextField("sourceMode", 1..16, Regex(SourceMode.entries.joinToString("|")))
private val OBSERVED_AT = TextField("observedAt", 20..30, UTC_INSTANT)
private val CASH_AMOUNT = decimalField("cashAmount", required = false)
private val CURRENCY = TextField("currency", 3..3, Regex("[A-Z]{3}"), required = false, nullable = false)

/** `contracts/usage-receipt.schema.json` 의 필드. 필드 사이의 규칙은 [UsageReceipt] 가 본다. */
private val RECEIPT_FIELDS = listOf(
    IntegerField("schemaVersion", 1L..1), REQUEST_KEY, PROVIDER, CAPABILITY, UNIT, ESTIMATED_MAX, ACTUAL, OUTCOME,
    SOURCE_MODE, OBSERVED_AT, CASH_AMOUNT, CURRENCY,
)

/** [fields] 는 요청 해시에 넣을 값이다. 이름은 앞의 `/` 를 뺀 JSON Pointer 다. */
internal class ReconcileBody(
    val receipt: UsageReceipt, val confirmedNotAccepted: Boolean, val fields: Map<String, String>,
)

internal fun reconcileProblems(root: JsonNode): List<ErrorDetail> {
    val receipt = root[RECEIPT]
    val receiptProblems = when {
        receipt == null -> listOf(ErrorDetail("/$RECEIPT", "필수입니다"))
        !receipt.isObject -> listOf(ErrorDetail("/$RECEIPT", "객체여야 합니다"))
        else -> receipt.unknownFields(RECEIPT_FIELDS.map { it.name }.toSet(), "/$RECEIPT") +
            RECEIPT_FIELDS.mapNotNull { field ->
                field.problem(receipt[field.name])?.let { ErrorDetail("/$RECEIPT/${field.name}", it) }
            }
    }
    val confirmed = CONFIRMED.problem(root[CONFIRMED.name])?.let { ErrorDetail("/${CONFIRMED.name}", it) }
    return root.unknownFields(setOf(RECEIPT, CONFIRMED.name)) + receiptProblems + listOfNotNull(confirmed)
}

/** [reconcileProblems] 를 통과한 본문만 넘긴다. */
internal fun JsonNode.toReconcile(): ReconcileBody {
    val receipt = this[RECEIPT]
    val values = RECEIPT_FIELDS.mapNotNull { field ->
        receipt[field.name]?.takeUnless { it.isNull }?.let { field.name to field.text(it) }
    }.toMap()
    val confirmed = this[CONFIRMED.name]?.booleanValue() ?: false
    val fields = values.mapKeys { "$RECEIPT/${it.key}" } + (CONFIRMED.name to "$confirmed")
    return ReconcileBody(values.toReceipt(), confirmed, fields)
}

private fun Map<String, String>.toReceipt(): UsageReceipt = try {
    UsageReceipt(
        requestKey = getValue(REQUEST_KEY.name),
        provider = getValue(PROVIDER.name),
        capability = Capability.valueOf(getValue(CAPABILITY.name)),
        unit = UsageUnit.valueOf(getValue(UNIT.name)),
        estimatedMax = getValue(ESTIMATED_MAX.name).toBigDecimal(),
        actual = this[ACTUAL.name]?.toBigDecimal(),
        outcome = UsageOutcome.valueOf(getValue(OUTCOME.name)),
        sourceMode = SourceMode.valueOf(getValue(SOURCE_MODE.name)),
        observedAt = parseInstant("/$RECEIPT/${OBSERVED_AT.name}", getValue(OBSERVED_AT.name)),
        cashAmount = this[CASH_AMOUNT.name]?.toBigDecimal(),
        currency = this[CURRENCY.name],
    )
} catch (broken: InvalidReceiptException) {
    invalid("/$RECEIPT/${broken.field}", broken.reason)
}
