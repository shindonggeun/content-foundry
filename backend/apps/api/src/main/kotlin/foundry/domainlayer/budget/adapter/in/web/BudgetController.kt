package foundry.domainlayer.budget.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.budget.application.service.AccountBudget
import foundry.domainlayer.budget.application.service.BudgetAdmin
import foundry.domainlayer.budget.application.service.GenerationPlanQueries
import foundry.domainlayer.budget.application.service.PreviewSources
import foundry.domainlayer.budget.application.service.PoolBudget
import foundry.domainlayer.budget.application.service.PricedAccount
import foundry.domainlayer.budget.application.service.plainText
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.ProviderAccount
import foundry.domainlayer.budget.domain.model.ProviderPrice
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.global.idempotency.requestHash
import foundry.global.web.BooleanField
import foundry.global.web.TextField
import foundry.global.web.UTC_INSTANT
import foundry.global.web.UUID_TEXT
import foundry.global.web.expectedVersion
import foundry.global.web.idempotencyKey
import foundry.global.web.invalid
import foundry.global.web.parseInstant
import foundry.global.web.parseUuid
import foundry.global.web.readJsonObject
import foundry.global.web.readTextFields
import foundry.global.web.toResponseEntity
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

private val POOL_ID = TextField("poolId", 36..36, UUID_TEXT)
private val PROVIDER_REMAINING = decimalField("providerRemaining")
private val OBSERVED_AT = TextField("observedAt", 20..30, UTC_INSTANT)
private val APP_LIMIT = decimalField("appLimit")
private val BLOCKED = BooleanField("blocked")

class BudgetsResponse(
    val asOf: Instant,
    val accounts: List<AccountBudgetResponse>,
    val unresolvedRequests: List<UnresolvedRequestResponse>,
    val unresolvedRequestsTruncated: Boolean,
)

class AccountBudgetResponse(
    val id: UUID,
    val provider: String,
    val label: String,
    val sourceMode: SourceMode,
    val enabled: Boolean,
    val cash: List<CashResponse>,
    val cashUnknownSettlements: Int,
    val pools: List<PoolResponse>,
)

class CashResponse(val currency: String, val settled: String)

class PoolResponse(
    val id: UUID,
    val poolKind: String,
    val unit: UsageUnit,
    val periodKey: String,
    val startsAt: Instant,
    val endsAt: Instant,
    val appLimit: String,
    val reservedEstimate: String,
    val unknownEstimate: String,
    val settledActual: String,
    val available: String?,
    val observation: ObservationResponse?,
    val blockedReason: BlockReason?,
    val alertedPercent: Int,
    val version: Int,
)

class ObservationResponse(val providerRemaining: String, val observedAt: Instant)

/** 공급사의 참조와 입력 해시는 넣지 않는다. */
class UnresolvedRequestResponse(
    val id: UUID,
    val requestKey: String,
    val jobId: UUID?,
    val accountId: UUID,
    val provider: String,
    val sourceMode: SourceMode,
    val model: String,
    val capability: String,
    val unit: UsageUnit,
    val estimatedMax: String,
    val state: RequestState,
    val accepted: Boolean,
    val createdAt: Instant,
)

class ProviderAccountListResponse(val items: List<ProviderAccountResponse>)

class ProviderAccountResponse(
    val id: UUID,
    val provider: String,
    val label: String,
    val sourceMode: SourceMode,
    val enabled: Boolean,
    val prices: List<PriceResponse>,
)

class PriceResponse(
    val model: String,
    val capability: String,
    val unit: UsageUnit,
    val cashFree: Boolean,
    val pricePerUnit: String?,
    val currency: String?,
    val effectiveAt: Instant,
    val checkedAt: Instant,
    val sourceUrl: String?,
)

class RecordedObservationResponse(
    val id: UUID,
    val poolId: UUID,
    val providerRemaining: String,
    val observedAt: Instant,
    val available: String?,
)

