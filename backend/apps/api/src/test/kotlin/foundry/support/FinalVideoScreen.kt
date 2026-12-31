package foundry.support

import foundry.domainlayer.content.domain.model.ContentState
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.sql.Types
import java.util.UUID

/** 화면이 보여 준 완성본과, 본 대로 보낼 결정의 본문. */
class SeenVideo(val renderId: String, val body: Map<String, Any?>) {
    operator fun plus(change: Pair<String, Any?>) = SeenVideo(renderId, body + change)

    operator fun minus(field: String) = SeenVideo(renderId, body - field)
}

/** 2차 확인 화면처럼 [reviewed] 의 완성본을 읽고 결정한다. 이유는 화면에 그대로 나오므로 코드의 이름이 섞이지 않았는지 언제나 본다. */
class FinalVideoScreen(
    private val port: Int, private val jdbc: JdbcClient, private val reviewed: ReviewedProduction, private val session: TestSession,
) {
    /** 확인을 기다리는 완성본을 새로 만든다. 연결한 영상의 권리는 모두 확인한 것으로 하고, 연결하지 않은 장면에는 앱이 만든 영상을 넣는다. */
    fun finish(soundPlanId: UUID? = null, sounds: List<UUID> = emptyList()): AddedRender {
        val production = reviewed.start()
        val clips = reviewed.scenes.associateWith {
            jdbc.sql("SELECT asset_id FROM scene_videos WHERE scene_id = ?").param(it).query(UUID::class.java).list().singleOrNull()
        }
        val linked = clips.values.filterNotNull()
        val made = clips.filterValues { it == null }.keys.map { reviewed.generate(production, it) }
        val record = renderRecord(linked + made + sounds, soundPlanId?.toString())
        val render = jdbc.addRender(reviewed, production, mock = made.isNotEmpty(), record)
        linked.forEach { jdbc.setRights(it, "CLEARED") }
        jdbc.setContentState(reviewed.content, ContentState.REVIEW_REQUIRED)
        return render
    }

    fun read(session: TestSession = this.session): JsonNode =
        request(port, "GET", "/api/v1/contents/${reviewed.content}/final-review", *session.headers).json("FinalReview")

    fun problems(): List<JsonNode> = read()["problems"].values().toList().onEach {
        check(!Regex("[A-Za-z_#]").containsMatchIn(it["reason"].asString())) { "$it" }
    }

    fun see(decision: String = "APPROVE"): SeenVideo = read().let {
        val video = it["video"]
        SeenVideo(
            video["renderId"].asString(),
            mapOf(
                "decision" to decision, "subjectVersion" to video["productionNo"].asInt(), "subjectHash" to video["subjectHash"].asString(),
                "lastDecisionId" to it["lastDecision"]["approvalId"]?.asString(),
            ),
        )
    }

    fun decide(seen: SeenVideo = see(), key: String = randomKey(), session: TestSession = this.session): HttpResponse<String> = request(
        port, "POST", "/api/v1/renders/${seen.renderId}/approvals", *session.headers, "Idempotency-Key", key,
        body = Contracts.json.writeValueAsString(seen.body),
    )
}

/**
 * 사람이 확인하거나 거둔 것처럼 권리를 바꾼다. 가져온 영상은 판정이 보는 기록도 더한다. `REVIEW_REQUIRED` 는 되돌리는 기록이 없어 기한이
 * 지난 확인으로 적는다. 돌려주는 값은 더한 기록이고, 기록하지 않는 파일이면 null 이다.
 */
fun JdbcClient.setRights(asset: UUID, status: String): UUID? {
    val channel = sql("UPDATE assets SET rights_status = ? WHERE id = ? RETURNING channel_id").params(status, asset)
        .query(UUID::class.java).single()
    val recorded = sql("SELECT kind = 'VIDEO' AND source_mode = 'MANUAL_IMPORT' AND status = 'READY' FROM assets WHERE id = ?")
        .param(asset).query(Boolean::class.java).single()
    if (!recorded) return null
    val evidence = if (status == "NOT_PUBLISHABLE") null else addAsset(channel, kind = "IMAGE")
    return UUID.randomUUID().also {
        sql(
            """
            INSERT INTO asset_rights
                (id, channel_id, asset_id, seq, decision, tool_name, license_name, source, evidence_asset_id, expires_at,
                 confirmed_by, confirmed_at)
            SELECT :id, a.channel_id, a.id, 1 + (SELECT count(*) FROM asset_rights r WHERE r.asset_id = a.id),
                   CASE WHEN e.id IS NULL THEN 'NOT_PUBLISHABLE' ELSE 'CLEARED' END,
                   CASE WHEN e.id IS NOT NULL THEN '시험 도구' END, CASE WHEN e.id IS NOT NULL THEN '시험 조건' END,
                   CASE WHEN e.id IS NOT NULL THEN 'https://example.com/terms' END, e.id,
                   CASE WHEN :status = 'REVIEW_REQUIRED' THEN now() - interval '1 hour' END,
                   (SELECT id FROM users LIMIT 1), now() - interval '1 day'
            FROM assets a LEFT JOIN assets e ON e.id = :evidence WHERE a.id = :asset
            """,
        ).param("id", it).param("status", status).param("evidence", evidence, Types.OTHER).param("asset", asset).update()
    }
}

/** [channel] 에 속한 모든 표의 행. 행을 바꾼 트랜잭션도 넣어, 같은 값으로 다시 쓴 것도 찾는다. */
fun JdbcClient.channelRows(channel: UUID): Map<String, List<String>> = sql(
    """
    SELECT c.table_name FROM information_schema.columns c
    JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
    WHERE c.table_schema = 'public' AND c.column_name = 'channel_id' AND t.table_type = 'BASE TABLE'
    """,
).query(String::class.java).list().filterNotNull().associateWith { table ->
    sql("SELECT r.xmin || ' ' || r::text FROM $table r WHERE channel_id = ? ORDER BY 1").param(channel)
        .query(String::class.java).list().filterNotNull()
}
