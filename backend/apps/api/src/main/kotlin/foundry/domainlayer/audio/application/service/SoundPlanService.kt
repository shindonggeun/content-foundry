package foundry.domainlayer.audio.application.service

import foundry.domainlayer.audio.application.port.out.AudioTrackStore
import foundry.domainlayer.audio.application.port.out.SoundPlanStore
import foundry.domainlayer.audio.domain.model.AudioTrackKind
import foundry.domainlayer.audio.domain.model.EffectPurpose
import foundry.domainlayer.audio.domain.model.NewSoundPlan
import foundry.domainlayer.audio.domain.model.PlannedSound
import foundry.domainlayer.audio.domain.model.PublicationAudio
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.audio.domain.model.SoundPlanCheck
import foundry.domainlayer.audio.domain.model.SoundPlanRequest
import foundry.domainlayer.audio.domain.model.checkRights
import foundry.domainlayer.audio.domain.model.musicGainDb
import foundry.domainlayer.audio.domain.model.placeEffects
import foundry.domainlayer.audio.domain.model.problems
import foundry.domainlayer.audio.domain.model.selectEffect
import foundry.domainlayer.audio.domain.model.selectMusic
import foundry.domainlayer.audio.domain.model.soundPlanInputHash
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Service
class SoundPlanService(
    private val contents: ContentStore,
    private val tracks: AudioTrackStore,
    private val plans: SoundPlanStore,
    private val audit: AuditStore,
) {
    /**
     * 음악과 효과음을 고르고 음량을 정해 저장한다. 권한과 멱등은 부르는 쪽이 같은 트랜잭션에서 먼저 확인한다.
     *
     * 쓸 수 있는 소리가 없는 자리는 비운다. 이 revision 의 마지막 계획이 같은 입력으로 만든 것이면 그 계획의 소리를 유지하고,
     * 바뀐 것이 없으면 쓰지 않고 그 계획을 돌려준다. 유지하던 소리를 못 쓰게 됐거나 빈 자리에 쓸 소리가 생기면 새 계획이다.
     * @throws UnprocessableRequestException 계획할 수 없는 입력이다
     * @throws ResourceNotFoundException 이 채널의 콘텐츠나 그 콘텐츠의 revision 이 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        channelId: UUID,
        contentId: UUID,
        revisionId: UUID,
        request: SoundPlanRequest,
        actorId: UUID,
        traceId: String,
    ): SoundPlan {
        request.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
        contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        if (!plans.revisionBelongs(contentId, revisionId)) throw ResourceNotFoundException()
        val inputHash = soundPlanInputHash(request)
        val latest = plans.findLatest(revisionId)?.takeIf { it.inputHash == inputHash }

        val music = request.narrationLufs?.let { chooseMusic(channelId, contentId, request, it, latest?.music?.trackId) }
        val usable = tracks.findUsable(channelId, AudioTrackKind.EFFECT)
        val kept = latest?.effects.orEmpty().map { it.trackId }.toSet()
        val effects = placeEffects(
            request,
            transition = selectEffect(usable, EffectPurpose.TRANSITION, kept),
            emphasis = selectEffect(usable, EffectPurpose.EMPHASIS, kept),
        )
        if (latest != null && latest.music == music && latest.effects == effects) return latest

        val plan = plans.insert(NewSoundPlan(channelId, contentId, revisionId, inputHash, music, effects))
        audit.record(AuditEvent(actorId, channelId, "SOUND_PLAN_RECORDED", "SOUND_PLAN", plan.id, traceId))
        return plan
    }

    private fun chooseMusic(
        channelId: UUID, contentId: UUID, request: SoundPlanRequest, narrationLufs: Int, planned: UUID?,
    ): PlannedSound? {
        val candidates = tracks.findUsable(channelId, AudioTrackKind.MUSIC)
            .filter { (request.mood == null || it.mood == request.mood) && it.durationMs >= request.durationMs }
        val previous = planned ?: plans.latestMusicOf(contentId)
        return selectMusic(candidates, previous, plans.lastMusicUse(channelId, contentId))?.let {
            PlannedSound(it.id, it.assetId, startMs = 0, it.durationMs, musicGainDb(narrationLufs, checkNotNull(it.loudnessLufs)))
        }
    }

    /**
     * 공개 전 검사. 계획한 뒤 철회됐거나 [at] 까지 만료되는 트랙을 찾는다. [at] 은 공개할 시각이고, 바로 공개하면 null 이다.
     * 이미 지난 시각이면 지금으로 본다. 늦게 실행된 예약 공개가 그 사이 만료된 소리를 내보내지 않게 한다.
     *
     * 영상을 만든 계획의 ID 로 묻는다. revision 의 마지막 계획으로 물으면 다시 렌더하지 않은 영상이 통과한다.
     * @throws ResourceNotFoundException 이 채널의 계획이 아니다
     */
    fun checkPublishable(channelId: UUID, planId: UUID, at: Instant? = null): SoundPlanCheck =
        checkRights(plans.findRights(channelId, planId, at) ?: throw ResourceNotFoundException())

    /** 출처를 붙이기 전의 원문을 받는다. 같은 문구를 여러 트랙이 요구해도 한 번만 붙인다. */
    fun preparePublication(channelId: UUID, planId: UUID, original: String, at: Instant? = null): PublicationAudio {
        val check = checkPublishable(channelId, planId, at)
        if (check.blockers.isNotEmpty()) return PublicationAudio.Blocked(check.blockers)
        val credits = check.attributions.joinToString("\n")
        val description = when {
            credits.isEmpty() -> original
            original.isBlank() -> credits
            else -> "$original\n\n$credits"
        }
        return PublicationAudio.Prepared(planId, check.rightsRecordIds, description)
    }

    /** 렌더 기록의 계획과 승인한 소리 정보가 일치할 때만 공개용 설명을 돌려준다. */
    fun recheckPublication(
        channelId: UUID,
        renderedPlanId: UUID,
        original: String,
        approved: PublicationAudio.Prepared,
        at: Instant? = null,
    ): PublicationAudio {
        val current = preparePublication(channelId, renderedPlanId, original, at)
        if (current is PublicationAudio.Prepared && current != approved) return PublicationAudio.ApprovalChanged
        return current
    }
}
