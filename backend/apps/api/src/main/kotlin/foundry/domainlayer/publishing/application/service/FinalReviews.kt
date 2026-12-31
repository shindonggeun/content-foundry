package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.publishing.domain.model.FinalReview
import foundry.domainlayer.publishing.domain.model.FinalVideo
import foundry.domainlayer.render.application.service.FinishedRenders
import foundry.domainlayer.render.domain.model.FinishedRender
import foundry.domainlayer.render.domain.model.RenderBlock
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 2차 확인의 대상을 보여 준다(ADR-095). 승인과 반려는 아직 받지 않는다. */
@Service
@Profile("api")
class FinalReviews(
    private val contents: ContentService,
    private val productions: Productions,
    private val scripts: ScriptApprovals,
    private val renders: FinishedRenders,
) {
    /**
     * 지금 제작의 완성본과 승인할 수 없는 이유. 여러 문장으로 읽으므로 한 시점의 값을 본다.
     * 제작이 지금도 유효한지는 보지 않는다. [Productions.findStop] 은 콘텐츠와 주제를 잠가 조회에서 부르지 않는다.
     * @throws foundry.global.error.ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(actor: Actor, contentId: UUID): FinalReview {
        val content = contents.get(actor, contentId)
        val nothing = FinalReview(content, video = null, problems = emptyList())
        val production = productions.findCurrent(content.channelId, contentId) ?: return nothing
        val revision = content.currentRevision?.takeIf { it.id == production.revisionId } ?: return nothing
        val render = renders.find(production) ?: return nothing
        return FinalReview(content, FinalVideo(render, production, revision), findProblems(render, production))
    }

    /** 이대로는 승인할 수 없는 이유. 권리와 승인은 완성한 뒤에도 바뀌므로 결과를 저장해 두지 않고 쓸 때마다 부른다. */
    private fun findProblems(render: FinishedRender, production: Production): List<RenderBlock> =
        listOfNotNull(findVoiceProblem(production)?.let { RenderBlock(sceneNo = null, it) }) +
            renders.findBlocks(render, productions.findScenes(production))

    /** 앱이 만든 음성은 줄마다 상업 이용을 확인해야 한다. 여기서 확인하기 전까지 모두 막는다. 음성 방식을 모르는 것도 같다. */
    private fun findVoiceProblem(production: Production): String? {
        val script = scripts.findEffective(production.channelId, production.revisionId)?.takeIf { it.id == production.approvals.script }
        return when (script?.productionSettings?.values?.voiceSource) {
            VoiceSource.SCENE_VIDEO -> null
            VoiceSource.APP_SPEECH ->
                "앱이 만든 음성을 쓴 완성본은 아직 승인할 수 없습니다. " +
                    "제작 설정에서 장면 영상의 목소리를 쓰도록 바꾸고 대본을 다시 승인한 뒤 1차 확인을 다시 하세요"
            null ->
                "이 완성본을 만든 대본 승인이 지금은 유효하지 않아 어떤 음성을 썼는지 확인할 수 없습니다. " +
                    "근거와 대본의 승인을 먼저 확인한 뒤 1차 확인을 다시 하세요"
        }
    }
}
