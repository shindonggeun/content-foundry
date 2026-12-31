package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.application.port.out.PronunciationDictionaryStore
import foundry.domainlayer.speech.domain.model.NarrationAudio
import foundry.domainlayer.speech.domain.model.NarrationLine
import foundry.domainlayer.speech.domain.model.NarrationPlanRejectedException
import foundry.domainlayer.speech.domain.model.NarrationProblem
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.voiceIn
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [audio] 는 이미 만든 음성이다. 없으면 null. */
class ViewedLine(val line: NarrationLine, val audio: NarrationAudio?)

/**
 * 지금 계획하면 나올 줄. [problems] 가 있으면 계획할 수 없고 [lines] 는 비어 있다.
 *
 * [approved] 면 [settings] 는 유효한 승인에 고정한 것이고, 아니면 다음 승인이 고정할 채널의 지금 설정이다. [dictionaryVersion] 은
 * 계산에 쓴 가장 새 사전이고 저장한 적이 없으면 0이다. [trackId] 는 이 승인으로 저장한 같은 계획이고 아직 없으면 null 이다.
 */
class NarrationPlanView(
    val revisionId: UUID,
    val approved: Boolean,
    val settings: ProductionSettingsValues,
    val dictionaryVersion: Int,
    val trackId: UUID?,
    val lines: List<ViewedLine>,
    val problems: List<NarrationProblem>,
)

/** 대본의 줄 계획을 저장하지 않고 보여 준다. 음성을 만들 수 없는 대본인지 승인하기 전에 알 수 있다. */
@Service
class NarrationPlanReader(
    private val contents: ContentStore,
    private val approvals: ScriptApprovals,
    private val settings: ProductionSettingsStore,
    private val dictionaries: PronunciationDictionaryStore,
    private val plans: NarrationPlanService,
    private val tracks: NarrationTrackStore,
    private val audios: NarrationAudioReader,
) {
    /**
     * 승인, 설정, 사전, 음성을 따로 읽으므로 한 시점의 값을 본다. 읽은 뒤에 바뀔 수 있어 접수할 때 다시 계획한다.
     *
     * @throws ResourceNotFoundException 없거나, 현재 revision 이 아니거나, 채널의 멤버가 아니다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(actor: Actor, revisionId: UUID): NarrationPlanView {
        val content = contents.findByRevisionAndMember(revisionId, actor.userId)
            ?.takeIf { it.currentRevision?.id == revisionId } ?: throw ResourceNotFoundException()
        val channelId = content.channelId
        // 제작 설정을 적지 않던 때의 승인으로는 계획하지 못한다. 다시 승인해야 하므로 승인하기 전과 같게 본다
        val approval = approvals.findEffective(channelId, revisionId)?.takeIf { it.productionSettings != null }
        val values = approval?.productionSettings?.values ?: checkNotNull(settings.findCurrent(channelId)).values
        val dictionary = dictionaries.findLatest(channelId)
        fun view(trackId: UUID?, lines: List<ViewedLine>, problems: List<NarrationProblem>) =
            NarrationPlanView(revisionId, approval != null, values, dictionary?.version ?: 0, trackId, lines, problems)

        val lines = try {
            plans.split(channelId, revisionId, values, dictionary)
        } catch (rejected: NarrationPlanRejectedException) {
            return view(null, emptyList(), rejected.problems)
        }
        val voiceId = checkNotNull(values.voiceId)
        val trackId = approval?.let {
            val track = NarrationTrack(UUID.randomUUID(), revisionId, it.id, voiceId, dictionary?.version, lines)
            tracks.findId(channelId, track.inputHash)
        }
        val saved = audios.findAudios(channelId, lines.mapTo(mutableSetOf()) { it.lineKey })
        return view(trackId, lines.map { ViewedLine(it, it.voiceIn(saved, voiceId)) }, emptyList())
    }
}
