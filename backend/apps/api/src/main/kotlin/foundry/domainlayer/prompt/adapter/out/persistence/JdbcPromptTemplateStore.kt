package foundry.domainlayer.prompt.adapter.out.persistence

import foundry.domainlayer.prompt.application.port.out.PromptTemplateStore
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptTemplatePosition
import foundry.domainlayer.prompt.domain.model.PromptTemplateSummary
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import foundry.global.persistence.withoutRefusedRow
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val SUMMARY_COLUMNS = "t.id, t.archived_at, t.created_at, v.version, v.name, v.created_at AS updated_at"

private const val SELECT_TEMPLATE = "SELECT $SUMMARY_COLUMNS, t.channel_id, v.body FROM prompt_templates t"

/** `prompt_templates` 를 `t` 로 두고 붙인다. */
private const val CURRENT_VERSION = """
    JOIN LATERAL (
        SELECT * FROM prompt_template_versions
        WHERE channel_id = t.channel_id AND template_id = t.id
        ORDER BY version DESC LIMIT 1
    ) v ON TRUE
"""

/** 모든 템플릿보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = PromptTemplatePosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** `prompt_templates`, `prompt_template_versions` */
@Repository
class JdbcPromptTemplateStore(private val jdbc: JdbcClient) : PromptTemplateStore {
    override fun insert(id: UUID, channelId: UUID, name: String, body: String, createdBy: UUID): PromptTemplate {
        jdbc.sql("INSERT INTO prompt_templates (id, channel_id, created_by) VALUES (:id, :channelId, :createdBy)")
            .param("id", id)
            .param("channelId", channelId)
            .param("createdBy", createdBy)
            .update()
        insertVersion(channelId, id, version = 1, name, body, createdBy)
        return findCurrent(id)
    }

    override fun findByMember(templateId: UUID, userId: UUID): PromptTemplate? = jdbc
        .sql(
            """
            $SELECT_TEMPLATE $CURRENT_VERSION
            JOIN channel_members m ON m.channel_id = t.channel_id AND m.user_id = :userId
            WHERE t.id = :templateId
            """,
        )
        .param("templateId", templateId)
        .param("userId", userId)
        .query { rs, _ -> rs.toTemplate() }
        .optional().getOrNull()

    override fun find(channelId: UUID, templateId: UUID, version: Int): PromptTemplate? = jdbc
        .sql(
            """
            $SELECT_TEMPLATE
            JOIN prompt_template_versions v ON v.channel_id = t.channel_id AND v.template_id = t.id
            WHERE t.channel_id = :channelId AND t.id = :templateId AND v.version = :version
            """,
        )
        .param("channelId", channelId)
        .param("templateId", templateId)
        .param("version", version)
        .query { rs, _ -> rs.toTemplate() }
        .optional().getOrNull()

    override fun findByChannel(
        channelId: UUID,
        archived: Boolean,
        after: PromptTemplatePosition?,
        limit: Int,
    ): List<PromptTemplateSummary> = jdbc
        .sql(
            """
            SELECT $SUMMARY_COLUMNS FROM prompt_templates t $CURRENT_VERSION
            WHERE t.channel_id = :channelId
              AND (t.archived_at IS NOT NULL) = :archived
              AND (t.created_at, t.id) < (:afterCreatedAt, :afterId)
            ORDER BY t.created_at DESC, t.id DESC
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("archived", archived)
        .param("afterCreatedAt", (after ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("afterId", (after ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toSummary() }
        .list()

    /** 잠금을 기다린 문장은 기다리기 전의 버전을 볼 수 있어 새 문장으로 읽는다. FK 로 가리키는 행의 INSERT 는 막지 않는다. */
    override fun lock(templateId: UUID): PromptTemplate {
        jdbc.sql("SELECT id FROM prompt_templates WHERE id = :id FOR NO KEY UPDATE")
            .param("id", templateId)
            .query { rs, _ -> rs.uuid("id") }
            .single()
        return findCurrent(templateId)
    }

    override fun appendVersion(template: PromptTemplate, name: String, body: String, createdBy: UUID): PromptTemplate {
        val id = template.summary.id
        insertVersion(template.channelId, id, template.summary.version + 1, name, body, createdBy)
        return findCurrent(id)
    }

    override fun setArchived(templateId: UUID, archived: Boolean): PromptTemplate {
        jdbc.sql("UPDATE prompt_templates SET archived_at = CASE WHEN :archived THEN now() END WHERE id = :id")
            .param("id", templateId)
            .param("archived", archived)
            .update()
        return findCurrent(templateId)
    }

    private fun insertVersion(
        channelId: UUID,
        templateId: UUID,
        version: Int,
        name: String,
        body: String,
        createdBy: UUID,
    ) = withoutRefusedRow {
        jdbc.sql(
            """
            INSERT INTO prompt_template_versions (channel_id, template_id, version, name, body, created_by)
            VALUES (:channelId, :templateId, :version, :name, :body, :createdBy)
            """,
        )
            .param("channelId", channelId)
            .param("templateId", templateId)
            .param("version", version)
            .param("name", name)
            .param("body", body)
            .param("createdBy", createdBy)
            .update()
    }

    private fun findCurrent(templateId: UUID): PromptTemplate = jdbc
        .sql("$SELECT_TEMPLATE $CURRENT_VERSION WHERE t.id = :templateId")
        .param("templateId", templateId)
        .query { rs, _ -> rs.toTemplate() }
        .single()

    private fun ResultSet.toTemplate() =
        PromptTemplate(toSummary(), channelId = uuid("channel_id"), body = getString("body"))

    private fun ResultSet.toSummary() = PromptTemplateSummary(
        id = uuid("id"),
        name = getString("name"),
        version = getInt("version"),
        archivedAt = instantOrNull("archived_at"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
    )
}
