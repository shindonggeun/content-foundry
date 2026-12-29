package foundry.support

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.prompt.application.port.out.PromptTemplateStore
import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.prompt.application.service.PromptComposer
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptTemplatePosition
import foundry.domainlayer.prompt.domain.model.PromptTemplateSummary
import foundry.domainlayer.prompt.domain.model.WritingStyle
import foundry.domainlayer.prompt.domain.model.WritingStyleValues
import java.time.Instant
import java.util.UUID

val testStyle = WritingStyleValues(tone = "친근한 존댓말", audience = "퇴근길 직장인", avoid = listOf("충격", "무조건"))

/** 메모리에 둔 템플릿과 채널 설정으로 채우는 [composer]. SQL 과 제약은 PostgreSQL 테스트가 본다. */
class MemoryPrompts {
    private val templates = mutableListOf<PromptTemplate>()

    var style: WritingStyleValues? = testStyle

    fun add(channelId: UUID, body: String, name: String = "템플릿", archived: Boolean = false): PromptTemplate {
        val archivedAt = Instant.EPOCH.takeIf { archived }
        val summary = PromptTemplateSummary(UUID.randomUUID(), name, 1, archivedAt, Instant.EPOCH, Instant.EPOCH)
        return PromptTemplate(summary, channelId, body).also(templates::add)
    }

    fun remove(template: PromptTemplate) = check(templates.remove(template))

    val composer = PromptComposer(
        object : PromptTemplateStore {
            override fun find(channelId: UUID, templateId: UUID, version: Int) = templates.find {
                it.channelId == channelId && it.summary.id == templateId && it.summary.version == version
            }
            override fun insert(id: UUID, channelId: UUID, name: String, body: String, createdBy: UUID) = unused()
            override fun findByMember(templateId: UUID, userId: UUID) = unused()
            override fun findByChannel(channelId: UUID, archived: Boolean, after: PromptTemplatePosition?, limit: Int) =
                unused()
            override fun lock(templateId: UUID) = unused()
            override fun appendVersion(template: PromptTemplate, name: String, body: String, createdBy: UUID) = unused()
            override fun setArchived(templateId: UUID, archived: Boolean) = unused()
        },
        object : WritingStyleStore {
            override fun findCurrent(channelId: UUID) = style?.let { WritingStyle(channelId, 1, it, Instant.EPOCH) }
            override fun insert(channelId: UUID, version: Int, values: WritingStyleValues, actorId: UUID) = unused()
        },
        object : ProductionSettingsStore {
            override fun findCurrent(channelId: UUID) =
                ProductionSettings(channelId, 1, defaultSettings, "Asia/Seoul", usingDefaults = true, Instant.EPOCH)
            override fun find(channelId: UUID, version: Int) = unused()
            override fun findWithDiscoveryTime() = unused()
            override fun insert(channelId: UUID, version: Int, values: ProductionSettingsValues, actorId: UUID) = unused()
        },
    )

    private fun unused(): Nothing = error("이 테스트는 쓰지 않는다")
}
