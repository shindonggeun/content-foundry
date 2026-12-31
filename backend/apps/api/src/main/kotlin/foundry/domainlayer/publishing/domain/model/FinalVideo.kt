package foundry.domainlayer.publishing.domain.model

import foundry.domainlayer.audio.domain.model.SoundPlanCheck
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RenderBlock
import foundry.global.hash.stableHash
import java.util.UUID

/**
 * 2차 확인에서 볼 완성본. [revision] 은 [production] 이 쓴 대본이다. [sounds] 는 완성본에 쓴 소리 계획의 지금 권리다. 계획이 없거나 어떤
 * 계획인지 모르면 null.
 */
class FinalVideo(
    val render: FinishedRender, val production: Production, val revision: RevisionSummary, val sounds: SoundPlanCheck?,
) {
    /** 막힌 계획은 승인할 수 없으므로 권리 기록을 넣지 않는다. */
    val subjectHash: String
        get() = finalVideoSubjectHash(render, revision, sounds?.takeIf { it.blockers.isEmpty() }?.rightsRecordIds)
}

/**
 * [video] 가 null 이면 확인할 완성본이 없다. [lastDecision] 은 이 완성본에 마지막으로 내린 결정이고 지금도 유효하다는 뜻은 아니다.
 * [problems] 는 이대로는 승인할 수 없는 이유다. 승인한 뒤라면 그 승인이 끝난 이유다.
 */
class FinalReview(
    val content: Content, val video: FinalVideo?, val lastDecision: FinalVideoDecision?, val problems: List<RenderBlock>,
)

/**
 * 최종 영상 승인이 묶이는 해시 `approval-final-video-v1`. 규칙을 바꾸면 접두어를 올린다. [revision] 은 [render] 의 제작이 쓴 대본이고
 * [soundRights] 는 소리 계획에 쓴 음원마다의 권리 기록이다. 계획이 없거나 막혔으면 null.
 *
 * null 이면 이름째 뺀다. 묶을 값을 더할 때도 있을 때만 뒤에 붙이면 앞의 승인이 그대로 맞는다.
 * 장면 영상의 권리는 지금 넣지 않고 승인을 쓸 때마다 다시 본다. 그 권리를 확인한 기록이 생기면 여기와 [FinalVideo] 에서 기록의 ID 를 뒤에
 * 붙인다. 제목과 설명, 공개 정보는 공개 승인이 묶는다.
 */
fun finalVideoSubjectHash(render: FinishedRender, revision: RevisionSummary, soundRights: List<UUID>?): String {
    val soundPlan = render.soundPlan?.let { arrayOf("soundPlanId", it.recorded) }.orEmpty()
    val rights = soundRights?.let { ids -> arrayOf("rightsRecordIds", "${ids.size}", *ids.map { "$it" }.toTypedArray()) }.orEmpty()
    return stableHash(
        "approval-final-video-v1", "renderId", "${render.id}", "productionId", "${render.productionId}",
        "revisionId", "${revision.id}", "contentHash", revision.contentHash,
        "outputSha256", render.sha256, "timelineSha256", render.timelineSha256, *soundPlan, *rights,
    )
}
