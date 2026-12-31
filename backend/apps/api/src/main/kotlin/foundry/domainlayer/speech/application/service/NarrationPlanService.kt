package foundry.domainlayer.speech.application.service

import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.NarrationLine
import foundry.domainlayer.speech.domain.model.NarrationPlanRejectedException
import foundry.domainlayer.speech.domain.model.NarrationProblem
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.PronunciationDictionaryVersion
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.domainlayer.speech.domain.model.planNarration
import foundry.domainlayer.speech.domain.model.voiceOf
import foundry.global.error.ApprovalStaleException
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** 저장한 트랙. [voiced] 면 모든 줄에 음성이 있다. */
class PlannedNarration(val trackId: UUID, val voiced: Boolean)

/** 승인한 대본을 줄로 나눠 트랙으로 저장한다. 서버 안에서만 부르며 채널 권한을 확인하지 않는다(#51). */
@Service
class NarrationPlanService(
    private val approvals: ScriptApprovals,
    private val dictionaries: PronunciationDictionaryStore,
    private val tracks: NarrationTrackStore,
    private val audios: NarrationAudioReader,
) {
    /**
     * 지금 유효한 승인과 그 승인에 적힌 음색, 가장 새 사전으로 계획한다. 계획이 같으면 먼저 저장한 트랙을 돌려준다.
     *
     * 콘텐츠를 잠그지 않아, 읽은 뒤에 승인이 바뀌면 옛 승인의 트랙이 남을 수 있다. 잠가도 커밋 직후에 바뀌는 것은
     * 막지 못한다. 트랙은 승인 ID 에 묶이고 돈을 쓰지 않으므로, 음성을 만들기 직전에 유효한 승인인지 다시 본다.
     * 콘텐츠의 상태와 보관 여부도 보지 않는다. 작업을 만들고 수락할 때 확인한다.
     *
     * @throws ApprovalStaleException 유효한 승인이 없거나 승인에 제작 설정이 없다. 없는 revision 이나 다른 채널의 것도 같다
     * @throws NarrationPlanRejectedException 앱이 음성을 만들지 않는 승인이거나, 음색이 없거나, 줄로 나눌 수 없다
     */
    @Transactional
    fun plan(channelId: UUID, revisionId: UUID): NarrationTrack {
        val approval = approvals.findEffective(channelId, revisionId) ?: throw ApprovalStaleException()
        val track = draft(channelId, approval, dictionaries.findLatest(channelId))
        return checkNotNull(tracks.find(channelId, tracks.insertOrFind(channelId, track)))
    }

    /**
     * 유효한 승인 [approval] 을 지금 [plan] 하면 돌려줄 트랙. 저장하지 않으므로, 그런 트랙을 저장한 적이 없으면 null 이다.
     *
     * @throws ApprovalStaleException 승인에 제작 설정이 없다
     * @throws NarrationPlanRejectedException [plan] 과 같다
     */
    fun findPlanned(channelId: UUID, approval: ScriptApproval): PlannedNarration? {
        val track = draft(channelId, approval, dictionaries.findLatest(channelId))
        val trackId = tracks.findId(channelId, track.inputHash) ?: return null
        val saved = audios.findAudios(channelId, track.lines.mapTo(mutableSetOf()) { it.lineKey })
        return PlannedNarration(trackId, voiced = track.lines.all { track.voiceOf(it, saved) != null })
    }

    /** [approval] 로 저장한 트랙의 ID 모두. 사전을 고치고 다시 계획할 때마다 늘 수 있다. 지금 사전의 계획인지는 보지 않는다. */
    fun findTrackIds(channelId: UUID, approval: ScriptApproval): List<UUID> =
        tracks.findIds(channelId, approval.revision.id, approval.id)

    /** [approval] 과 [dictionary] 로 계획한 새 트랙. 저장하지 않는다. */
    internal fun draft(channelId: UUID, approval: ScriptApproval, dictionary: PronunciationDictionaryVersion?): NarrationTrack {
        val settings = approval.productionSettings?.values ?: throw ApprovalStaleException()
        val lines = split(channelId, approval.revision.id, settings, dictionary)
        return NarrationTrack(
            UUID.randomUUID(), approval.revision.id, approval.id, checkNotNull(settings.voiceId), dictionary?.version, lines,
        )
    }

    /**
     * 승인이 [settings] 를 고정했을 때의 줄. 아무것도 저장하지 않는다. 승인하기 전의 대본에도 쓴다.
     *
     * @throws NarrationPlanRejectedException 앱이 음성을 만들지 않는 방식이거나, 음색이 없거나, 줄로 나눌 수 없다
     */
    internal fun split(
        channelId: UUID, revisionId: UUID, settings: ProductionSettingsValues, dictionary: PronunciationDictionaryVersion?,
    ): List<NarrationLine> {
        // 장면 영상의 목소리를 쓰는 설정에도 음색이 적혀 있을 수 있다
        if (settings.voiceSource != VoiceSource.APP_SPEECH) throw rejected("음성 방식이 장면 영상의 목소리입니다")
        val voiceId = settings.voiceId ?: throw rejected("음색을 고르지 않았습니다")
        val voice = SpeechVoice.find(voiceId) ?: throw rejected("등록되지 않은 음색입니다")
        return planNarration(tracks.findScenes(channelId, revisionId), dictionary?.dictionary ?: PronunciationDictionary(), voice)
    }

    private fun rejected(reason: String) = NarrationPlanRejectedException(listOf(NarrationProblem(null, null, reason)))
}
