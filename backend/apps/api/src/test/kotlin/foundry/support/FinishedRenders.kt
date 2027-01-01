package foundry.support

import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.global.hash.sha256Hex
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/** 적은 완성본. 값은 모두 서로 다르다. */
class AddedRender(val id: UUID, val assetId: UUID) {
    val sha256 = sha256Hex("완성본 $id".toByteArray())
    val timelineSha256 = sha256Hex("타임라인 $id".toByteArray())
}

/** 실행기가 남기는 기록(`workers/render/src/render-timeline.ts`)에서 앱이 읽는 부분. 권리는 합성할 때의 값이다. */
fun renderRecord(inputs: List<UUID>, soundPlanId: String? = null): String = Contracts.json.writeValueAsString(
    buildMap {
        put("timelineSha256", "0".repeat(64))
        soundPlanId?.let { put("soundPlanId", it) }
        put(
            "inputs",
            inputs.map {
                mapOf(
                    "id" to "$it", "kind" to "VIDEO", "file" to "$it.mp4", "sha256" to sha256Hex(ReviewedProduction.CLIP),
                    "bytes" to ReviewedProduction.CLIP.size, "durationMs" to 8000, "rightsStatus" to "REVIEW_REQUIRED",
                )
            },
        )
    },
)

/**
 * [reviewed] 의 제작을 합성 작업이 끝낸 것처럼 완성본을 적는다. 행만 넣고 콘텐츠의 상태는 그대로 둔다.
 * [record] 를 주지 않으면 처음에 연결한 영상으로 만든 것이다.
 */
fun JdbcClient.addRender(
    reviewed: ReviewedProduction, production: Production, mock: Boolean = false, record: String = renderRecord(reviewed.clips),
): AddedRender {
    val render = AddedRender(UUID.randomUUID(), UUID.randomUUID())
    // 접수한 작업과 같은 ID 다. 1차 확인의 조회가 이 ID 로 찾는다. 접수한 제작이면 이미 있다
    val job = RenderJob(production.id, 1)
    if (count("jobs WHERE id = ?", job.id) == 0) {
        reviewed.script.start(reviewed.revision, production.approvals.script, job.toInput(), JobType.RENDER_FINAL, job.id)
    }
    sql(
        """
        INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                            rights_status, status, ready_at, expires_at)
        VALUES (:id, :channel, 'VIDEO', 'video/mp4', 'channels/' || :channel || '/assets/' || :id || '/original.mp4',
                :sha256, 12345, 16000, :mode, :rights, 'READY', now(), now() + interval '1 day')
        """,
    ).param("id", render.assetId).param("channel", reviewed.channel).param("sha256", render.sha256)
        .param("mode", if (mock) "MOCK" else "LOCAL").param("rights", if (mock) "NOT_PUBLISHABLE" else "REVIEW_REQUIRED").update()
    sql(
        """
        INSERT INTO renders (id, channel_id, production_id, job_id, asset_id, timeline_sha256, check_record)
        VALUES (:id, :channel, :production, :job, :asset, :timeline, :record::jsonb)
        """,
    ).param("id", render.id).param("channel", reviewed.channel).param("production", production.id).param("job", job.id)
        .param("asset", render.assetId).param("timeline", render.timelineSha256).param("record", record).update()
    return render
}
