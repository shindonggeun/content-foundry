package foundry.support

import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/** 저장소 없이 `assets` 에만 넣은 영상. 다른 종류는 [addAsset] 으로 넣는다. */
fun JdbcClient.addVideo(channel: UUID, sourceMode: String = "MANUAL_IMPORT", status: String = "READY"): UUID =
    UUID.randomUUID().also {
        sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, expires_at, ready_at)
            VALUES (?, ?, 'VIDEO', 'video/mp4', ?, ?, 1, 5000, ?, ?, ?, now() + interval '1 day',
                    CASE WHEN ? = 'READY' THEN now() END)
            """,
        ).params(
            it, channel, "channels/$channel/assets/$it/original.mp4", "b".repeat(64), sourceMode,
            if (sourceMode == "MOCK") "NOT_PUBLISHABLE" else "REVIEW_REQUIRED", status, status,
        ).update()
    }

/** 확인 기록. [changes] 로 바꾼 값만 적고, null 이면 그 필드를 뺀다. */
fun clearedVideo(evidence: UUID, vararg changes: Pair<String, Any?>): Map<String, Any?> = mapOf(
    "decision" to "CLEARED", "toolName" to "시험 도구", "licenseName" to "시험 조건 2026-01", "source" to "https://example.com/terms",
    "evidenceAssetId" to "$evidence",
) + changes

fun confirmAssetRights(
    port: Int,
    session: TestSession,
    asset: Any,
    fields: Map<String, Any?> = mapOf("decision" to "NOT_PUBLISHABLE"),
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/assets/$asset/rights", *session.headers, "Idempotency-Key", key,
    body = Contracts.json.writeValueAsString(fields.filterValues { it != null }),
)

fun getAssetRights(port: Int, session: TestSession, asset: Any): HttpResponse<String> =
    request(port, "GET", "/api/v1/assets/$asset/rights", *session.headers)

/** 상태와 `AssetRights` 스키마를 확인하고 본문을 돌려준다. */
fun HttpResponse<String>.assetRights(status: Int): JsonNode {
    assertEquals(status, statusCode(), body())
    val body = Contracts.json.readTree(body())
    assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("AssetRights"), body))
    return body
}

val JsonNode.rightsId: UUID get() = UUID.fromString(at("/rights/rightsId").asString())

/**
 * 시간이 지나 만료된 `CLEARED` 기록. API 는 지난 만료 시각을 받지 않으므로 직접 넣는다. [expiresAt] 은 SQL 이다. 기한이 있는
 * 확인은 파일의 `rights_status` 를 `REVIEW_REQUIRED` 로 둔다.
 */
fun JdbcClient.addVideoRightsUntil(asset: UUID, evidence: UUID, user: TestUser, expiresAt: String) {
    sql(
        """
        INSERT INTO asset_rights
            (id, channel_id, asset_id, seq, decision, tool_name, license_name, source, evidence_asset_id, expires_at,
             confirmed_by, confirmed_at)
        SELECT gen_random_uuid(), channel_id, id, 1 + (SELECT count(*) FROM asset_rights WHERE asset_id = a.id),
               'CLEARED', '시험 도구', '시험 조건', 'https://example.com/terms', ?, $expiresAt, ?, now() - interval '1 day'
        FROM assets a WHERE id = ?
        """,
    ).params(evidence, user.id, asset).update()
    sql("UPDATE assets SET rights_status = 'REVIEW_REQUIRED' WHERE id = ?").param(asset).update()
}
