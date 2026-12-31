package foundry.domainlayer.speech.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.speech.application.service.NarrationPlanReader
import foundry.domainlayer.speech.application.service.NarrationPlanView
import foundry.domainlayer.speech.application.service.ViewedLine
import foundry.global.web.parseUuid
import org.springframework.context.annotation.Profile
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** 빈 줄이 많은 대본의 까닭은 수만 개일 수 있어 앞에서부터 이만큼만 답한다. */
private const val MAX_PROBLEMS = 100

class NarrationPlanResponse(
    val revisionId: UUID,
    val approved: Boolean,
    val voiceSource: VoiceSource,
    val voiceId: String?,
    val dictionaryVersion: Int,
    val trackId: UUID?,
    val problems: List<NarrationProblemResponse>,
    val lines: List<NarrationLineResponse>,
)

class NarrationProblemResponse(val sceneSeq: Int?, val lineNo: Int?, val reason: String)

class NarrationLineResponse(
    val lineNo: Int,
    val sceneId: UUID,
    val displayText: String,
    val narrationText: String,
    val spokenText: String,
    val audio: NarrationAudioResponse?,
)

class NarrationAudioResponse(val assetId: UUID, val durationMs: Int)

@RestController
@Profile("api")
class NarrationPlanController(private val plans: NarrationPlanReader) {
    @GetMapping("/api/v1/revisions/{revisionId}/narration-plan")
    fun get(@AuthenticationPrincipal session: Session, @PathVariable revisionId: String): NarrationPlanResponse =
        plans.get(session.actor, parseUuid("revisionId", revisionId)).toResponse()

    private fun NarrationPlanView.toResponse() = NarrationPlanResponse(
        revisionId, approved, settings.voiceSource, settings.voiceId, dictionaryVersion, trackId,
        problems.take(MAX_PROBLEMS).map { NarrationProblemResponse(it.sceneSeq, it.lineNo, it.reason) },
        lines.map { it.toResponse() },
    )

    private fun ViewedLine.toResponse() = NarrationLineResponse(
        line.lineNo, line.sceneId, line.displayText, line.narrationText, line.spokenText,
        audio?.let { NarrationAudioResponse(it.assetId, it.durationMs) },
    )
}
