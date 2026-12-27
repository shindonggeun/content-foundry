package foundry.application.audio

import foundry.application.ResourceNotFoundException
import foundry.application.UnprocessableRequestException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.content.ContentStore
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
     * 이 revision 의 마지막 계획이 같은 입력으로 만든 것이고 권리가 모두 유효하면 쓰지 않고 그대로 돌려준다.
     * 쓸 수 있는 음악이 없으면 음악 없는 계획이고, 그 뒤에 쓸 수 있는 음악이 생기면 다시 고른다.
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
        val candidates = tracks.findUsable(channelId, AudioTrackKind.MUSIC)
            .filter { it.mood == request.mood && it.durationMs >= request.durationMs }
        val inputHash = soundPlanInputHash(request)
        val latest = plans.findLatest(revisionId)
            ?.takeIf { it.inputHash == inputHash && (it.music != null || candidates.isEmpty()) }
        if (latest != null && checkPublishable(channelId, latest.id).blockers.isEmpty()) return latest

        val music = selectMusic(candidates, plans.latestMusicOf(contentId), plans.lastMusicUse(channelId, contentId))
        val effects = tracks.findUsable(channelId, AudioTrackKind.EFFECT)
        val plan = plans.insert(
            NewSoundPlan(
                channelId = channelId,
                contentId = contentId,
                revisionId = revisionId,
                inputHash = inputHash,
                music = music?.let {
                    val gainDb = musicGainDb(request.narrationLufs, checkNotNull(it.loudnessLufs))
                    PlannedSound(it.id, it.assetId, startMs = 0, it.durationMs, gainDb)
                },
                effects = placeEffects(
                    request,
                    transition = selectEffect(effects, EffectPurpose.TRANSITION),
                    emphasis = selectEffect(effects, EffectPurpose.EMPHASIS),
                ),
            ),
        )
        audit.record(AuditEvent(actorId, channelId, "SOUND_PLAN_RECORDED", "SOUND_PLAN", plan.id, traceId))
        return plan
    }

    /**
     * 공개 전 검사. 계획한 뒤 철회되거나 [at] 에 만료되는 트랙을 찾는다. 예약할 때는 공개할 시각을 넘기고,
     * 실제로 공개하기 직전에는 null 로 지금 유효한지 다시 묻는다.
     *
     * 영상을 만든 계획의 ID 로 묻는다. revision 의 마지막 계획으로 물으면 다시 렌더하지 않은 영상이 통과한다.
     * @throws ResourceNotFoundException 이 채널의 계획이 아니다
     */
    fun checkPublishable(channelId: UUID, planId: UUID, at: Instant? = null): SoundPlanCheck =
        plans.check(channelId, planId, at) ?: throw ResourceNotFoundException()
}
