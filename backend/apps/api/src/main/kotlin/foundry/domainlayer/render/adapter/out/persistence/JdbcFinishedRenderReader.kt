package foundry.domainlayer.render.adapter.out.persistence

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.application.port.out.FinishedRenderReader
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RecordedSoundPlan
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/**
 * `->>` 는 값이 JSON null 이면 이름이 없는 것과 똑같이 NULL 을 준다. 그때는 값의 글자를 읽어 소리 계획이 없는 것과 구별한다.
 * 소리 계획은 이 제작의 대본으로 만든 것만 찾는다. 기록의 글자를 UUID 로 바꾸면 모양이 다를 때 조회가 실패하므로 글자로 비교한다.
 */
private const val SELECT_RENDER = """
    SELECT r.id, r.channel_id, r.production_id, r.asset_id, r.timeline_sha256, r.created_at,
           COALESCE(r.check_record ->> 'soundPlanId', (r.check_record -> 'soundPlanId')::text) AS recorded_sound_plan,
           s.id AS sound_plan_id,
           ARRAY(SELECT t.asset_id FROM sound_plan_items i JOIN audio_tracks t ON t.channel_id = i.channel_id AND t.id = i.track_id
                 WHERE i.channel_id = s.channel_id AND i.plan_id = s.id) AS sound_assets,
           r.check_record -> 'inputs' AS inputs,
           a.sha256, a.size_bytes, a.duration_ms, a.source_mode
    FROM renders r
    JOIN assets a ON a.channel_id = r.channel_id AND a.id = r.asset_id
    JOIN productions p ON p.channel_id = r.channel_id AND p.id = r.production_id
    LEFT JOIN sound_plans s ON s.channel_id = r.channel_id AND s.revision_id = p.revision_id
        AND s.id::text = r.check_record ->> 'soundPlanId'
"""

/**
 * `renders` 와 다른 도메인의 테이블을 읽기만 한다. asset 의 `assets`, production 의 `productions`, audio 의 `sound_plans`,
 * `sound_plan_items`, `audio_tracks`, channel 의 `channel_members` 다. DB 는 확정한 파일만 완성본으로 받고 그 파일을 지우지 못하게 한다.
 */
@Repository
class JdbcFinishedRenderReader(private val jdbc: JdbcClient, private val json: JsonMapper) : FinishedRenderReader {
    override fun find(production: Production): FinishedRender? = jdbc
        .sql("$SELECT_RENDER WHERE r.channel_id = :channelId AND r.production_id = :productionId")
        .param("channelId", production.channelId).param("productionId", production.id)
        .query { rs, _ -> rs.toRender() }.optional().getOrNull()

    override fun findByMember(renderId: UUID, userId: UUID): FinishedRender? = jdbc
        .sql("$SELECT_RENDER JOIN channel_members m ON m.channel_id = r.channel_id AND m.user_id = :userId WHERE r.id = :renderId")
        .param("renderId", renderId).param("userId", userId)
        .query { rs, _ -> rs.toRender() }.optional().getOrNull()

    private fun ResultSet.toRender() = FinishedRender(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        productionId = uuid("production_id"),
        assetId = uuid("asset_id"),
        sha256 = getString("sha256"),
        sizeBytes = getLong("size_bytes"),
        durationMs = getInt("duration_ms"),
        mock = SourceMode.valueOf(getString("source_mode")) == SourceMode.MOCK,
        timelineSha256 = getString("timeline_sha256"),
        soundPlan = getString("recorded_sound_plan")?.let {
            RecordedSoundPlan(it, getObject("sound_plan_id", UUID::class.java), uuids("sound_assets"))
        },
        inputIds = getString("inputs")?.let { readIds(json.readTree(it)) },
        createdAt = instant("created_at"),
    )

    private fun ResultSet.uuids(column: String): Set<UUID> = (getArray(column).array as Array<*>).map { it as UUID }.toSet()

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
