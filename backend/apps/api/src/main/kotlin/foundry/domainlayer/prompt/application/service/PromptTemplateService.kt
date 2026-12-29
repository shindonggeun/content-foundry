package foundry.domainlayer.prompt.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.prompt.application.port.out.PromptTemplateStore
import foundry.domainlayer.prompt.domain.model.ComposedPrompt
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptTemplatePosition
import foundry.domainlayer.prompt.domain.model.PromptTemplateSummary
import foundry.domainlayer.prompt.domain.model.PromptText
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

internal const val ARCHIVED_TEMPLATE = "보관한 템플릿입니다. 되살린 뒤 씁니다"

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class PromptTemplatePage(val items: List<PromptTemplateSummary>, val next: PromptTemplatePosition?)

@Service
class PromptTemplateService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val templates: PromptTemplateStore,
    private val composer: PromptComposer,
    private val audit: AuditStore,
) {
    @Transactional
    fun create(
        actor: Actor,
        channelId: UUID,
        name: String,
        body: String,
        request: IdempotentRequest,
        traceId: String,
        respond: (PromptTemplate) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.EDIT_CONTENT)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            requireSavable(body)
            val created = templates.insert(UUID.randomUUID(), channelId, name, body, actor.userId)
            record(actor, created, "PROMPT_TEMPLATE_CREATED", traceId)
            respond(created)
        }
    }

    fun list(
        actor: Actor,
        channelId: UUID,
        archived: Boolean,
        after: PromptTemplatePosition?,
        limit: Int,
    ): PromptTemplatePage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val found = templates.findByChannel(channelId, archived, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return PromptTemplatePage(items, last?.let { PromptTemplatePosition(it.createdAt, it.id) })
    }

    fun get(actor: Actor, templateId: UUID): PromptTemplate =
        templates.findByMember(templateId, actor.userId) ?: throw ResourceNotFoundException()

    fun getVersion(actor: Actor, templateId: UUID, version: Int): PromptTemplate =
        templates.find(get(actor, templateId).channelId, templateId, version) ?: throw ResourceNotFoundException()

    /** 저장하는 것은 없다. */
    fun preview(actor: Actor, templateId: UUID, version: Int, variables: Map<String, String>): ComposedPrompt =
        composer.preview(getVersion(actor, templateId, version), variables)

    /**
     * 새 버전을 저장한다. 현재 값과 같으면 아무것도 쓰지 않는다. 다시 저장했다고 버전이 오르지 않게 한다.
     * @throws UnprocessableRequestException 저장할 수 없는 본문이거나 보관한 템플릿이다
     * @throws VersionConflictException [expectedVersion] 을 읽은 뒤 다른 저장이 끝났다
     */
    @Transactional
    fun save(
        actor: Actor,
        templateId: UUID,
        expectedVersion: Int,
        name: String,
        body: String,
        traceId: String,
    ): PromptTemplate {
        requireEditable(actor, templateId)
        requireSavable(body)
        val current = templates.lock(templateId)
        if (current.summary.archivedAt != null) throw UnprocessableRequestException(mapOf("templateId" to ARCHIVED_TEMPLATE))
        if (current.summary.version != expectedVersion) throw VersionConflictException()
        if (current.summary.name == name && current.body == body) return current
        val saved = templates.appendVersion(current, name, body, actor.userId)
        record(actor, saved, "PROMPT_TEMPLATE_CHANGED", traceId)
        return saved
    }

    /** 보관하거나 되살린다. 이미 그 상태면 아무것도 쓰지 않는다. */
    @Transactional
    fun setArchived(actor: Actor, templateId: UUID, archived: Boolean, traceId: String): PromptTemplate {
        requireEditable(actor, templateId)
        val current = templates.lock(templateId)
        if ((current.summary.archivedAt != null) == archived) return current
        val changed = templates.setArchived(templateId, archived)
        record(actor, changed, if (archived) "PROMPT_TEMPLATE_ARCHIVED" else "PROMPT_TEMPLATE_RESTORED", traceId)
        return changed
    }

    private fun requireEditable(actor: Actor, templateId: UUID) =
        access.require(actor, get(actor, templateId).channelId, ChannelAction.EDIT_CONTENT)

    private fun requireSavable(body: String) {
        val problems = PromptText(body).problems()
        if (problems.isNotEmpty()) throw UnprocessableRequestException(mapOf("body" to problems.joinToString(". ")))
    }

    private fun record(actor: Actor, template: PromptTemplate, action: String, traceId: String) =
        audit.record(AuditEvent(actor.userId, template.channelId, action, "PROMPT_TEMPLATE", template.summary.id, traceId))
}