class ReconciledRequestResponse(val requestId: UUID, val state: UsageOutcome, val applied: Boolean)

/** 클라이언트가 계정이나 가격을 바꿔 한도 판정을 우회하지 못하도록 서버에서만 지정한다. */
@ConfigurationProperties("foundry.generation-preview")
internal class GenerationPreviewProperties(
    val videoPoolId: UUID?,
    val imagePoolId: UUID?,
    val speechPoolId: UUID?,
    val videoPriceId: UUID?,
    val imagePriceId: UUID?,
    val speechPriceId: UUID?,
    val usdPerVideoSecond: BigDecimal?,
    val usdPerImage: BigDecimal?,
) {
    fun sources() = PreviewSources(
        videoPoolId, imagePoolId, speechPoolId, videoPriceId, imagePriceId, speechPriceId,
        usdPerVideoSecond, usdPerImage,
    )
}

@RestController
@Profile("api")
@EnableConfigurationProperties(GenerationPreviewProperties::class)
internal class GenerationPlanController(
    private val plans: GenerationPlanQueries,
    private val properties: GenerationPreviewProperties,
    private val json: JsonMapper,
) {
    @PostMapping("/api/v1/revisions/{revisionId}/generation-plans")
    fun preview(
        @AuthenticationPrincipal session: Session,
        @PathVariable revisionId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val id = parseUuid("revisionId", revisionId)
        val version = request.expectedVersion()
        val key = request.idempotencyKey()
        if (request.inputStream.read() != -1) invalid("", "본문 없이 요청하세요")
        val hash = requestHash("POST", "/api/v1/revisions/$id/generation-plans", mapOf("If-Match" to version.toString()))
        val input = IdempotentRequest("previewGenerationPlans", key, hash)
        return plans.preview(session.actor, id, version, input, properties.sources()) {
            StoredResponse(HttpStatus.OK.value(), json.writeValueAsString(it))
        }.toResponseEntity()
    }
}

/** 관리자와 최근 2단계 인증 확인은 [BudgetAdmin] 이 한다. */
@RestController
@Profile("api")
class BudgetController(private val budgets: BudgetAdmin, private val json: JsonMapper) {
    @GetMapping("/api/v1/budgets")
    fun overview(@AuthenticationPrincipal session: Session): BudgetsResponse {
        val overview = budgets.overview(session.actor)
        val accounts = overview.accounts.associate { it.account.id to it.account }
        return BudgetsResponse(
            overview.asOf,
            overview.accounts.map { it.toResponse() },
            overview.unresolved.map { it.toResponse(accounts.getValue(it.accountId)) },
            overview.truncated,
        )
    }

    @GetMapping("/api/v1/provider-accounts")
    fun accounts(@AuthenticationPrincipal session: Session) =
        ProviderAccountListResponse(budgets.accounts(session.actor).map { it.toResponse() })

