package foundry.domainlayer.publishing.domain.model

import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RenderBlock
import foundry.global.hash.stableHash

/** 2차 확인에서 볼 완성본. [revision] 은 [production] 이 쓴 대본이고 콘텐츠의 현재 revision 이다. */
class FinalVideo(val render: FinishedRender, val production: Production, val revision: RevisionSummary) {
    val subjectHash: String get() = finalVideoSubjectHash(render, revision)
}

/** [video] 가 null 이면 확인할 완성본이 없다. [problems] 는 이대로는 승인할 수 없는 이유다. */
class FinalReview(val content: Content, val video: FinalVideo?, val problems: List<RenderBlock>)

/**
 * 최종 영상 승인이 묶이는 해시 `approval-final-video-v1`. 규칙을 바꾸면 접두어를 올린다. [revision] 은 [render] 의 제작이 쓴 대본이다.
 *
 * 소리 계획이 없으면 이름째 뺀다. 묶을 값을 더할 때도 있을 때만 뒤에 붙이면 앞의 승인이 그대로 맞는다.
 * 입력의 권리는 넣지 않는다. 시각에 따라 바뀌어 승인을 쓸 때마다 다시 봐야 한다. 제목과 설명, 공개 정보는 공개 승인이 묶는다.
 */
fun finalVideoSubjectHash(render: FinishedRender, revision: RevisionSummary): String {
    val soundPlan = render.soundPlanId?.let { arrayOf("soundPlanId", it) }.orEmpty()
    return stableHash(
        "approval-final-video-v1", "renderId", "${render.id}", "productionId", "${render.productionId}",
        "revisionId", "${revision.id}", "contentHash", revision.contentHash,
        "outputSha256", render.sha256, "timelineSha256", render.timelineSha256, *soundPlan,
    )
}
