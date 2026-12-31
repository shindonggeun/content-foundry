package foundry.domainlayer.render.adapter.out.persistence

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.application.port.out.FinishedRenderReader
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `renders` 와 asset 의 `assets` 를 읽는다. DB 는 확정한 파일만 완성본으로 받고 그 파일을 지우지 못하게 한다. */
@Repository
class JdbcFinishedRenderReader(private val jdbc: JdbcClient, private val json: JsonMapper) : FinishedRenderReader {
    /** `->>` 는 값이 JSON null 이면 이름이 없는 것과 똑같이 NULL 을 준다. 그때는 값의 글자를 읽어 소리 계획이 없는 것과 구별한다. */
    override fun find(production: Production): FinishedRender? = jdbc.sql(
        """
        SELECT r.id, r.channel_id, r.production_id, r.asset_id, r.timeline_sha256, r.created_at,
               COALESCE(r.check_record ->> 'soundPlanId', (r.check_record -> 'soundPlanId')::text) AS sound_plan_id,
               r.check_record -> 'inputs' AS inputs,
               a.sha256, a.size_bytes, a.duration_ms, a.source_mode
        FROM renders r
        JOIN assets a ON a.channel_id = r.channel_id AND a.id = r.asset_id
        WHERE r.channel_id = :channelId AND r.production_id = :productionId
        """,
    ).param("channelId", production.channelId).param("productionId", production.id).query { rs, _ ->
        FinishedRender(
            id = rs.uuid("id"),
            channelId = rs.uuid("channel_id"),
            productionId = rs.uuid("production_id"),
            assetId = rs.uuid("asset_id"),
            sha256 = rs.getString("sha256"),
            sizeBytes = rs.getLong("size_bytes"),
            durationMs = rs.getInt("duration_ms"),
            mock = SourceMode.valueOf(rs.getString("source_mode")) == SourceMode.MOCK,
            timelineSha256 = rs.getString("timeline_sha256"),
            soundPlanId = rs.getString("sound_plan_id"),
            inputIds = rs.getString("inputs")?.let { readIds(json.readTree(it)) },
            createdAt = rs.instant("created_at"),
        )
    }.optional().getOrNull()

    /** 하나라도 읽을 수 없으면 null. 읽은 것만 돌려주면 확인하지 않은 파일이 든 완성본이 통과한다. */
    private fun readIds(inputs: JsonNode): Set<UUID>? {
        if (!inputs.isArray || inputs.isEmpty) return null
        return inputs.values().map { readId(it.path("id").stringValue("")) ?: return null }.toSet()
    }

    /** `UUID.fromString` 은 줄여 쓴 것도 받으므로 되돌려 비교한다. */
    private fun readId(text: String): UUID? = try {
        UUID.fromString(text).takeIf { "$it" == text }
    } catch (_: IllegalArgumentException) {
        null
    }
}