    @PostMapping("/api/v1/provider-accounts/{accountId}/quota-observations", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun recordObservation(
        @AuthenticationPrincipal session: Session,
        @PathVariable accountId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val account = parseUuid("accountId", accountId)
        val key = request.idempotencyKey()
        val body = request.readTextFields(POOL_ID, PROVIDER_REMAINING, OBSERVED_AT)
        val hash = requestHash("POST", "/api/v1/provider-accounts/$account/quota-observations", body)
        return budgets.recordObservation(
            session.actor,
            account,
            UUID.fromString(body.getValue("poolId")),
            body.getValue("providerRemaining").toBigDecimal(),
            parseInstant("/observedAt", body.getValue("observedAt")),
            IdempotentRequest("recordQuotaObservation", key, hash),
            request.traceId,
        ) { seen, available ->
            val recorded = RecordedObservationResponse(
                seen.id, seen.poolId, seen.providerRemaining.plainText(), seen.observedAt, available?.plainText(),
            )
            StoredResponse(HttpStatus.CREATED.value(), json.writeValueAsString(recorded))
        }.toResponseEntity()
    }

    @PutMapping("/api/v1/quota-pools/{poolId}/policy", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun changePolicy(
        @AuthenticationPrincipal session: Session,
        @PathVariable poolId: String,
        request: HttpServletRequest,
    ): ResponseEntity<PoolResponse> {
        val pool = parseUuid("poolId", poolId)
        val expected = request.expectedVersion()
        val body = request.readTextFields(APP_LIMIT, BLOCKED)
        val changed = budgets.changePolicy(
            session, pool, expected, body.getValue("appLimit").toBigDecimal(), body.getValue("blocked").toBoolean(),
            request.traceId,
        )
        return ResponseEntity.ok().eTag("\"${changed.pool.version}\"").body(changed.toResponse())
    }

    @PostMapping("/api/v1/provider-requests/{requestId}/reconcile", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun reconcile(
        @AuthenticationPrincipal session: Session,
        @PathVariable requestId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val target = parseUuid("requestId", requestId)
        val key = request.idempotencyKey()
        val body = request.readJsonObject(::reconcileProblems).toReconcile()
        val hash = requestHash("POST", "/api/v1/provider-requests/$target/reconcile", body.fields)
        return budgets.reconcile(
            session, target, body.receipt, body.confirmedNotAccepted,
            IdempotentRequest("reconcileProviderRequest", key, hash),
            request.traceId,
        ) { state, applied ->
            StoredResponse(HttpStatus.OK.value(), json.writeValueAsString(ReconciledRequestResponse(target, state, applied)))
        }.toResponseEntity()
    }

    private fun AccountBudget.toResponse() = AccountBudgetResponse(
        id = account.id,
        provider = account.provider,
        label = account.label,
        sourceMode = account.sourceMode,
        enabled = account.enabled,
        cash = cash.map { CashResponse(checkNotNull(it.currency), checkNotNull(it.amount).plainText()) },
        cashUnknownSettlements = cashUnknown,
        pools = pools.map { it.toResponse() },
    )

    private fun PoolBudget.toResponse() = PoolResponse(
        id = pool.id,
        poolKind = pool.kind,
        unit = pool.unit,
        periodKey = pool.periodKey,
        startsAt = pool.startsAt,
        endsAt = pool.endsAt,
        appLimit = pool.appLimit.plainText(),
        reservedEstimate = reserved.plainText(),
        unknownEstimate = unknown.plainText(),
        settledActual = settled.plainText(),
        available = available?.plainText(),
        observation = observation?.let { ObservationResponse(it.providerRemaining.plainText(), it.observedAt) },
        blockedReason = pool.blockedReason,
        alertedPercent = pool.alertedPercent,
        version = pool.version,
    )

    private fun BudgetRequest.toResponse(account: ProviderAccount) = UnresolvedRequestResponse(
        id = id,
        requestKey = requestKey,
        jobId = jobId,
        accountId = accountId,
        provider = account.provider,
        sourceMode = account.sourceMode,
        model = model,
        capability = capability,
        unit = unit,
        estimatedMax = estimatedMax.plainText(),
        state = state,
        accepted = externalId != null,
        createdAt = createdAt,
    )

    private fun PricedAccount.toResponse() = ProviderAccountResponse(
        id = account.id,
        provider = account.provider,
        label = account.label,
        sourceMode = account.sourceMode,
        enabled = account.enabled,
        prices = prices.map { it.toResponse() },
    )

    private fun ProviderPrice.toResponse() = PriceResponse(
        model = model,
        capability = capability,
        unit = unit,
        cashFree = currency == null,
        pricePerUnit = pricePerUnit?.plainText(),
        currency = currency,
        effectiveAt = effectiveAt,
        checkedAt = checkedAt,
        sourceUrl = sourceUrl,
    )
}
