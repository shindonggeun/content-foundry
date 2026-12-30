package foundry.domainlayer.job.adapter.`in`.web

import com.fasterxml.jackson.annotation.JsonInclude
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.job.application.port.out.kind
import foundry.domainlayer.job.application.service.PauseReason
import foundry.domainlayer.job.application.service.ProductionPauseAdmin
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.web.BooleanField
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.TextField
import foundry.global.web.UUID_TEXT
import foundry.global.web.idempotencyKey
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val PATH = "/api/v1/admin/production-pauses"

private enum class Scope { GLOBAL, CHANNEL, PROVIDER, PUBLICATION }

private val SCOPE = TextField("scope", 1..16, Regex(Scope.entries.joinToString("|")))
private val PAUSED = BooleanField("paused")
private val REASON = TextField("reason", 1..16, Regex(PauseReason.entries.joinToString("|")))
private val CHANNEL = TextField("channelId", 36..36, UUID_TEXT, required = false, nullable = false)
private val PROVIDER = TextField("provider", 1..40, ProductionPause.Provider.CODE_PATTERN, required = false, nullable = false)

@JsonInclude(JsonInclude.Include.NON_NULL)
class ProductionPauseScopeResponse(val scope: String, val channelId: UUID?, val provider: String?)

class ProductionPauseListResponse(val active: List<ProductionPauseScopeResponse>)

class ProductionPauseChangeResponse(val changed: Boolean)

@RestController
@Profile("api")
class ProductionPauseController(private val pauses: ProductionPauseAdmin) {
    @GetMapping(PATH)
    fun list(@AuthenticationPrincipal session: Session): ProductionPauseListResponse {
        val active = pauses.active(session).map {
            ProductionPauseScopeResponse(it.kind, (it as? ProductionPause.Channel)?.id, (it as? ProductionPause.Provider)?.code)
        }.sortedWith(compareBy({ Scope.valueOf(it.scope) }, { it.channelId?.toString() ?: it.provider.orEmpty() }))
        return ProductionPauseListResponse(active)
    }

    @PostMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun change(@AuthenticationPrincipal session: Session, request: HttpServletRequest): ProductionPauseChangeResponse {
        pauses.requireAdmin(session.actor)
        val key = request.idempotencyKey()
        val body = request.readTextFields(SCOPE, PAUSED, REASON, CHANNEL, PROVIDER)
        val scope = scopeOf(body)
        val changed = pauses.change(
            session, scope, body.getValue(PAUSED.name).toBooleanStrict(), PauseReason.valueOf(body.getValue(REASON.name)),
            key, request.traceId,
        )
        return ProductionPauseChangeResponse(changed)
    }

    private fun scopeOf(body: Map<String, String>): ProductionPause {
        val scope = Scope.valueOf(body.getValue(SCOPE.name))
        val errors = mapOf(CHANNEL.name to (scope == Scope.CHANNEL), PROVIDER.name to (scope == Scope.PROVIDER))
            .mapNotNull { (field, required) ->
                when {
                    required && field !in body -> ErrorDetail("/$field", "이 범위에 필요합니다")
                    !required && field in body -> ErrorDetail("/$field", "이 범위에는 쓸 수 없습니다")
                    else -> null
                }
            }
        if (errors.isNotEmpty()) throw InvalidRequestException(errors)
        return when (scope) {
            Scope.GLOBAL -> ProductionPause.Global
            Scope.CHANNEL -> ProductionPause.Channel(UUID.fromString(body.getValue(CHANNEL.name)))
            Scope.PROVIDER -> ProductionPause.Provider(body.getValue(PROVIDER.name))
            Scope.PUBLICATION -> ProductionPause.Publication
        }
    }
}
